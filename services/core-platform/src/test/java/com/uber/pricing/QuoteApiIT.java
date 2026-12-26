package com.uber.pricing;

import com.uber.common.web.ApiException;
import com.uber.pricing.surge.CalmCity;
import com.uber.pricing.surge.Surge;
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
    @Autowired
    Surge surge;
    @Value("${local.server.port}")
    int port;

    TestApi api;

    @BeforeEach
    void setUp() {
        api = new TestApi(port, redis);
        CalmCity.everythingAtTheNormalPrice(redis, surge);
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

        Quote checked = quotes.check(q.path("quoteToken").asString(), rider.id(), VehicleTier.MINI);
        assertThat(checked.amounts()).containsEntry(VehicleTier.MINI, amounts.get(1)).hasSize(5);
        assertThat(checked.riderId()).isEqualTo(rider.id());
        assertThat(checked.pickup()).isEqualTo(MG_ROAD);
        assertThat(checked.cityId()).isEqualTo("BLR");
    }

    /** Whoever asks, the city and the price come from us. */
    @Test
    void extraFieldsAndHeadersChangeNothing() {
        Account rider = api.rider();
        Map<String, Object> body = body();
        body.putAll(Map.of("cityId", "DEL", "riderId", UUID.randomUUID().toString(), "surge", 0.1, "amount", 1, "currency", "IDR",
                "surgePercent", 10, "expiresAtMs", Long.MAX_VALUE));
        Quote quote = quotes.check(ask(rider.token(), body).body().path("quoteToken").asString(), rider.id(), VehicleTier.AUTO);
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
        refused("QUOTE_INVALID", 400, forged, rider, VehicleTier.AUTO);
        refused("QUOTE_INVALID", 400, signed.token(), UUID.randomUUID(), VehicleTier.AUTO);
        refused("QUOTE_INVALID", 400, null, rider, VehicleTier.AUTO);
        assertThat(quotes.check(signed.token(), rider, VehicleTier.AUTO)).as("none of it used it up").isEqualTo(signed.quote());
    }

    @Test
    void anExpiredQuoteIsRefusedAndAKindOfCarItDoesNotHaveToo() {
        UUID rider = UUID.randomUUID();
        QuoteTokens ours = new QuoteTokens(pricing.quote().signingKey(), json);
        long now = System.currentTimeMillis();
        refused("QUOTE_EXPIRED", 409, ours.sign(quote(rider, now - 1)), rider, VehicleTier.MINI);
        String valid = ours.sign(quote(rider, now + 60_000));
        refused("TIER_NOT_OFFERED", 400, valid, rider, VehicleTier.PREMIER);
        assertThat(quotes.check(valid, rider, VehicleTier.MINI).amounts()).containsEntry(VehicleTier.MINI, 10_000L);
    }

    private static Quote quote(UUID rider, long expiresAtMs) {
        return new Quote(UUID.randomUUID(), rider, "BLR", MG_ROAD, AIRPORT, "8860145b49fffff", "INR",
                new EnumMap<>(Map.of(VehicleTier.MINI, 10_000L)), 100, 1000, 100, false, expiresAtMs);
    }

    /** A price needs no Redis, and neither does the check when it comes back with a booking. */
    @Test
    void whileRedisIsFrozenPricesStillCome() {
        Account rider = api.rider();
        String token = quotes.create(rider.id(), MG_ROAD, AIRPORT).token();
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            for (int i = 0; i < 8; i++) {
                Map<String, Object> body = body();
                body.put("dropLat", 13.0 + i * 0.01);   // new trips: nothing comes from the pod's memory
                long started = System.nanoTime();
                assertThat(ask(rider.token(), body).status()).isEqualTo(200);
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));
            }
            assertThat(quotes.check(token, rider.id(), VehicleTier.MINI)).isNotNull();
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        awaitRedis();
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

    private void refused(String code, int status, String token, UUID rider, VehicleTier tier) {
        assertThatThrownBy(() -> quotes.check(token, rider, tier)).isInstanceOfSatisfying(ApiException.class, e -> {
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
