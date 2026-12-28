package com.uber.dispatch;

import com.uber.common.db.Sql;
import com.uber.common.id.UuidV7;
import com.uber.dispatch.DriverSearch.Candidate;
import com.uber.gateway.GatewayClient;
import com.uber.gateway.GatewayClient.Delivery;
import com.uber.grpc.dispatch.v1.PushRideOfferRequest;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Offers a trip to one driver at a time, and takes the offer back when nothing comes
 * of it. What happens when the driver accepts is in {@link com.uber.trip.Trips#accept}.
 *
 * <p>An offer is first locked in Redis, then saved in Postgres, then shown on the
 * phone: a driver who taps at once finds the offer in the database. No transaction
 * is open while the phone is reached.
 */
@Component
class Offers {

    private static final Logger log = LoggerFactory.getLogger(Offers.class);

    enum Result {
        /** The driver sees it now. */
        MADE,
        /** The driver has just got another offer, a trip, or gone home. */
        TAKEN,
        /** No connection to the phone. */
        NOT_REACHED,
        /** The trip is not ours to offer any more: cancelled, or another pod has taken over. */
        TRIP_GONE,
        ACCEPTED, DECLINED,
        /** No answer in time. */
        EXPIRED
    }

    private final JdbcClient jdbc;
    private final DriverLocks locks;
    private final GatewayClient gateway;
    private final DispatchProperties properties;
    private final MeterRegistry meters;

    Offers(JdbcClient jdbc, DriverLocks locks, GatewayClient gateway, DispatchProperties properties, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.locks = locks;
        this.gateway = gateway;
        this.properties = properties;
        this.meters = meters;
        for (Result result : Result.values()) {   // all from the start: a graph shows 0, not a gap
            count(result);
        }
    }

    Result make(Search trip, Candidate driver) {
        Result result = tryToMake(trip, driver);
        count(result).increment();
        return result;
    }

    private Result tryToMake(Search trip, Candidate driver) {
        UUID offerId = UuidV7.next();
        // From before it is saved: if that takes a second, the phone must not show a second that is over for us.
        long expiresAt = System.currentTimeMillis() + properties.offerTime().toMillis();
        if (!locks.take(trip.cityId(), driver.driverId(), offerId, properties.offerValid().plusSeconds(1))) {
            return Result.TAKEN;
        }
        Result result = Result.TAKEN;
        try {
            if (!save(trip, driver, offerId)) {
                result = stillOurs(trip) ? Result.TAKEN : Result.TRIP_GONE;
                return result;
            }
            Delivery delivery = gateway.offer(PushRideOfferRequest.newBuilder()
                    .setOfferId(offerId.toString()).setTripId(trip.tripId().toString()).setDriverId(driver.driverId().toString())
                    .setPickupLat(trip.pickupLat()).setPickupLng(trip.pickupLng()).setDropLat(trip.dropLat()).setDropLng(trip.dropLng())
                    .setEstimatedFareMinorUnits(trip.estimatedFare()).setCurrency(trip.currency()).setPickupEtaSeconds(driver.etaSeconds())
                    .setExpiresAt(GatewayClient.time(expiresAt))
                    .build());
            // Taking it back fails when the driver was faster than the gateway's answer, or the rider has cancelled.
            result = delivery == Delivery.DELIVERED ? Result.MADE : takeBack(trip, offerId) ? Result.NOT_REACHED : Result.TRIP_GONE;
            if (result == Result.MADE) {
                log.atInfo().addKeyValue("trip_id", trip.tripId()).addKeyValue("driver_id", driver.driverId())
                        .addKeyValue("offer_id", offerId).addKeyValue("eta_seconds", driver.etaSeconds()).log("ride_offered");
            }
            return result;
        } finally {
            if (result != Result.MADE) {
                release(trip.cityId(), driver.driverId(), offerId);
            }
        }
    }

    /**
     * The driver sees the offer without a wait for the disk. If Postgres crashes in that moment, there is no such offer,
     * and the trip looks for a driver again. A driver who accepts has it for certain: that waits, and for all before it.
     */
    private boolean save(Search trip, Candidate driver, UUID offerId) {
        try {
            return jdbc.sql("""
                            UPDATE active_trips
                            SET offer_id = :offer, offer_driver_id = :driver, pickup_eta_seconds = :eta,
                                offer_expires_at = now() + :valid * interval '1 millisecond', next_step_at = now() + :valid * interval '1 millisecond'
                            WHERE trip_id = :trip AND next_step_at = :ours AND driver_id IS NULL AND offer_driver_id IS NULL
                              AND EXISTS (SELECT 1 FROM drivers
                                          WHERE driver_id = :driver AND current_status = 'AVAILABLE' AND kyc_status = 'APPROVED')
                              AND\s""" + Sql.WITHOUT_WAITING_FOR_THE_DISK)
                    .param("offer", offerId).param("driver", driver.driverId()).param("eta", driver.etaSeconds())
                    .param("valid", properties.offerValid().toMillis())
                    .param("trip", trip.tripId()).param("ours", Sql.time(trip.nextStepAt()))
                    .update() == 1;
        } catch (DuplicateKeyException e) {
            return false;   // looks at the offer of another trip: Redis had lost its lock
        }
    }

    private boolean stillOurs(Search trip) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM active_trips WHERE trip_id = :trip AND next_step_at = :ours)")
                .param("trip", trip.tripId()).param("ours", Sql.time(trip.nextStepAt())).query(Boolean.class).single();
    }

    /** The phone was not reached. The driver may get this trip again later: they have never seen it. */
    private boolean takeBack(Search trip, UUID offerId) {
        return jdbc.sql("""
                        UPDATE active_trips SET offer_id = NULL, offer_driver_id = NULL, offer_expires_at = NULL, next_step_at = :ours
                        WHERE offer_id = :offer AND offer_driver_id IS NOT NULL AND\s""" + Sql.WITHOUT_WAITING_FOR_THE_DISK)
                .param("ours", Sql.time(trip.nextStepAt())).param("offer", offerId).update() == 1;
    }

    /** The driver did not answer. @return false when they did, at the last moment */
    boolean expire(Search trip) {
        int expired = jdbc.sql("""
                        UPDATE active_trips SET asked_driver_ids = array_append(asked_driver_ids, offer_driver_id),
                               offer_id = NULL, offer_driver_id = NULL, offer_expires_at = NULL
                        WHERE trip_id = :trip AND offer_id = :offer AND offer_driver_id IS NOT NULL AND next_step_at = :ours
                          AND\s""" + Sql.WITHOUT_WAITING_FOR_THE_DISK)
                .param("trip", trip.tripId()).param("offer", trip.offerId()).param("ours", Sql.time(trip.nextStepAt())).update();
        if (expired == 0) {
            return false;
        }
        release(trip.cityId(), trip.offerDriverId(), trip.offerId());
        count(Result.EXPIRED).increment();
        return true;
    }

    private record Declined(UUID tripId, String cityId) {
    }

    /** @return the trip that needs another driver now; empty when the offer was gone already, which is what the driver wants */
    Optional<UUID> decline(UUID offerId, UUID driverId) {
        Optional<Declined> declined = jdbc.sql("""
                        UPDATE active_trips a SET asked_driver_ids = array_append(asked_driver_ids, offer_driver_id),
                               offer_id = NULL, offer_driver_id = NULL, offer_expires_at = NULL, next_step_at = now()
                        FROM trips t
                        WHERE a.offer_id = :offer AND a.offer_driver_id = :driver AND t.trip_id = a.trip_id AND t.created_at = a.trip_created_at
                        RETURNING t.trip_id, t.city_id""")
                .param("offer", offerId).param("driver", driverId).query(Declined.class).optional();
        declined.ifPresent(d -> {
            release(d.cityId(), driverId, offerId);
            count(Result.DECLINED).increment();
            log.atInfo().addKeyValue("trip_id", d.tripId()).addKeyValue("driver_id", driverId).log("offer_declined");
        });
        return declined.map(Declined::tripId);
    }

    /** For a driver who takes no rides any more: whatever is on their screen goes to somebody else. */
    Optional<UUID> decline(UUID driverId) {
        return jdbc.sql("SELECT offer_id FROM active_trips WHERE offer_driver_id = :driver").param("driver", driverId).query(UUID.class).optional()
                .flatMap(offer -> decline(offer, driverId));
    }

    /** Never fails: a lock that stays is gone after a few seconds. */
    void release(String cityId, UUID driverId, UUID offerId) {
        try {
            locks.release(cityId, driverId, offerId);
        } catch (DataAccessException e) {
            log.atInfo().addKeyValue("driver_id", driverId).log("driver_lock_not_released");
        }
    }

    Counter count(Result result) {
        return Counter.builder("dispatch.offers").description("Offers to drivers by what became of them")
                .tag("result", result.name().toLowerCase(Locale.ROOT)).register(meters);
    }
}
