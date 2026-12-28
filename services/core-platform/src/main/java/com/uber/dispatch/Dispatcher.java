package com.uber.dispatch;

import com.uber.common.db.Sql;
import com.uber.common.resilience.Pace;
import com.uber.common.resilience.Rush;
import com.uber.common.tracing.Tracing;
import com.uber.dispatch.DriverSearch.Candidate;
import com.uber.driver.DriverPresence;
import com.uber.trip.CancelReason;
import com.uber.driver.DriverOffRoad;
import com.uber.trip.TripChanged;
import com.uber.trip.TripStatus;
import com.uber.trip.Trips;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Finds a driver for every trip that has none.
 *
 * <p>The table active_trips is the to-do list: {@code next_step_at} says when somebody
 * has to look at a trip again. A pod that takes a trip moves that time ten seconds
 * ahead. If it dies in the middle, the trip is due again by itself and the next pod
 * goes on; nothing is kept in memory, and a rider never waits for a pod that is gone.
 *
 * <p>One step: if the last driver did not answer, forget them; look who is near; offer
 * the trip to the best one. Then the trip is due again when that offer ends. Nobody
 * near: again in three seconds. After three minutes the trip ends by itself.
 */
@Service
public class Dispatcher {

    private static final Logger log = LoggerFactory.getLogger(Dispatcher.class);
    private static final Duration LEASE = Duration.ofSeconds(10);
    /** Then a step gives up, long before its lease ends: Redis, map and gateway can all be slow at once. */
    private static final Duration STEP = Duration.ofSeconds(5);

    /** A step usually takes 15 to 50 ms. */
    private static final Duration QUICK = Duration.ofMillis(300);
    /** Looked at so much later than it should have been: there are more trips than we can look after. */
    private static final Duration LATE = Duration.ofSeconds(2);

    private enum Step { OFFERED, NOBODY, GAVE_UP, GONE, FAILED }

    private final JdbcClient jdbc;
    private final DriverSearch drivers;
    private final Offers offers;
    private final Trips trips;
    private final DriverPresence presence;
    private final Tracing tracing;
    private final Rush rush;
    private final DispatchProperties properties;
    private final MeterRegistry meters;
    private final Timer delay;
    private final Semaphore slots;
    private final Pace pace;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private volatile State state = new State(0, 0, 0, 0);
    private volatile boolean reported;

    public Dispatcher(JdbcClient jdbc, DriverSearch drivers, Offers offers, Trips trips, DriverPresence presence, Tracing tracing,
                      Rush rush, DispatchProperties properties, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.drivers = drivers;
        this.offers = offers;
        this.trips = trips;
        this.presence = presence;
        this.tracing = tracing;
        this.rush = rush;
        this.properties = properties;
        this.meters = meters;
        this.slots = new Semaphore(properties.parallel());
        this.pace = new Pace(properties.parallel(), QUICK);
        for (Step step : Step.values()) {
            timer(step);
        }
        this.delay = Timer.builder("dispatch.delay").description("From the moment a driver should have been looked for until that was done")
                .serviceLevelObjectives(Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(15))
                .register(meters);
        Gauge.builder("trips.searching", () -> state.searching()).description("Trips that look for a driver").register(meters);
        Gauge.builder("trips.riding", () -> state.riding()).description("Trips with a driver that have not ended").register(meters);
        Gauge.builder("trips.old", () -> state.old()).description("Trips that have not ended after six hours").register(meters);
        Gauge.builder("dispatch.allowed", pace::allowed).description("Trips that may be worked on at the same time: fewer after a start and after failures").register(meters);
        Gauge.builder("dispatch.overdue", () -> state.overdueSeconds()).baseUnit("seconds")
                .description("How long the trip that waits longest should have been looked at").register(meters);
    }

    /** A driver does not want this trip. The next one is asked at once. */
    public void decline(UUID offerId, UUID driverId) {
        offers.decline(offerId, driverId).ifPresent(this::lookNow);
    }

    /** The rider does not wait for the answer of somebody who has gone. */
    @EventListener
    void on(DriverOffRoad gone) {
        try {
            offers.decline(gone.driverId()).ifPresent(this::lookNow);
        } catch (DataAccessException e) {
            log.atWarn().addKeyValue("driver_id", gone.driverId()).addKeyValue("error", e.getClass().getSimpleName()).log("offer_not_taken_back");   // it expires
        }
    }

    /** What a change of a trip means here. All of it would also happen by itself, only later. */
    @EventListener
    void on(TripChanged change) {
        TripStatus status = change.trip().status();
        UUID driverId = change.trip().driverId();
        if (status == TripStatus.REQUESTED) {
            lookNow(change.trip().tripId());
            return;
        }
        if (driverId != null && (status == TripStatus.DRIVER_ASSIGNED || status.ended())) {
            presence.sync(driverId);   // busy or free again, before the lock goes
        }
        if (change.offeredDriverId() != null) {
            offers.release(change.trip().cityId(), change.offeredDriverId(), change.offerId());
        }
        if (status == TripStatus.DRIVER_ASSIGNED) {
            offers.count(Offers.Result.ACCEPTED).increment();
        }
    }

    /** Not at the next round: a rider who has just booked looks at the screen. */
    private void lookNow(UUID tripId) {
        if (running() < pace.allowed() && slots.tryAcquire()) {
            start(() -> claim("trip_id = :trip AND", tripId, 1).forEach(this::step));
        }   // else there is enough to do, and the next round takes it
    }

    private int running() {
        return properties.parallel() - slots.availablePermits();
    }

    @Scheduled(fixedDelay = 200)
    void round() {
        int most = pace.allowed() - running();   // before the next line, which takes all slots
        int free = slots.drainPermits();
        int started = 0;
        try {
            if (Math.min(free, most) > 0) {
                for (Search trip : claim("", null, Math.min(free, most))) {
                    start(() -> step(trip));
                    started++;
                }
            }
            reported = false;
        } catch (DataAccessException | TransactionException e) {
            if (!reported) {   // once per outage, not five times a second
                reported = true;
                log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("dispatch_round_failed");
            }
        } finally {
            slots.release(free - started);
        }
    }

    /** For a caller that holds a slot; the slot is given back when the work is done. */
    private void start(Runnable work) {
        long started = System.nanoTime();
        threads.execute(() -> {
            try {
                work.run();
                pace.worked(System.nanoTime() - started);
            } catch (DataAccessException | TransactionException e) {
                // The trip is due again when its lease ends.
                pace.failed();
                timer(Step.FAILED).record(Duration.ZERO);
                log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("dispatch_step_failed");
            } catch (RuntimeException e) {
                timer(Step.FAILED).record(Duration.ZERO);
                log.atError().setCause(e).log("dispatch_step_failed");
            } finally {
                slots.release();
            }
        });
    }

    /**
     * Several pods ask at once: SKIP LOCKED gives each of them other trips, without waiting. Nor for the disk: a trip whose
     * note is lost is simply due.
     */
    private List<Search> claim(String condition, UUID tripId, int most) {
        return jdbc.sql("""
                        WITH due AS (
                            SELECT trip_id, next_step_at AS due_at FROM active_trips
                            WHERE\s""" + condition + """
                             driver_id IS NULL AND next_step_at <= now()
                            ORDER BY next_step_at LIMIT :most FOR UPDATE SKIP LOCKED
                        ), ours AS (
                            UPDATE active_trips a SET next_step_at = now() + :lease * interval '1 millisecond'
                            FROM due WHERE a.trip_id = due.trip_id AND\s""" + Sql.WITHOUT_WAITING_FOR_THE_DISK + """
                             RETURNING a.*, due.due_at
                        )
                        SELECT t.trip_id, t.city_id, t.vehicle_tier, t.pickup_lat, t.pickup_lng, t.drop_lat, t.drop_lng,
                               t.estimated_fare, t.currency, o.next_step_at, array_to_string(o.asked_driver_ids, ',') AS asked,
                               o.offer_id, o.offer_driver_id, o.search_ends_at <= now() AS over, o.trace_parent,
                               (extract(epoch FROM now() - o.due_at) * 1000)::bigint AS late_ms
                        FROM ours o JOIN trips t ON t.trip_id = o.trip_id AND t.created_at = o.trip_created_at""")
                .param("trip", tripId).param("most", most).param("lease", LEASE.toMillis()).query(Search.class).list();
    }

    private void step(Search trip) {
        long started = System.nanoTime();
        if (trip.lateMs() > LATE.toMillis()) {
            rush.felt();
        }
        Step step = tracing.step("look for a driver", trip.traceParent(), trip.tripId(), () -> {
            Step result = lookForADriver(trip, started);
            Tracing.note("result", result);
            return result;
        });
        long took = System.nanoTime() - started;
        timer(step).record(took, TimeUnit.NANOSECONDS);
        delay.record(TimeUnit.MILLISECONDS.toNanos(trip.lateMs()) + took, TimeUnit.NANOSECONDS);
    }

    private Step lookForADriver(Search trip, long started) {
        if (trip.offerDriverId() != null && !offers.expire(trip)) {
            return Step.GONE;
        }
        if (trip.over()) {
            trips.cancelBySystem(trip.tripId(), CancelReason.NO_DRIVER_FOUND, before -> { });
            return Step.GAVE_UP;
        }
        try {
            List<UUID> asked = new ArrayList<>(trip.askedDrivers());
            if (trip.offerDriverId() != null) {
                asked.add(trip.offerDriverId());
            }
            for (Candidate driver : drivers.find(trip.cityId(), trip.vehicleTier(), trip.pickup(), asked)) {
                switch (offers.make(trip, driver)) {
                    case MADE -> {
                        return Step.OFFERED;
                    }
                    case TRIP_GONE -> {
                        return Step.GONE;
                    }
                    default -> {
                        // the next one
                    }
                }
                if (System.nanoTime() - started > STEP.toNanos()) {
                    break;
                }
            }
        } catch (DataAccessException e) {
            again(trip);   // Redis is away: not only when the lease ends
            throw e;
        }
        again(trip);
        return Step.NOBODY;
    }

    private void again(Search trip) {
        jdbc.sql("UPDATE active_trips SET next_step_at = now() + :wait * interval '1 millisecond'"
                        + " WHERE trip_id = :trip AND next_step_at = :ours AND " + Sql.WITHOUT_WAITING_FOR_THE_DISK)
                .param("wait", properties.retry().toMillis()).param("trip", trip.tripId()).param("ours", Sql.time(trip.nextStepAt())).update();
    }

    private record State(long searching, long riding, long old, double overdueSeconds) {
    }

    @Scheduled(fixedDelay = 10, timeUnit = TimeUnit.SECONDS)
    void measure() {
        try {
            state = jdbc.sql("""
                            SELECT count(*) FILTER (WHERE driver_id IS NULL) AS searching,
                                   count(*) FILTER (WHERE driver_id IS NOT NULL) AS riding,
                                   count(*) FILTER (WHERE trip_created_at < now() - interval '6 hours') AS old,
                                   coalesce(extract(epoch FROM now() - min(next_step_at) FILTER (WHERE driver_id IS NULL AND next_step_at < now())), 0)::float8
                                       AS overdue_seconds
                            FROM active_trips""").query(State.class).single();
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("active_trips_not_measured");
        }
    }

    private Timer timer(Step step) {
        return Timer.builder("dispatch.steps").description("Looking for a driver once, by result")
                .tag("result", step.name().toLowerCase(Locale.ROOT)).register(meters);
    }

    /** Lets running steps finish; what is cut off is due again in ten seconds. */
    @PreDestroy
    void stop() throws InterruptedException {
        threads.shutdown();
        threads.awaitTermination(5, TimeUnit.SECONDS);
    }
}
