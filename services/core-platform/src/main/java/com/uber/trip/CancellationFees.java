package com.uber.trip;

import com.uber.pricing.PricingProperties;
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
 *     the driver is much later than promised.</li>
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

    /** @param pickupEtaSeconds what the driver had promised when they accepted; null if nobody has */
    long fee(Trip trip, Party who, CancelReason reason, Integer pickupEtaSeconds, Instant now) {
        boolean due = switch (who) {
            case RIDER -> trip.assignedAt() != null && now.isAfter(freeUntil(trip)) && !late(trip, pickupEtaSeconds, now);
            case DRIVER -> reason == CancelReason.RIDER_NOT_THERE && trip.arrivedAt() != null
                    && !now.isBefore(trip.arrivedAt().plus(rules.driverWaits()));
            case SYSTEM -> false;
        };
        return due ? pricing.cities().get(trip.cityId()).cancellationFee() : 0;
    }

    /** Until then the rider can cancel for free in any case. */
    Instant freeUntil(Trip trip) {
        return trip.assignedAt().plus(rules.freeFor());
    }

    private boolean late(Trip trip, Integer pickupEtaSeconds, Instant now) {
        return trip.arrivedAt() == null && pickupEtaSeconds != null
                && now.isAfter(trip.assignedAt().plus(Duration.ofSeconds(pickupEtaSeconds)).plus(rules.lateAfter()));
    }
}
