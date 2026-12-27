package com.uber.trip;

import com.uber.common.background.RedisRounds;
import com.uber.common.db.Sql;
import com.uber.gateway.GatewayClient;
import io.opentelemetry.context.Context;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Lets the rider see the car on the map from the moment a driver has accepted until
 * the trip ends, and not a second longer.
 *
 * <p>location-gateway does the work and remembers it in Redis ({@code
 * trip:live:{driver}}). This class tells it, and makes sure that it has heard:
 * <ul>
 *   <li><b>the end</b> is written down in the transaction that ends the trip (table
 *       tracking_stops) and sent again until a gateway has confirmed it. Otherwise a
 *       former passenger could follow a driver home;</li>
 *   <li><b>the beginning</b> is checked every 30 seconds for all running trips, and at
 *       once after a restart of Redis: nobody would see their car any more.</li>
 * </ul>
 */
@Component
class LiveTracking {

    private static final Logger log = LoggerFactory.getLogger(LiveTracking.class);
    private static final int PAGE = 500;

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final GatewayClient gateway;
    private final RedisRounds rounds;
    private final ExecutorService threads = Context.taskWrapping(Executors.newVirtualThreadPerTaskExecutor());   // stays in the trace of the ride

    LiveTracking(JdbcClient jdbc, StringRedisTemplate redis, GatewayClient gateway, RedisRounds rounds) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.gateway = gateway;
        this.rounds = rounds;
    }

    private record Ride(UUID tripId, UUID driverId, UUID riderId) {
    }

    private record Stop(UUID tripId, UUID driverId) {
    }

    /** At once, but not while the driver waits for the answer to a tap. */
    @EventListener
    void on(TripChanged change) {
        Trip trip = change.trip();
        if (trip.status() == TripStatus.DRIVER_ASSIGNED) {
            threads.execute(() -> gateway.track(trip.tripId(), trip.driverId(), trip.riderId(), true));
        } else if (trip.status().ended() && trip.driverId() != null) {
            threads.execute(() -> stop(new Stop(trip.tripId(), trip.driverId())));
        }
    }

    private boolean stop(Stop stop) {
        if (!gateway.track(stop.tripId(), stop.driverId(), null, false)) {
            return false;
        }
        try {
            jdbc.sql("DELETE FROM tracking_stops WHERE trip_id = :trip AND " + Sql.WITHOUT_WAITING_FOR_THE_DISK).param("trip", stop.tripId()).update();
            return true;
        } catch (DataAccessException | TransactionException e) {
            return false;   // sent once more, which does no harm
        }
    }

    @Scheduled(fixedDelay = 5, timeUnit = TimeUnit.SECONDS)
    void repeatStops() {
        try {
            List<Stop> open = jdbc.sql("""
                            SELECT trip_id, driver_id FROM tracking_stops WHERE created_at < now() - interval '3 seconds'
                            ORDER BY created_at LIMIT 500""").query(Stop.class).list();
            for (Stop stop : open) {
                if (!stop(stop)) {
                    log.atWarn().addKeyValue("waiting", open.size()).log("tracking_stops_not_confirmed");
                    return;   // no gateway answers: the others would fail as well
                }
            }
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("tracking_stops_not_read");
        }
    }

    /** Only reads, as long as everything is there: one round trip to Redis for 500 trips. */
    @Scheduled(fixedDelay = 2, timeUnit = TimeUnit.SECONDS)
    void startMissing() {
        rounds.run("trip:live:checked", Duration.ofSeconds(30), this::startAllMissing);
    }

    /** @return false when no gateway answers */
    boolean startAllMissing() {
        UUID after = new UUID(0, 0);
        for (List<Ride> page = rides(after); !page.isEmpty(); page = rides(after)) {
            after = page.getLast().riderId();
            List<String> live = redis.opsForValue().multiGet(page.stream().map(r -> "trip:live:{" + r.driverId() + "}").toList());
            for (int i = 0; i < page.size(); i++) {
                Ride ride = page.get(i);
                if (!(ride.tripId() + " " + ride.riderId()).equals(live.get(i))
                        && !gateway.track(ride.tripId(), ride.driverId(), ride.riderId(), true)) {
                    return false;
                }
            }
        }
        return true;
    }

    private List<Ride> rides(UUID after) {
        return jdbc.sql("""
                        SELECT trip_id, driver_id, rider_id FROM active_trips
                        WHERE driver_id IS NOT NULL AND rider_id > :after ORDER BY rider_id LIMIT :page""")
                .param("after", after).param("page", PAGE).query(Ride.class).list();
    }

    @PreDestroy
    void stop() throws InterruptedException {
        threads.shutdown();
        threads.awaitTermination(2, TimeUnit.SECONDS);   // what is cut off is repeated by another pod
    }
}
