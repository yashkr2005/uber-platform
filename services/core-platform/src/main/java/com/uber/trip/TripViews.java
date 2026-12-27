package com.uber.trip;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.uber.pricing.VehicleTier;
import com.uber.routing.GeoPoint;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * What a rider or a driver gets to see of a trip. Not the row itself: the driver
 * must never see the PIN, and neither side the other's full name.
 */
@Component
public class TripViews {

    private final JdbcClient jdbc;
    private final Trips trips;
    private final RidePins pins;
    private final CancellationFees fees;
    private final Ratings ratings;
    private final RideQuestions questions;
    private final Duration offerGrace;

    /** @param offerGrace an answer is taken so much longer than the driver is told */
    public TripViews(JdbcClient jdbc, Trips trips, RidePins pins, CancellationFees fees, Ratings ratings, RideQuestions questions,
                     @Value("${uber.dispatch.offer-grace}") Duration offerGrace) {
        this.jdbc = jdbc;
        this.trips = trips;
        this.pins = pins;
        this.fees = fees;
        this.ratings = ratings;
        this.questions = questions;
        this.offerGrace = offerGrace;
    }

    public record DriverCard(UUID driverId, String name, String vehiclePlate, String vehicleModel, BigDecimal ratingAvg) {
    }

    /**
     * @param fare             what the rider pays, in the smallest unit of the currency; after a cancellation, the fee for it
     * @param surge            1.40 = 40% more than normal, already in the fare
     * @param driver           for the rider, once there is one
     * @param pickupEtaSeconds for the rider: how long the driver needed to the pickup when they accepted
     * @param ridePin          for the rider only, until the ride starts
     * @param cancellationFee  for the rider, until the ride starts: what it costs to cancel now
     * @param freeCancellationUntil for the rider: until then it costs nothing
     * @param rideCheck        for the rider: "Is everything all right?", and why we ask; answer with POST /api/v1/trips/{id}/ride-check
     * @param riderName        for the driver
     * @param riderRating      for the driver
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TripView(UUID tripId, TripStatus status, long version, VehicleTier vehicleTier, GeoPoint pickup, GeoPoint drop,
                           long fare, String currency, BigDecimal surge,
                           Instant createdAt, Instant assignedAt, Instant arrivedAt, Instant startedAt, Instant completedAt, Instant cancelledAt,
                           Party cancelledBy, CancelReason cancellationReason,
                           DriverCard driver, Integer pickupEtaSeconds, String ridePin, Long cancellationFee, Instant freeCancellationUntil, String rideCheck,
                           String riderName, BigDecimal riderRating) {
        /** Without the PIN. */
        @Override
        public String toString() {
            return "TripView[" + tripId + ", " + status + "]";
        }
    }

    /** @param fare of the whole trip; the driver decides with it */
    public record OfferView(UUID offerId, UUID tripId, GeoPoint pickup, GeoPoint drop, long fare, String currency,
                            int pickupEtaSeconds, long expiresInMs) {
    }

    /** Everything an app needs after it was gone: a tunnel, a restart, a new phone. */
    public record Current(TripView trip, OfferView offer) {
    }

    record Pickup(Integer pickupEtaSeconds, int pinVersion) {
    }

    public TripView of(Trip t, UUID viewer) {
        boolean rider = t.partyOf(viewer) == Party.RIDER;
        Pickup pickup = rider && waitingForStart(t) ? pickup(t.tripId()).orElse(null) : null;
        return new TripView(t.tripId(), t.status(), t.version(), t.vehicleTier(), t.pickup(), t.drop(),
                t.finalFare() != null ? t.finalFare() : t.status() == TripStatus.CANCELLED ? 0 : t.estimatedFare(), t.currency(), t.surgeMultiplier(),
                t.createdAt(), t.assignedAt(), t.arrivedAt(), t.startedAt(), t.completedAt(), t.cancelledAt(),
                t.cancelledBy(), t.cancellationReason(),
                rider && t.driverId() != null ? driver(t.driverId()) : null,
                pickup == null ? null : pickup.pickupEtaSeconds(),
                pickup == null ? null : pins.pin(t.tripId(), pickup.pinVersion()),
                pickup == null ? null : fees.fee(t, Party.RIDER, CancelReason.CHANGED_MIND, pickup.pickupEtaSeconds(), Instant.now()),
                pickup == null ? null : fees.freeUntil(t),
                rider && mayBeAsked(t) ? questions.openFor(t.tripId()).orElse(null) : null,
                rider ? null : firstName(t.riderId()), rider ? null : ratings.ofRider(t.riderId()));
    }

    public Current current(UUID userId) {
        Optional<Trip> trip = trips.current(userId);
        return new Current(trip.map(t -> of(t, userId)).orElse(null), trip.isPresent() ? null : openOffer(userId).orElse(null));
    }

    private Optional<OfferView> openOffer(UUID driverId) {
        record Row(UUID offerId, UUID tripId, double pickupLat, double pickupLng, double dropLat, double dropLng,
                   long estimatedFare, String currency, int pickupEtaSeconds, long expiresInMs) {
        }
        return jdbc.sql("""
                        SELECT a.offer_id, t.trip_id, t.pickup_lat, t.pickup_lng, t.drop_lat, t.drop_lng, t.estimated_fare, t.currency,
                               a.pickup_eta_seconds, (extract(epoch FROM a.offer_expires_at - now()) * 1000)::bigint - :grace AS expires_in_ms
                        FROM active_trips a JOIN trips t ON t.trip_id = a.trip_id AND t.created_at = a.trip_created_at
                        WHERE a.offer_driver_id = :driver""")
                .param("driver", driverId).param("grace", offerGrace.toMillis()).query(Row.class).optional()
                .filter(r -> r.expiresInMs() > 0)
                .map(r -> new OfferView(r.offerId(), r.tripId(), new GeoPoint(r.pickupLat(), r.pickupLng()), new GeoPoint(r.dropLat(), r.dropLng()),
                        r.estimatedFare(), r.currency(), r.pickupEtaSeconds(), r.expiresInMs()));
    }

    /** During the ride, and a while after it: a driver who ends the trip does not end the question. */
    private static boolean mayBeAsked(Trip t) {
        return t.startedAt() != null && (t.completedAt() == null || t.completedAt().isAfter(Instant.now().minus(Duration.ofHours(1))));
    }

    static boolean waitingForStart(Trip t) {
        return t.status() == TripStatus.DRIVER_ASSIGNED || t.status() == TripStatus.DRIVER_ARRIVED;
    }

    Optional<Pickup> pickup(UUID tripId) {
        return jdbc.sql("SELECT pickup_eta_seconds, pin_version FROM active_trips WHERE trip_id = :id")
                .param("id", tripId).query(Pickup.class).optional();
    }

    /** The first name only: enough to find each other, too little to find out where somebody lives. */
    DriverCard driver(UUID driverId) {
        return jdbc.sql("""
                        SELECT d.driver_id, split_part(btrim(u.full_name), ' ', 1) AS name, d.vehicle_plate, d.vehicle_model, d.rating_avg
                        FROM drivers d JOIN users u ON u.id = d.driver_id WHERE d.driver_id = :id""")
                .param("id", driverId).query(DriverCard.class).single();
    }

    private String firstName(UUID userId) {
        return jdbc.sql("SELECT split_part(btrim(full_name), ' ', 1) FROM users WHERE id = :id").param("id", userId).query(String.class).single();
    }
}
