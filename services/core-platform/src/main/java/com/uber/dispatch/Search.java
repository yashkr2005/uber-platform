package com.uber.dispatch;

import com.uber.pricing.VehicleTier;
import com.uber.routing.GeoPoint;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * A trip that looks for a driver, taken by this pod for a few seconds.
 *
 * @param nextStepAt until when it is ours. Also our proof: every change names it, so if another pod has
 *                   taken over meanwhile, ours changes nothing
 * @param asked      IDs of drivers who declined or did not answer, separated by commas
 * @param offerId    of the driver asked last, whose time is up; null if nobody is asked
 * @param over       nobody has been found for long enough
 * @param lateMs     how long ago somebody should have looked for a driver
 * @param traceParent of the booking, see {@link com.uber.common.tracing.Tracing}
 */
record Search(UUID tripId, String cityId, VehicleTier vehicleTier, double pickupLat, double pickupLng, double dropLat, double dropLng,
              long estimatedFare, String currency, Instant nextStepAt, String asked,
              UUID offerId, UUID offerDriverId, boolean over, String traceParent, long lateMs) {

    GeoPoint pickup() {
        return new GeoPoint(pickupLat, pickupLng);
    }

    List<UUID> askedDrivers() {
        return asked.isEmpty() ? List.of() : Arrays.stream(asked.split(",")).map(UUID::fromString).toList();
    }
}
