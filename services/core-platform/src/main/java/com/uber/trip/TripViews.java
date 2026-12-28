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
     * @param waitingSince     while the driver waits at the pickup: since when it counts. Missing after "I am here" from too far away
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
                           DriverCard driver, Integer pickupEtaSeconds, Instant waitingSince, String ridePin, Long cancellationFee, Instant freeCancellationUntil, String rideCheck,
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

    /**
     * Everything an app needs after it was gone: a tunnel, a restart, a new phone.
     *
     * @param rideCheck for the rider: a question about a trip that is over already
     */
    public record Current(TripView trip, OfferView offer, RideQuestions.Open rideCheck) {
    }

    record Pickup(Integer pickupEtaSeconds, int pinVersion, Instant waitingSince) {
    }

    public TripView of(Trip t, UUID viewer) {
        boolean rider = t.partyOf(viewer) == Party.RIDER;
        Pickup pickup = waitingForStart(t) ? pickup(t.tripId()).orElse(null) : null;
        Pickup forRider = rider ? pickup : null;
        boolean exact = rider || mayKnowPlaces(t.completedAt() != null ? t.completedAt() : t.cancelledAt());
        return new TripView(t.tripId(), t.status(), t.version(), t.vehicleTier(), exact ? t.pickup() : t.pickup().area(), exact ? t.drop() : t.drop().area(),
                t.finalFare() != null ? t.finalFare() : t.status() == TripStatus.CANCELLED ? 0 : t.estimatedFare(), t.currency(), t.surgeMultiplier(),
                t.createdAt(), t.assignedAt(), t.arrivedAt(), t.startedAt(), t.completedAt(), t.cancelledAt(),
                t.cancelledBy(), t.cancellationReason(),
                rider && t.driverId() != null ? driver(t.driverId()) : null,
                forRider == null ? null : forRider.pickupEtaSeconds(),
                pickup == null ? null : pickup.waitingSince(),
                forRider == null ? null : pins.pin(t.tripId(), forRider.pinVersion()),
                forRider == null ? null : fees.fee(t, Party.RIDER, CancelReason.CHANGED_MIND, forRider.pickupEtaSeconds(), forRider.waitingSince(), Instant.now()),
                forRider == null ? null : fees.freeUntil(t),
                rider && mayBeAsked(t) ? questions.openFor(t.tripId()).orElse(null) : null,
                rider ? null : firstName(t.riderId()), rider ? null : ratings.ofRider(t.riderId()));
    }

    public Current current(UUID userId) {
        Optional<Trip> trip = trips.current(userId);
        return new Current(trip.map(t -> of(t, userId)).orElse(null), trip.isPresent() ? null : openOffer(userId).orElse(null),
                questions.openFor(userId, trip.map(Trip::tripId).orElse(null)).orElse(null));
    }

    /**
     * A driver has to find the door, and may have to come back for a lost phone. A day later it is nobody's business
     * any more where their passengers live; the part of the town is enough to recognise a trip.
     *
     * @param ended null as long as it is going on
     */
    static boolean mayKnowPlaces(Instant ended) {
        return ended == null || ended.isAfter(Instant.now().minus(Duration.ofDays(1)));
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
        return jdbc.sql("SELECT pickup_eta_seconds, pin_version, waiting_since FROM active_trips WHERE trip_id = :id")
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
