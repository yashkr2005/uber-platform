package com.uber.trip;

import com.uber.pricing.PricingProperties;
import com.uber.routing.GeoPoint;
import com.uber.routing.Routes;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * What it costs the rider when a trip is cancelled after a driver has set out. One place for
 * the rule: the app shows with it what a tap on "Cancel" would cost, and the cancellation
 * itself calculates with it.
 *
 * <ul>
 * <li>The rider cancels: free for the first minutes after a driver has accepted, and as long as
 *     the driver is much later than promised. "Late" ends when they are at the pickup, not when
 *     they say so.</li>
 * <li>The driver cancels because nobody came: a fee only if they have really waited at the
 *     pickup. Otherwise "nobody there", tapped on arrival, would be a way to earn money.</li>
 * <li>Every other case is free for the rider.</li>
 * </ul>
 */
@Component
class CancellationFees {

    private final PricingProperties pricing;
    private final TripProperties.Cancellation rules;

    CancellationFees(PricingProperties pricing, TripProperties properties) {
        this.pricing = pricing;
        this.rules = properties.cancellation();
    }

    /** "I am here" is true. Wide enough for a GPS between high houses, and for the other side of a big crossing. */
    boolean isNear(GeoPoint driver, GeoPoint pickup) {
        return Routes.meters(driver, pickup) <= rules.nearMeters();
    }

    /**
     * @param pickupEtaSeconds what the driver had promised when they accepted; null if nobody has
     * @param waitingSince     since when the driver has been at the pickup; null if they are not, or we do not know
     */
    long fee(Trip trip, Party who, CancelReason reason, Integer pickupEtaSeconds, Instant waitingSince, Instant now) {
        boolean due = switch (who) {
            case RIDER -> trip.assignedAt() != null && now.isAfter(freeUntil(trip)) && !late(trip, pickupEtaSeconds, waitingSince, now);
            case DRIVER -> reason == CancelReason.RIDER_NOT_THERE && waitingSince != null
                    && !now.isBefore(waitingSince.plus(rules.driverWaits()));
            case SYSTEM -> false;
        };
        return due ? pricing.cities().get(trip.cityId()).cancellationFee() : 0;
    }

    /** Until then the rider can cancel for free in any case. */
    Instant freeUntil(Trip trip) {
        return trip.assignedAt().plus(rules.freeFor());
    }

    private boolean late(Trip trip, Integer pickupEtaSeconds, Instant waitingSince, Instant now) {
        return waitingSince == null && pickupEtaSeconds != null
                && now.isAfter(trip.assignedAt().plus(Duration.ofSeconds(pickupEtaSeconds)).plus(rules.lateAfter()));
    }
}
