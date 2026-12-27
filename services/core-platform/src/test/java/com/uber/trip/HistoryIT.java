package com.uber.trip;

import com.uber.common.db.Sql;
import com.uber.common.id.UuidV7;
import com.uber.pricing.VehicleTier;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.uber.support.Road.is;
import static org.assertj.core.api.Assertions.assertThat;

/** Past trips page by page, and the stars for them. */
class HistoryIT extends IntegrationTest {

    @Autowired
    Road road;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    StringRedisTemplate redis;
    @Value("${local.server.port}")
    int port;

    TestApi api;
    Account rider;
    Account driver;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        api = new TestApi(port, redis);
        rider = road.login(road.rider());
        driver = road.login(road.driver(VehicleTier.MINI, Road.PICKUP));
        jdbc.queryForObject("SELECT ensure_monthly_partitions('trips', (now() - interval '2 months')::date, 3)", Integer.class);
    }

    /** 45 trips over two months, two of them in the same millisecond, and new ones are booked while the rider scrolls. */
    @Test
    void everyTripIsThereOnce() {
        List<UUID> expected = new ArrayList<>();
        Instant now = Instant.now();
        for (int i = 0; i < 45; i++) {
            expected.add(ended(now.minus(Duration.ofHours(32L * (i == 7 ? 6 : i) + 1)), "COMPLETED"));
        }
        ended(road.rider(), driver.id(), now, "COMPLETED");
        List<UUID> seen = new ArrayList<>();
        String after = "";
        int pages = 0;
        do {
            Answer page = api.get("/api/v1/me/trips?limit=10" + after, rider.token());
            assertThat(page.status()).as(page.text()).isEqualTo(200);
            for (JsonNode trip : page.body().path("trips")) {
                seen.add(UUID.fromString(trip.path("tripId").asString()));
            }
            JsonNode next = page.body().path("next");
            after = next.isNull() ? null : "&after=" + next.asString();
            ended(Instant.now(), "CANCELLED");
            pages++;
        } while (after != null);
        assertThat(pages).isEqualTo(5);
        assertThat(seen).containsExactlyInAnyOrderElementsOf(expected).doesNotHaveDuplicates();
        assertThat(seen.stream().map(UuidV7::timestamp).toList()).as("newest first").isSortedAccordingTo(java.util.Comparator.reverseOrder());
    }

    @Test
    void eachRoleSeesTheirOwnTripsAndNumbers() {
        UUID done = ended(Instant.now().minusSeconds(5_000), "COMPLETED");
        ended(Instant.now().minusSeconds(9_000), "CANCELLED");
        jdbc.update("""
                INSERT INTO payments (payment_id, trip_id, kind, rider_id, driver_id, currency, amount, tax, platform_fee, driver_share, status, failure_code)
                VALUES (?, ?, 'FARE', ?, ?, 'INR', 10500, 500, 2000, 8000, 'FAILED', 'x')""", UuidV7.next(), done, rider.id(), driver.id());
        JsonNode forRider = api.get("/api/v1/me/trips", rider.token()).body();
        assertThat(forRider.path("trips").size()).isEqualTo(2);
        JsonNode newest = forRider.path("trips").get(0);
        assertThat(newest.path("fare").asLong()).isEqualTo(10_500);
        assertThat(newest.path("payment").asString()).isEqualTo("FAILED");
        assertThat(newest.has("earned")).isFalse();
        assertThat(newest.path("pickup").path("lat").asDouble()).isEqualTo(Road.PICKUP.lat());
        assertThat(forRider.path("trips").get(1).path("fare").asLong()).as("cancelled without a fee").isZero();
        assertThat(forRider.path("next").isNull()).isTrue();
        JsonNode forDriver = api.get("/api/v1/me/trips", driver.token()).body().path("trips").get(0);
        assertThat(forDriver.path("earned").asLong()).isEqualTo(8_000);
        assertThat(forDriver.has("payment")).as("whether the rider has paid is not the driver's business").isFalse();
        assertThat(api.get("/api/v1/me/trips", road.login(road.rider()).token()).body().path("trips").size()).isZero();
        assertThat(api.get("/api/v1/me/trips", null).status()).isEqualTo(401);
        assertThat(api.get("/api/v1/me/trips?limit=0", rider.token()).status()).isEqualTo(400);
        assertThat(api.get("/api/v1/me/trips?limit=51", rider.token()).status()).isEqualTo(400);
        assertThat(api.get("/api/v1/me/trips?after=2026", rider.token()).status()).isEqualTo(400);
        is(api.get("/api/v1/me/trips?after=" + UUID.randomUUID(), rider.token()), 400, "INVALID_CURSOR");
    }

    /** The real query, explained by Postgres: by an index, and without the months that cannot have anything. */
    @Test
    void aPageReadsAnIndexAndNoWholeTable() {
        for (Party as : new Party[]{Party.RIDER, Party.DRIVER}) {
            String plan = String.join("\n", JdbcClient.create(jdbc).sql("EXPLAIN " + TripHistory.sql(as))
                    .param("user", rider.id()).param("until", Sql.time(Instant.now())).param("after", UuidV7.next()).param("limit", 21)
                    .query(String.class).list());
            YearMonth now = YearMonth.now(ZoneOffset.UTC);
            assertThat(plan).contains(as == Party.RIDER ? "rider_id" : "driver_id").contains("Index").doesNotContain("Seq Scan on trips")
                    .contains(table(now)).doesNotContain(table(now.plusMonths(1)));
        }
    }

    private static String table(YearMonth month) {
        return "trips_" + month.format(DateTimeFormatter.ofPattern("yyyy_MM"));
    }

    // --- Ratings --------------------------------------------------------------------------------

    @Test
    void eachSideRatesOnce() {
        UUID trip = ended(Instant.now().minusSeconds(3_600), "COMPLETED");
        String path = "/api/v1/trips/" + trip + "/rating";
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) {
                pool.execute(() -> assertThat(api.post(path, rider.token(), Map.of("stars", 1)).status()).isEqualTo(204));
            }
        }
        is(api.post(path, rider.token(), Map.of("stars", 5)), 409, "ALREADY_RATED");
        assertThat(api.post(path, driver.token(), Map.of("stars", 4)).status()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT rating_avg::text FROM drivers WHERE driver_id = ?", String.class, driver.id()))
                .as("(10 x 5 + 1) / 11: one bad evening is not the end").isEqualTo("4.64");
        assertThat(road.count("SELECT ratings FROM rating_totals WHERE user_id = ?", driver.id())).isEqualTo(1);
        assertThat(api.get("/api/v1/trips/" + trip, driver.token()).body().path("riderRating").asString()).isEqualTo("4.91");
        assertThat(api.get("/api/v1/trips/" + trip, rider.token()).body().has("riderRating")).isFalse();

        is(api.post(path, road.login(road.rider()).token(), Map.of("stars", 1)), 404, "TRIP_NOT_FOUND");
        for (Object stars : new Object[]{0, 6, "five", ""}) {
            assertThat(api.post(path, rider.token(), Map.of("stars", stars)).status()).as("" + stars).isEqualTo(400);
        }
        is(api.post("/api/v1/trips/" + ended(Instant.now().minusSeconds(60), "CANCELLED") + "/rating", rider.token(), Map.of("stars", 1)), 409, "RATING_CLOSED");
        is(api.post("/api/v1/trips/" + ended(Instant.now().minus(Duration.ofDays(8)), "COMPLETED") + "/rating", rider.token(), Map.of("stars", 1)), 409, "RATING_CLOSED");
    }

    /** Twenty riders at the same moment: every star counts. */
    @Test
    void ratingsAtTheSameMomentAllCount() {
        List<Runnable> all = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Account one = road.login(road.rider());
            UUID trip = ended(one.id(), driver.id(), Instant.now().minusSeconds(60 + i), "COMPLETED");
            all.add(() -> assertThat(api.post("/api/v1/trips/" + trip + "/rating", one.token(), Map.of("stars", 3)).status()).isEqualTo(204));
        }
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            all.forEach(pool::execute);
        }
        assertThat(jdbc.queryForMap("SELECT stars, ratings FROM rating_totals WHERE user_id = ?", driver.id())).containsEntry("stars", 60L).containsEntry("ratings", 20);
    }

    private UUID ended(Instant at, String status) {
        return ended(rider.id(), driver.id(), at, status);
    }

    private UUID ended(UUID rider, UUID driver, Instant at, String status) {
        UUID id = new UUID(UuidV7.lowerBound(at).getMostSignificantBits(), UuidV7.next().getLeastSignificantBits());
        Timestamp time = Timestamp.from(UuidV7.timestamp(id));
        boolean completed = status.equals("COMPLETED");
        jdbc.update("""
                INSERT INTO trips (trip_id, created_at, rider_id, driver_id, city_id, vehicle_tier, status, pickup_lat, pickup_lng, drop_lat, drop_lng,
                                   pickup_h3_index, currency, estimated_fare, final_fare, quote_token_hash, assigned_at, started_at, completed_at, cancelled_at, cancelled_by)
                VALUES (?, ?, ?, ?, 'BLR', 'MINI', ?, ?, ?, 12.9, 77.6, '8861892585fffff', 'INR', 10500, ?, repeat('a', 64), ?, ?, ?, ?, ?)""",
                id, time, rider, driver, status, Road.PICKUP.lat(), Road.PICKUP.lng(), completed ? 10_500 : 0, time, completed ? time : null,
                completed ? time : null, completed ? null : time, completed ? null : "RIDER");
        return id;
    }
}
