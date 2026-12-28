package com.uber.payment;

import com.uber.common.background.Leases;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Looks for trips that are over and have no payment. {@link TripCharges} makes them from the events in Kafka, a moment
 * after the end. If an event is lost, with a Kafka that lost its disk or a backup of Postgres that is a minute older
 * than Kafka, nobody would ever charge that ride. What counts is the trip in Postgres, so this reads it there.
 */
@Component
class MissedTrips {

    private static final Logger log = LoggerFactory.getLogger(MissedTrips.class);
    private static final String LEASE = "missed-trips";
    private static final int AT_ONCE = 500;
    /** The first look of a pod goes further back: it may be the first one after a restore. */
    private static final Duration FIRST = Duration.ofDays(3);
    /** No ride takes so long, and the look before this one was some minutes ago. */
    private static final Duration LATER = Duration.ofHours(6);

    private record Missed(UUID tripId, boolean completed, UUID riderId, UUID driverId, long fare, String currency) {
    }

    private final JdbcClient jdbc;
    private final Payments payments;
    private final Leases leases;
    private final Counter found;
    private boolean looked;

    MissedTrips(JdbcClient jdbc, Payments payments, Leases leases, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.leases = leases;
        this.found = Counter.builder("payments.missed.trips").description("Trips that had ended and got their payment only because somebody looked for them")
                .register(meters);
    }

    @Scheduled(initialDelayString = "${uber.payments.look-for-missed-trips}", fixedDelayString = "${uber.payments.look-for-missed-trips}")
    void look() {
        try {
            if (leases.hold(LEASE, Duration.ofMinutes(5))) {
                look(looked ? LATER : FIRST, Duration.ofMinutes(10));
                looked = true;
                leases.release(LEASE);
            }
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("missed_trips_not_looked_for");
        }
    }

    /**
     * @param booked at most so long ago
     * @param ended  at least so long ago: before that, the event is probably only on its way
     * @return how many trips got their payment
     */
    int look(Duration booked, Duration ended) {
        int all = 0;
        for (int opened = AT_ONCE; opened == AT_ONCE; all += opened) {
            List<Missed> missed = jdbc.sql("""
                            SELECT t.trip_id, t.status = 'COMPLETED' AS completed, t.rider_id, t.driver_id, t.final_fare AS fare, t.currency FROM trips t
                            WHERE t.created_at > now() - :booked * interval '1 millisecond' AND t.status IN ('COMPLETED', 'CANCELLED')
                              AND t.final_fare > 0 AND t.driver_id IS NOT NULL
                              AND coalesce(t.completed_at, t.cancelled_at) < now() - :ended * interval '1 millisecond'
                              AND NOT EXISTS (SELECT 1 FROM payments p WHERE p.trip_id = t.trip_id)
                            LIMIT :limit""")
                    .param("booked", booked.toMillis()).param("ended", ended.toMillis()).param("limit", AT_ONCE).query(Missed.class).list();
            opened = 0;
            for (Missed trip : missed) {
                if (payments.open(trip.tripId(), trip.completed() ? Payment.Kind.FARE : Payment.Kind.CANCELLATION_FEE,
                        trip.riderId(), trip.driverId(), trip.fare(), trip.currency())) {
                    opened++;
                }
            }
        }
        if (all > 0) {
            found.increment(all);
            log.atError().addKeyValue("trips", all).log("trips_without_payment_found");
        }
        return all;
    }
}
