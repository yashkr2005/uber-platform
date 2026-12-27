package com.uber.trip;

import com.uber.common.db.Sql;
import com.uber.common.id.UuidV7;
import com.uber.common.tracing.Tracing;
import com.uber.common.web.ApiException;
import com.uber.pricing.Quote;
import com.uber.pricing.Quotes;
import com.uber.pricing.VehicleTier;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Books a trip: a rider brings a signed quote and gets a trip that looks for a driver.
 *
 * <p>However often a request is sent (a double tap, a phone that lost the answer in a
 * tunnel, a proxy that tries again), one trip comes of it. The app makes up a key
 * for each booking and sends the same one again with every repetition. The key, the
 * quote and the rider are unique columns, so Postgres decides and not a check that
 * two requests can pass at the same moment.
 */
@Service
public class Bookings {

    private static final Logger log = LoggerFactory.getLogger(Bookings.class);
    /** Much longer than a quote is valid. */
    private static final Duration KEPT = Duration.ofDays(2);

    private final JdbcClient jdbc;
    private final Quotes quotes;
    private final Trips trips;
    private final TripProperties properties;
    private final List<BookingCheck> checks;
    private final MeterRegistry meters;
    private final TransactionTemplate transaction;

    public Bookings(JdbcClient jdbc, Quotes quotes, Trips trips, TripProperties properties, List<BookingCheck> checks,
                    MeterRegistry meters, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.quotes = quotes;
        this.trips = trips;
        this.properties = properties;
        this.checks = checks;
        this.meters = meters;
        this.transaction = new TransactionTemplate(transactions);
        for (Result result : Result.values()) {
            count(result);
        }
    }

    private enum Result { CREATED, REPEATED, KEY_REUSED, QUOTE_USED, TRIP_ACTIVE }

    /** @param created false: an earlier request with this key has created the trip */
    public record Booked(Trip trip, boolean created) {
    }

    private record Request(String requestHash, UUID tripId) {
    }

    /**
     * @param key chosen by the app, new for each booking, the same for each repetition
     * @throws ApiException 422 IDEMPOTENCY_KEY_REUSED (same key, other content), 409 TRIP_ALREADY_ACTIVE,
     *                      409 QUOTE_ALREADY_USED, and those of {@link Quotes#check} and every {@link BookingCheck}
     */
    public Booked book(UUID riderId, String key, String quoteToken, VehicleTier tier) {
        String hash = sha256(tier + "\n" + quoteToken);
        // First of all: a repetition may come when the quote has long expired.
        Optional<Trip> earlier = earlier(riderId, key, hash);
        if (earlier.isPresent()) {
            return new Booked(earlier.get(), false);
        }
        if (trips.current(riderId).isPresent()) {
            // Before the quote is used up. It may also be the trip of this very key, booked a moment ago by a repetition.
            return new Booked(earlier(riderId, key, hash).orElseThrow(() -> refused(Result.TRIP_ACTIVE)), false);
        }
        checks.forEach(check -> check.mayBook(riderId));
        Quote quote = quotes.check(quoteToken, riderId, tier);
        UUID tripId = UuidV7.next();
        Tracing.note("trip_id", tripId);
        Result result = transaction.execute(status -> {
            Result r = save(tripId, riderId, key, hash, quote, quoteToken, tier);
            if (r != Result.CREATED) {
                status.setRollbackOnly();
            }
            return r;
        });
        return switch (result) {
            case CREATED -> {
                Trip trip = trips.find(tripId).orElseThrow();
                count(Result.CREATED).increment();
                trips.changes(TripStatus.REQUESTED, "none").increment();
                log.atInfo().addKeyValue("trip_id", tripId).addKeyValue("city", trip.cityId()).addKeyValue("tier", tier).log("trip_booked");
                trips.tell(new TripChanged(trip, null, null));
                yield new Booked(trip, true);
            }
            // The key or the quote was there. If it was the key, another request with it was faster by a moment.
            case QUOTE_USED -> new Booked(earlier(riderId, key, hash).orElseThrow(() -> refused(Result.QUOTE_USED)), false);
            default -> throw refused(result);
        };
    }

    private Result save(UUID tripId, UUID riderId, String key, String hash, Quote quote, String quoteToken, VehicleTier tier) {
        // Waits while the account is being deleted or blocked (MyAccount, UserBlocks), and then finds none.
        jdbc.sql("SELECT id FROM users WHERE id = :rider AND is_active AND deleted_at IS NULL FOR KEY SHARE").param("rider", riderId)
                .query(UUID.class).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "ACCOUNT_NOT_ACTIVE", "This account cannot book trips"));
        // While another transaction holds the same key or quote, this waits for its end.
        int isNew = jdbc.sql("""
                        INSERT INTO booking_requests (rider_id, idempotency_key, request_hash, quote_id, trip_id)
                        VALUES (:rider, :key, :hash, :quote, :trip) ON CONFLICT DO NOTHING""")
                .param("rider", riderId).param("key", key).param("hash", hash).param("quote", quote.id()).param("trip", tripId)
                .update();
        if (isNew == 0) {
            return Result.QUOTE_USED;
        }
        Instant created = UuidV7.timestamp(tripId);
        Trip trip = jdbc.sql("""
                        INSERT INTO trips (trip_id, created_at, rider_id, city_id, vehicle_tier, pickup_lat, pickup_lng, drop_lat, drop_lng,
                                           pickup_h3_index, currency, estimated_fare, surge_multiplier, quote_token_hash)
                        VALUES (:trip, :created, :rider, :city, :tier, :pickupLat, :pickupLng, :dropLat, :dropLng,
                                :cell, :currency, :fare, :surge, :quoteHash)
                        RETURNING\s""" + Trip.COLUMNS)
                .param("trip", tripId).param("created", Sql.time(created)).param("rider", riderId)
                .param("city", quote.cityId()).param("tier", tier.name())
                .param("pickupLat", quote.pickup().lat()).param("pickupLng", quote.pickup().lng())
                .param("dropLat", quote.drop().lat()).param("dropLng", quote.drop().lng())
                .param("cell", quote.pickupH3()).param("currency", quote.currency()).param("fare", quote.amounts().get(tier))
                .param("surge", BigDecimal.valueOf(quote.surgePercent(), 2)).param("quoteHash", sha256(quoteToken))
                .query(Trip.class).single();
        int first = jdbc.sql("""
                        INSERT INTO active_trips (rider_id, trip_id, trip_created_at, search_ends_at, trace_parent)
                        VALUES (:rider, :trip, :created, now() + :search * interval '1 millisecond', :here) ON CONFLICT (rider_id) DO NOTHING""")
                .param("rider", riderId).param("trip", tripId).param("created", Sql.time(created))
                .param("search", properties.searchTime().toMillis()).param("here", Tracing.here()).update();   // everything that follows belongs to this tap
        if (first == 0) {
            return Result.TRIP_ACTIVE;
        }
        trips.addEvent(trip, created, Map.of("vehicle_tier", tier.name()));
        return Result.CREATED;
    }

    private Optional<Trip> earlier(UUID riderId, String key, String hash) {
        Optional<Request> request = jdbc.sql("SELECT request_hash, trip_id FROM booking_requests WHERE rider_id = :rider AND idempotency_key = :key")
                .param("rider", riderId).param("key", key).query(Request.class).optional();
        if (request.isEmpty()) {
            return Optional.empty();
        }
        if (!request.get().requestHash().equals(hash)) {
            throw refused(Result.KEY_REUSED);
        }
        count(Result.REPEATED).increment();
        return trips.find(request.get().tripId());
    }

    private ApiException refused(Result why) {
        count(why).increment();
        return switch (why) {
            case KEY_REUSED -> new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key belongs to another booking; use a new one for each booking");
            case QUOTE_USED -> new ApiException(HttpStatus.CONFLICT, "QUOTE_ALREADY_USED",
                    "This price was used for another booking; ask for a new one");
            case TRIP_ACTIVE -> new ApiException(HttpStatus.CONFLICT, "TRIP_ALREADY_ACTIVE", "You already have a trip; see /api/v1/me/trip");
            case CREATED, REPEATED -> throw new IllegalArgumentException(why.name());
        };
    }

    /** quote_id is a UUIDv7, so the unique index on it finds the old rows. */
    @Scheduled(initialDelay = 10, fixedDelay = 60, timeUnit = TimeUnit.MINUTES)
    void deleteOld() {
        try {
            int deleted;
            do {
                deleted = jdbc.sql("""
                                DELETE FROM booking_requests WHERE quote_id IN (
                                    SELECT quote_id FROM booking_requests WHERE quote_id < :before
                                    ORDER BY quote_id LIMIT 5000 FOR UPDATE SKIP LOCKED)""")
                        .param("before", UuidV7.lowerBound(Instant.now().minus(KEPT))).update();
            } while (deleted > 0);
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("booking_requests_not_cleaned");
        }
    }

    private Counter count(Result result) {
        return Counter.builder("trips.bookings").description("Booking requests by result")
                .tag("result", result.name().toLowerCase(Locale.ROOT)).register(meters);
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);   // every JDK has SHA-256
        }
    }
}
