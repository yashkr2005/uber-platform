package com.uber.pricing;

import com.uber.common.web.ApiException;
import com.uber.routing.GeoPoint;
import com.uber.support.IntegrationTest;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A price from the request to its use in a booking. The map service is unreachable here: every distance is an estimate. */
class QuoteApiIT extends IntegrationTest {

    private static final GeoPoint MG_ROAD = new GeoPoint(12.9716, 77.5946);
    private static final GeoPoint AIRPORT = new GeoPoint(13.1989, 77.7066);

    @Autowired
    Quotes quotes;
    @Autowired
    PricingProperties pricing;
    @Autowired
    JsonMapper json;
    @Autowired
    StringRedisTemplate redis;
    @Value("${local.server.port}")
    int port;

    TestApi api;

    @BeforeEach
    void setUp() {
        api = new TestApi(port, redis);
    }

    @Test
    void aRiderGetsThePriceOfEveryKindOfCar() {
        Account rider = api.rider();
        Answer answer = ask(rider.token(), body());
        assertThat(answer.status()).as(answer.text()).isEqualTo(200);
        JsonNode q = answer.body();
        assertThat(q.path("currency").asString()).isEqualTo("INR");
        assertThat(q.path("expiresInSeconds").asInt()).isBetween(175, 180);
        assertThat(q.path("estimated").asBoolean()).isTrue();
        assertThat(q.path("distanceMeters").asLong()).isBetween(30_000L, 45_000L);
        assertThat(answer.text()).as("the app shows it as 1.00x").contains("\"surge\":1.00");

        List<Long> amounts = new ArrayList<>();
        List<String> tiers = new ArrayList<>();
        q.path("options").forEach(o -> {
            tiers.add(o.path("vehicleTier").asString());
            amounts.add(o.path("amount").asLong());
        });
        assertThat(tiers).containsExactly("AUTO", "MINI", "SEDAN", "XL", "PREMIER");
        assertThat(amounts).isSorted().allMatch(a -> a % 100 == 0 && a > 30_000 && a < 200_000);

        Quote redeemed = quotes.redeem(q.path("quoteToken").asString(), rider.id(), VehicleTier.MINI, UUID.randomUUID());
        assertThat(redeemed.amounts()).containsEntry(VehicleTier.MINI, amounts.get(1)).hasSize(5);
        assertThat(redeemed.riderId()).isEqualTo(rider.id());
        assertThat(redeemed.pickup()).isEqualTo(MG_ROAD);
        assertThat(redeemed.cityId()).isEqualTo("BLR");
    }

    /** Whoever asks, the city and the price come from us. */
    @Test
    void extraFieldsAndHeadersChangeNothing() {
        Account rider = api.rider();
        Map<String, Object> body = body();
        body.putAll(Map.of("cityId", "DEL", "riderId", UUID.randomUUID().toString(), "surge", 0.1, "amount", 1, "currency", "IDR",
                "surgePercent", 10, "expiresAtMs", Long.MAX_VALUE));
        Quote quote = quotes.redeem(ask(rider.token(), body).body().path("quoteToken").asString(), rider.id(), VehicleTier.AUTO,
                UUID.randomUUID());
        assertThat(quote.cityId()).isEqualTo("BLR");
        assertThat(quote.currency()).isEqualTo("INR");
        assertThat(quote.surgePercent()).isEqualTo(100);
        assertThat(quote.expiresAtMs()).isLessThanOrEqualTo(System.currentTimeMillis() + 180_000);
    }

    @Test
    void onlyRidersMayAsk() {
        assertThat(ask(null, body()).status()).isEqualTo(401);
        assertThat(ask(api.driver().token(), body()).status()).isEqualTo(403);
        assertThat(api.get("/api/v1/quotes", api.rider().token()).status()).as("positions do not belong in a URL").isEqualTo(405);
    }

    @Test
    void impossibleTripsGetAClearAnswer() {
        String token = api.rider().token();
        Map<String, Object> delhi = body();
        delhi.putAll(Map.of("pickupLat", 28.6139, "pickupLng", 77.2090));
        assertThat(ask(token, delhi)).satisfies(a -> {
            assertThat(a.status()).isEqualTo(422);
            assertThat(a.code()).isEqualTo("OUTSIDE_SERVICE_AREA");
        });
        for (Object bad : new Object[]{91, -91, "NaN", "Infinity", "x", List.of(), Map.of()}) {
            Map<String, Object> body = body();
            body.put("dropLat", bad);
            assertThat(ask(token, body).status()).as(String.valueOf(bad)).isEqualTo(400);
        }
        for (String field : body().keySet()) {
            Map<String, Object> body = body();
            body.remove(field);
            assertThat(ask(token, body)).as("without " + field).satisfies(a -> {
                assertThat(a.status()).isEqualTo(400);
                assertThat(a.code()).isEqualTo("VALIDATION_FAILED");
                assertThat(a.text()).as("no positions in errors").doesNotContain("77.59", "13.19");
            });
        }
    }

    /** The rider's app changes the fare in the token, or sends another rider's cheap one. */
    @Test
    void aChangedOrForeignQuoteBooksNothing() {
        UUID rider = UUID.randomUUID();
        Quotes.Signed signed = quotes.create(rider, MG_ROAD, AIRPORT);
        String[] parts = signed.token().split("\\.");
        String cheaper = new String(Base64.getUrlDecoder().decode(parts[1]))
                .replace("\"AUTO\":" + signed.quote().amounts().get(VehicleTier.AUTO), "\"AUTO\":100");
        String forged = "v1." + Base64.getUrlEncoder().withoutPadding().encodeToString(cheaper.getBytes()) + "." + parts[2];
        refused("QUOTE_INVALID", 400, forged, rider, VehicleTier.AUTO, UUID.randomUUID());
        refused("QUOTE_INVALID", 400, signed.token(), UUID.randomUUID(), VehicleTier.AUTO, UUID.randomUUID());
        refused("QUOTE_INVALID", 400, null, rider, VehicleTier.AUTO, UUID.randomUUID());
        assertThat(quotes.redeem(signed.token(), rider, VehicleTier.AUTO, UUID.randomUUID())).as("none of it used it up").isEqualTo(signed.quote());
    }

    @Test
    void anExpiredQuoteIsRefusedAndAKindOfCarItDoesNotHaveToo() {
        UUID rider = UUID.randomUUID();
        QuoteTokens ours = new QuoteTokens(pricing.quote().signingKey(), json);
        long now = System.currentTimeMillis();
        refused("QUOTE_EXPIRED", 409, ours.sign(quote(rider, now - 1)), rider, VehicleTier.MINI, UUID.randomUUID());
        String valid = ours.sign(quote(rider, now + 60_000));
        refused("TIER_NOT_OFFERED", 400, valid, rider, VehicleTier.PREMIER, UUID.randomUUID());
        assertThat(quotes.redeem(valid, rider, VehicleTier.MINI, UUID.randomUUID()).amounts()).containsEntry(VehicleTier.MINI, 10_000L);
    }

    private static Quote quote(UUID rider, long expiresAtMs) {
        return new Quote(UUID.randomUUID(), rider, "BLR", MG_ROAD, AIRPORT, "8860145b49fffff", "INR",
                new EnumMap<>(Map.of(VehicleTier.MINI, 10_000L)), 100, 1000, 100, false, expiresAtMs);
    }

    /** Fifty phones with one screenshot: one booking. That booking may ask again when its answer got lost. */
    @Test
    void aQuoteWorksForOneBooking() throws Exception {
        UUID rider = UUID.randomUUID();
        String token = quotes.create(rider, MG_ROAD, AIRPORT).token();
        List<Future<UUID>> tries = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 50; i++) {
                tries.add(pool.submit(() -> {
                    UUID booking = UUID.randomUUID();
                    try {
                        quotes.redeem(token, rider, VehicleTier.MINI, booking);
                        return booking;
                    } catch (ApiException e) {
                        assertThat(e.code()).isEqualTo("QUOTE_ALREADY_USED");
                        return null;
                    }
                }));
            }
        }
        List<UUID> booked = new ArrayList<>();
        for (Future<UUID> t : tries) {
            if (t.get() != null) {
                booked.add(t.get());
            }
        }
        assertThat(booked).hasSize(1);
        assertThat(quotes.redeem(token, rider, VehicleTier.MINI, booked.getFirst())).isNotNull();
        refused("QUOTE_ALREADY_USED", 409, token, rider, VehicleTier.MINI, UUID.randomUUID());

        String key = redis.keys("quote:used:*").stream().filter(k -> booked.getFirst().toString().equals(redis.opsForValue().get(k)))
                .findFirst().orElseThrow();
        assertThat(redis.getExpire(key)).as("remembered longer than the quote lives").isBetween(200L, 240L);
    }

    /** A price needs no Redis. Using one up does: without it nobody knows whether it was used before. */
    @Test
    void whileRedisIsFrozenPricesComeAndBookingsWait() {
        Account rider = api.rider();
        String token = quotes.create(rider.id(), MG_ROAD, AIRPORT).token();
        UUID booking = UUID.randomUUID();
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            for (int i = 0; i < 8; i++) {
                Map<String, Object> body = body();
                body.put("dropLat", 13.0 + i * 0.01);   // new trips: nothing comes from the pod's memory
                long started = System.nanoTime();
                assertThat(ask(rider.token(), body).status()).isEqualTo(200);
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));
            }
            assertThatThrownBy(() -> quotes.redeem(token, rider.id(), VehicleTier.MINI, booking))
                    .as("503, see ApiExceptionHandler").isInstanceOf(DataAccessException.class);
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        awaitRedis();
        // Redis had received the call and carried it out after waking up, so the quote may be used: by this booking.
        assertThat(quotes.redeem(token, rider.id(), VehicleTier.MINI, booking)).as("the same booking tries again").isNotNull();
        refused("QUOTE_ALREADY_USED", 409, token, rider.id(), VehicleTier.MINI, UUID.randomUUID());
    }

    private void awaitRedis() {
        for (int i = 0; i < 100; i++) {
            try {
                redis.hasKey("ready?");
                return;
            } catch (DataAccessException e) {
                sleep(100);
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void refused(String code, int status, String token, UUID rider, VehicleTier tier, UUID booking) {
        assertThatThrownBy(() -> quotes.redeem(token, rider, tier, booking)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(code);
            assertThat(e.status().value()).isEqualTo(status);
        });
    }

    private Answer ask(String token, Map<String, ?> body) {
        return api.post("/api/v1/quotes", token, body);
    }

    private static Map<String, Object> body() {
        return new HashMap<>(Map.of("pickupLat", 12.9716, "pickupLng", 77.5946, "dropLat", 13.1989, "dropLng", 77.7066));
    }
}
