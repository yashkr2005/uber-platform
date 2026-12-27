package com.uber.trip;

import com.uber.pricing.VehicleTier;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;

import static com.uber.support.Road.is;
import static com.uber.support.Road.key;
import static org.assertj.core.api.Assertions.assertThat;

/** From the price to the trip: exactly one trip, whatever is sent and how often. */
class BookingIT extends IntegrationTest {

    @Autowired
    Road road;
    @Autowired
    Bookings bookings;
    @Autowired
    @AsAdmin
    JdbcTemplate jdbc;
    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Value("${local.server.port}")
    int port;

    TestApi api;
    Account rider;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        api = new TestApi(port, redis);
        rider = road.login(road.rider());
    }

    @Test
    void aRiderBooksForThePriceTheyWereShown() {
        Answer quote = api.post("/api/v1/quotes", rider.token(), Map.of("pickupLat", Road.PICKUP.lat(), "pickupLng", Road.PICKUP.lng(),
                "dropLat", Road.DROP.lat(), "dropLng", Road.DROP.lng()));
        long shown = quote.body().path("options").get(1).path("amount").asLong();
        Answer booked = book(rider, key(), quote.body().path("quoteToken").asString(), "MINI");
        assertThat(booked.status()).as(booked.text()).isEqualTo(201);
        assertThat(booked.body().path("status").asString()).isEqualTo("REQUESTED");
        assertThat(booked.body().path("fare").asLong()).isEqualTo(shown);
        assertThat(booked.body().path("pickup").path("lat").asDouble()).isEqualTo(Road.PICKUP.lat());
        assertThat(booked.body().path("vehicleTier").asString()).isEqualTo("MINI");
        for (String missing : List.of("driver", "ridePin", "riderName", "pickupEtaSeconds")) {
            assertThat(booked.body().has(missing)).as(missing).isFalse();
        }

        UUID trip = id(booked);
        assertThat(road.events(trip)).containsExactly("TripRequested");
        Map<String, Object> row = jdbc.queryForMap("SELECT *, created_at = uuid_v7_to_timestamptz(trip_id) AS own_partition FROM trips WHERE trip_id = ?", trip);
        assertThat(row).containsEntry("rider_id", rider.id()).containsEntry("estimated_fare", shown).containsEntry("currency", "INR")
                .containsEntry("own_partition", true).containsEntry("pickup_h3_index", "8860145b49fffff");
        assertThat((String) row.get("quote_token_hash")).matches("[0-9a-f]{64}");
        assertThat(api.get("/api/v1/trips/" + trip, rider.token()).body()).isEqualTo(booked.body());
        assertThat(api.get("/api/v1/me/trip", rider.token()).body().path("trip").path("tripId").asString()).isEqualTo(trip.toString());
    }

    /** Roadmap: 100 identical bookings at once create one trip. */
    @Test
    void aHundredIdenticalBookingsAtOnceAreOneTrip() throws Exception {
        String key = key();
        String quote = road.quote(rider.id());
        List<Answer> answers = atOnce(100, i -> bookLikeAnApp(key, quote));
        assertThat(answers).allMatch(BookingIT::booked, "no error");
        assertThat(answers.stream().filter(a -> a.status() == 201)).as("created once").hasSizeLessThanOrEqualTo(1);
        assertThat(answers.stream().map(BookingIT::id).distinct()).as("everybody gets the same trip").hasSize(1);
        oneTrip(rider);
    }

    /** The phone lost the first answer and sends the same again; by then the quote has long expired. */
    @Test
    void aRepeatedBookingGetsItsTripEvenMuchLater() {
        String key = key();
        String quote = road.quote(rider.id());
        UUID trip = id(book(rider, key, quote, "MINI"));
        assertThat(api.post("/api/v1/trips/" + trip + "/cancel", rider.token(), Map.of("reason", "CHANGED_MIND")).status()).isEqualTo(200);
        Answer again = book(rider, key, quote, "MINI");
        assertThat(again.status()).isEqualTo(200);
        assertThat(id(again)).isEqualTo(trip);
        assertThat(again.body().path("status").asString()).as("as it is now, and no new trip").isEqualTo("CANCELLED");
        oneTrip(rider);
    }

    @Test
    void aKeyForOneBookingIsNotGoodForAnother() {
        String key = key();
        String quote = road.quote(rider.id());
        assertThat(book(rider, key, quote, "MINI").status()).isEqualTo(201);
        is(book(rider, key, quote, "PREMIER"), 422, "IDEMPOTENCY_KEY_REUSED");
        is(book(rider, key, road.quote(rider.id()), "MINI"), 422, "IDEMPOTENCY_KEY_REUSED");
        Account other = road.login(road.rider());
        assertThat(book(other, key, road.quote(other.id()), "MINI").status()).as("somebody else may choose the same key").isEqualTo(201);
    }

    /** Fifty phones, one screenshot of a cheap price, fifty keys. */
    @Test
    void aQuoteIsGoodForOneTrip() throws Exception {
        String quote = road.quote(rider.id());
        List<Answer> answers = atOnce(50, i -> bookLikeAnApp(key(), quote));
        assertThat(answers.stream().filter(BookingIT::booked)).hasSize(1);
        assertThat(answers.stream().filter(a -> !booked(a))).allMatch(a -> a.status() == 409);
        UUID trip = id(answers.stream().filter(BookingIT::booked).findFirst().orElseThrow());
        api.post("/api/v1/trips/" + trip + "/cancel", rider.token(), Map.of("reason", "OTHER"));
        is(book(rider, key(), quote, "MINI"), 409, "QUOTE_ALREADY_USED");
        is(book(road.login(road.rider()), key(), quote, "MINI"), 400, "QUOTE_INVALID");
        redis.delete(redis.keys("quote:*"));
        is(book(rider, key(), quote, "MINI"), 409, "QUOTE_ALREADY_USED");   // also when Redis has forgotten everything
        oneTrip(rider);
    }

    /** Twenty quotes, twenty keys, one impatient rider. */
    @Test
    void aRiderIsOnOneTripAtATime() throws Exception {
        List<String> quotes = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            quotes.add(road.quote(rider.id()));
        }
        List<Answer> answers = atOnce(20, i -> bookLikeAnApp(key(), quotes.get(i)));
        assertThat(answers.stream().filter(BookingIT::booked)).hasSize(1);
        assertThat(answers.stream().filter(a -> !booked(a))).allMatch(a -> a.code().equals("TRIP_ALREADY_ACTIVE"));
        oneTrip(rider);
        assertThat(road.count("SELECT count(*) FROM booking_requests WHERE rider_id = ?", rider.id())).as("the others left nothing behind").isEqualTo(1);

        String unused = road.quote(rider.id());
        is(book(rider, key(), unused, "MINI"), 409, "TRIP_ALREADY_ACTIVE");
        UUID trip = jdbc.queryForObject("SELECT trip_id FROM active_trips WHERE rider_id = ?", UUID.class, rider.id());
        api.post("/api/v1/trips/" + trip + "/cancel", rider.token(), Map.of("reason", "OTHER"));
        assertThat(book(rider, key(), unused, "MINI").status()).as("the refusal did not use up the price").isEqualTo(201);
    }

    @Test
    void whatIsMissingOrInventedIsRefused() {
        String quote = road.quote(rider.id());
        for (String bad : new String[]{null, "", "short", "x".repeat(65), "key with spaces in it", "one-key-one-key'--"}) {
            is(book(rider, bad, quote, "MINI"), 400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        is(book(rider, key(), quote.substring(0, quote.length() - 2) + "AA", "MINI"), 400, "QUOTE_INVALID");
        is(book(rider, key(), "", "MINI"), 400, "VALIDATION_FAILED");
        is(book(rider, key(), "x".repeat(3000), "MINI"), 400, "VALIDATION_FAILED");
        assertThat(book(rider, key(), quote, "ROCKET").status()).isEqualTo(400);
        assertThat(book(new Account(null, "", null), key(), quote, "MINI").status()).isEqualTo(401);
        Account driver = road.login(road.driver(VehicleTier.MINI, Road.PICKUP));
        assertThat(book(driver, key(), quote, "MINI").status()).as("a driver account cannot book").isEqualTo(403);
        assertThat(road.count("SELECT count(*) FROM trips WHERE rider_id = ?", rider.id())).isZero();

        Answer booked = api.post("/api/v1/trips", rider.token(), Map.of("quoteToken", quote, "vehicleTier", "AUTO", "riderId", UUID.randomUUID().toString(),
                "fare", 1, "estimatedFare", 1, "status", "COMPLETED", "driverId", UUID.randomUUID().toString()), Map.of("Idempotency-Key", key()));
        assertThat(booked.status()).isEqualTo(201);
        assertThat(jdbc.queryForMap("SELECT rider_id, status, driver_id, estimated_fare > 1000 AS real FROM trips WHERE trip_id = ?", id(booked)))
                .as("fields nobody asked for change nothing")
                .containsEntry("rider_id", rider.id()).containsEntry("status", "REQUESTED").containsEntry("driver_id", null).containsEntry("real", true);
    }

    /** The event cannot be saved: then there is no trip either, and the same request works a moment later. */
    @Test
    void tripAndEventAreSavedTogetherOrNotAtAll() {
        String key = key();
        String quote = road.quote(rider.id());
        jdbc.execute("ALTER TABLE outbox_events ADD CONSTRAINT it_broken CHECK (event_type <> 'TripRequested') NOT VALID");
        try {
            assertThat(book(rider, key, quote, "MINI").status()).isEqualTo(500);
        } finally {
            jdbc.execute("ALTER TABLE outbox_events DROP CONSTRAINT it_broken");
        }
        for (String table : new String[]{"trips", "active_trips", "booking_requests"}) {
            assertThat(road.count("SELECT count(*) FROM " + table + " WHERE rider_id = ?", rider.id())).as(table).isZero();
        }
        assertThat(book(rider, key, quote, "MINI").status()).isEqualTo(201);
    }

    /** Requests are remembered for two days, much longer than a quote is valid. */
    @Test
    void oldRequestsAreForgotten() {
        UUID trip = road.book(rider.id()).tripId();
        jdbc.update("""
                INSERT INTO booking_requests (rider_id, idempotency_key, request_hash, quote_id, trip_id)
                SELECT ?, 'old-request-' || lpad(i::text, 8, '0'), repeat('a', 64),
                       (lpad(to_hex((extract(epoch FROM now() - interval '49 hours') * 1000)::bigint), 12, '0') || '7000' || '8' || lpad(to_hex(i), 15, '0'))::uuid, ?
                FROM generate_series(1, 7000) i""", rider.id(), trip);
        bookings.deleteOld();
        assertThat(road.count("SELECT count(*) FROM booking_requests WHERE rider_id = ?", rider.id())).as("only today's").isEqualTo(1);
    }

    // --- helpers -----------------------------------------------------------------------

    private void oneTrip(Account rider) {
        assertThat(road.count("SELECT count(*) FROM trips WHERE rider_id = ?", rider.id())).isEqualTo(1);
        UUID trip = jdbc.queryForObject("SELECT trip_id FROM trips WHERE rider_id = ?", UUID.class, rider.id());
        assertThat(road.events(trip).stream().filter("TripRequested"::equals)).hasSize(1);
    }

    private Answer book(Account rider, String key, String quote, String tier) {
        return api.post("/api/v1/trips", rider.token(), Map.of("quoteToken", quote, "vehicleTier", tier),
                key == null ? Map.of() : Map.of("Idempotency-Key", key));
    }

    /**
     * After "503, try again shortly" the same request with the same key again. On a very
     * busy machine some requests wait too long for a connection to the database; these
     * tests are about how many trips there are, not about that.
     */
    private Answer bookLikeAnApp(String key, String quote) {
        Answer answer = book(rider, key, quote, "MINI");
        for (int i = 0; i < 20 && answer.status() == 503; i++) {
            answer = book(rider, key, quote, "MINI");
        }
        return answer;
    }

    /** 200: an earlier try of this app has created the trip. */
    private static boolean booked(Answer answer) {
        return answer.status() == 201 || answer.status() == 200;
    }

    private static UUID id(Answer answer) {
        return UUID.fromString(answer.body().path("tripId").asString());
    }

    private static List<Answer> atOnce(int count, IntFunction<Answer> request) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Answer>> running = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < count; i++) {
                int n = i;
                running.add(pool.submit(() -> {
                    go.await();
                    return request.apply(n);
                }));
            }
            go.countDown();
        }
        List<Answer> answers = new ArrayList<>();
        for (Future<Answer> f : running) {
            answers.add(f.get());
        }
        return answers;
    }
}
