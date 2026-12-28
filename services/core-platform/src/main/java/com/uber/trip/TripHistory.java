package com.uber.trip;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.uber.common.db.ReadReplica;
import com.uber.common.db.Sql;
import com.uber.common.id.UuidV7;
import com.uber.common.web.ApiException;
import com.uber.pricing.VehicleTier;
import com.uber.routing.GeoPoint;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * "Your trips", newest first, a page at a time, for riders and drivers.
 *
 * <p>The next page starts after the last trip of this one, not at "row 200". With an offset
 * the database reads all rows before it and throws them away, and a trip that is booked
 * meanwhile moves everything by one, so that a trip appears twice or never. The ID of a trip
 * contains the time it was created, so the ID alone is the whole bookmark.
 */
@Service
public class TripHistory {

    static final int MAX_PAGE = 50;
    /** "Newer than everything". */
    private static final UUID NEWEST = new UUID(0xFFFF_FFFF_FFFF_7FFFL, 0xBFFF_FFFF_FFFF_FFFFL);

    private final ReadReplica replica;

    TripHistory(ReadReplica replica) {
        this.replica = replica;
    }

    /**
     * @param fare     what the rider pays; for a cancelled trip the cancellation fee, mostly 0
     * @param refunded of that, what they got back
     * @param payment  for the rider: PENDING, PAID, FAILED or WAIVED; null if there is nothing to pay
     * @param earned   for the driver: their share
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Entry(UUID tripId, TripStatus status, VehicleTier vehicleTier, GeoPoint pickup, GeoPoint drop, Instant createdAt, Instant endedAt,
                        long fare, String currency, Long refunded, String payment, Long earned) {
    }

    /** @param next for the following page; null: that was all */
    public record Page(List<Entry> trips, UUID next) {
    }

    private record Row(UUID tripId, String status, String vehicleTier, double pickupLat, double pickupLng, double dropLat, double dropLng,
                       Instant createdAt, Instant endedAt, long estimatedFare, Long finalFare, String currency,
                       String paymentStatus, Long refunded, Long earned) {
    }

    /** @param after the {@code next} of the page before, or null */
    public Page page(UUID userId, Party as, UUID after, int limit) {
        if (after != null && after.version() != 7) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "after must be the value of next");
        }
        UUID start = after == null ? NEWEST : after;
        List<Row> rows = replica.read(userId, db -> db.sql(sql(as))
                .param("user", userId).param("until", Sql.time(after == null ? Instant.now().plusSeconds(60) : UuidV7.timestamp(after)))
                .param("after", start).param("limit", limit + 1).query(Row.class).list());
        boolean more = rows.size() > limit;
        List<Entry> entries = rows.stream().limit(limit).map(r -> entry(r, as)).toList();
        return new Page(entries, more ? entries.getLast().tripId() : null);
    }

    /** The time first: it leaves out the monthly tables that are too new. The order is that of the index. */
    static String sql(Party as) {
        return """
                SELECT t.trip_id, t.status, t.vehicle_tier, t.pickup_lat, t.pickup_lng, t.drop_lat, t.drop_lng, t.created_at,
                       coalesce(t.completed_at, t.cancelled_at) AS ended_at, t.estimated_fare, t.final_fare, t.currency,
                       p.status AS payment_status, p.refunded, p.driver_share AS earned
                FROM trips t LEFT JOIN payments p ON p.trip_id = t.trip_id
                WHERE t.""" + (as == Party.RIDER ? "rider_id" : "driver_id") + """
                 = :user AND t.created_at <= :until AND (t.created_at, t.trip_id) < (:until, :after)
                ORDER BY t.created_at DESC, t.trip_id DESC LIMIT :limit""";
    }

    private static Entry entry(Row r, Party as) {
        TripStatus status = TripStatus.valueOf(r.status());
        long fare = r.finalFare() != null ? r.finalFare() : status == TripStatus.CANCELLED ? 0 : r.estimatedFare();
        boolean rider = as == Party.RIDER;
        GeoPoint pickup = new GeoPoint(r.pickupLat(), r.pickupLng());
        GeoPoint drop = new GeoPoint(r.dropLat(), r.dropLng());
        boolean exact = rider || TripViews.mayKnowPlaces(r.endedAt());
        return new Entry(r.tripId(), status, VehicleTier.valueOf(r.vehicleTier()), exact ? pickup : pickup.area(),
                exact ? drop : drop.area(), r.createdAt(), r.endedAt(), fare, r.currency(),
                rider && r.refunded() != null && r.refunded() > 0 ? r.refunded() : null, rider ? r.paymentStatus() : null, rider ? null : r.earned());
    }
}
