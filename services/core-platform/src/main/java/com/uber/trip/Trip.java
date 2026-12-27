package com.uber.trip;

import com.uber.pricing.VehicleTier;
import com.uber.routing.GeoPoint;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A row of the table trips.
 *
 * @param estimatedFare the price the rider agreed to, in the smallest unit of the currency
 * @param finalFare     null until the trip is completed
 * @param version       grows by one with every change; also in every event, so that readers can put
 *                      them in order and recognise repeated ones
 */
public record Trip(UUID tripId, Instant createdAt, UUID riderId, UUID driverId, String cityId, VehicleTier vehicleTier, TripStatus status,
                   double pickupLat, double pickupLng, double dropLat, double dropLng,
                   String currency, long estimatedFare, Long finalFare, BigDecimal surgeMultiplier,
                   Instant assignedAt, Instant arrivedAt, Instant startedAt, Instant completedAt, Instant cancelledAt,
                   Party cancelledBy, CancelReason cancellationReason, long version) {

    static final String COLUMNS = """
            trip_id, created_at, rider_id, driver_id, city_id, vehicle_tier, status, pickup_lat, pickup_lng, drop_lat, drop_lng,
            currency, estimated_fare, final_fare, surge_multiplier, assigned_at, arrived_at, started_at, completed_at, cancelled_at,
            cancelled_by, cancellation_reason, version""";

    public GeoPoint pickup() {
        return new GeoPoint(pickupLat, pickupLng);
    }

    public GeoPoint drop() {
        return new GeoPoint(dropLat, dropLng);
    }

    /** RIDER or DRIVER, or null for somebody who has nothing to do with this trip. */
    public Party partyOf(UUID userId) {
        return userId.equals(riderId) ? Party.RIDER : userId.equals(driverId) ? Party.DRIVER : null;
    }

    /** When it last changed its state. */
    Instant changedAt() {
        Instant latest = createdAt;
        for (Instant at : new Instant[]{assignedAt, arrivedAt, startedAt, completedAt, cancelledAt}) {
            latest = at != null && at.isAfter(latest) ? at : latest;
        }
        return latest;
    }
}
