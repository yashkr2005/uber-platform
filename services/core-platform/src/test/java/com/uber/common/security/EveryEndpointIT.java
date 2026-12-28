package com.uber.common.security;

import com.nimbusds.jwt.JWTClaimsSet;
import com.uber.pricing.VehicleTier;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Answer;
import com.uber.support.TestKeys;
import com.uber.trip.Trips;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.MethodParameter;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Who may call what, for every address there is, in one table. A new endpoint that is not in
 * it fails the build, and so does a new field in a request: somebody has to decide who may
 * use it, and what happens with an ID of somebody else.
 *
 * <p>The table is not only compared with the code: every line is tried, with no token, with
 * bad ones, with each wrong role and with the trip of other people.
 */
class EveryEndpointIT extends IntegrationTest {

    /**
     * <pre>
     *   who    ANYBODY: no token. SIGNED_IN: any role, and what they see depends on who they are.
     *   whose  -        there is no ID in the path, or it is meant to be seen by everybody signed in
     *          TRIP     a trip: only its rider and its driver; for others it does not exist
     *          OFFER    an offer to one driver; for others it does not exist
     *          ANY      admins: every ID
     *   fields what the body may have. Everything else in it is ignored.
     * </pre>
     */
    private static final String TABLE = """
            GET    /.well-known/jwks.json                       ANYBODY          -
            POST   /api/v1/auth/otp/request                     ANYBODY          -      phone email
            POST   /api/v1/auth/otp/verify                      ANYBODY          -      phone email code
            POST   /api/v1/auth/register                        ANYBODY          -      phone fullName password cityId verificationToken email emailVerificationToken
            POST   /api/v1/auth/register/driver                 ANYBODY          -      phone fullName password cityId verificationToken email emailVerificationToken vehicleTier vehiclePlate vehicleModel licenseNumber
            POST   /api/v1/auth/login                           ANYBODY          -      phone password
            POST   /api/v1/auth/login/code                      ANYBODY          -      challengeToken code
            POST   /api/v1/auth/password/forgot                 ANYBODY          -      phone
            POST   /api/v1/auth/password/reset                  ANYBODY          -      phone code newPassword
            POST   /api/v1/auth/refresh                         ANYBODY          -      refreshToken
            POST   /api/v1/auth/logout                          ANYBODY          -      refreshToken
            POST   /api/v1/webhooks/payments                    ANYBODY          -
            GET    /api/v1/me                                   SIGNED_IN        -
            POST   /api/v1/me/password                          SIGNED_IN        -      currentPassword newPassword
            POST   /api/v1/me/email                             SIGNED_IN        -      password email verificationToken
            DELETE /api/v1/me/sessions                          SIGNED_IN        -
            POST   /api/v1/me/deletion                          SIGNED_IN        -      password
            GET    /api/v1/me/trip                              SIGNED_IN        -
            GET    /api/v1/me/trips                             RIDER_OR_DRIVER  -
            GET    /api/v1/users/{id}                           SIGNED_IN        -
            GET    /api/v1/routes                               SIGNED_IN        -
            POST   /api/v1/quotes                               RIDER            -      pickupLat pickupLng dropLat dropLng
            POST   /api/v1/trips                                RIDER            -      quoteToken vehicleTier
            GET    /api/v1/trips/{id}                           SIGNED_IN        TRIP
            POST   /api/v1/trips/{id}/cancel                    SIGNED_IN        TRIP   reason
            POST   /api/v1/trips/{id}/pin                       RIDER            TRIP
            POST   /api/v1/trips/{id}/pay                       RIDER            TRIP
            GET    /api/v1/trips/{id}/receipt                   RIDER_OR_DRIVER  TRIP
            POST   /api/v1/trips/{id}/rating                    RIDER_OR_DRIVER  TRIP   stars
            POST   /api/v1/trips/{id}/ride-check                RIDER_OR_DRIVER  TRIP   answer lat lng
            POST   /api/v1/trips/{id}/call                      RIDER_OR_DRIVER  TRIP
            POST   /api/v1/trips/{id}/arrive                    DRIVER           TRIP
            POST   /api/v1/trips/{id}/start                     DRIVER           TRIP   pin
            POST   /api/v1/trips/{id}/complete                  DRIVER           TRIP
            GET    /api/v1/driver                               DRIVER           -
            PUT    /api/v1/driver/application                   DRIVER           -      vehicleTier vehiclePlate vehicleModel licenseNumber
            PUT    /api/v1/driver/availability                  DRIVER           -      online
            GET    /api/v1/driver/earnings                      DRIVER           -
            POST   /api/v1/driver/offers/{id}/accept            DRIVER           OFFER
            POST   /api/v1/driver/offers/{id}/decline           DRIVER           OFFER
            GET    /api/v1/admin/drivers                        ADMIN            -
            GET    /api/v1/admin/drivers/{id}                   ADMIN            ANY
            POST   /api/v1/admin/drivers/{id}/decisions         ADMIN            ANY    action version reason licenseNumber
            POST   /api/v1/admin/users/search                   ADMIN            -      phone
            GET    /api/v1/admin/users/{id}                     ADMIN            ANY
            POST   /api/v1/admin/users/{id}/block               ADMIN            ANY    reason
            POST   /api/v1/admin/users/{id}/unblock             ADMIN            ANY    reason
            POST   /api/v1/admin/trips/{id}/end                 ADMIN            ANY    outcome note
            GET    /api/v1/admin/trips/{id}/payment             ADMIN            ANY
            POST   /api/v1/admin/trips/{id}/refund              ADMIN            ANY    amount alreadyRefunded driverPays note
            POST   /api/v1/admin/trips/{id}/refund/again        ADMIN            ANY    note
            GET    /api/v1/admin/reconciliations/{day}          ADMIN            -
            GET    /api/v1/admin/safety/cases                   ADMIN            -
            GET    /api/v1/admin/safety/cases/{id}              ADMIN            ANY
            POST   /api/v1/admin/safety/cases/{id}/contacts     ADMIN            ANY
            POST   /api/v1/admin/safety/cases/{id}/close        ADMIN            ANY    outcome note
            """;

    /** A valid body for each call that needs one: else a foreign ID would be refused for the wrong reason. */
    private static final Map<String, Map<String, ?>> VALID = Map.ofEntries(
            Map.entry("/api/v1/trips/{id}/cancel", Map.of("reason", "OTHER")),
            Map.entry("/api/v1/trips/{id}/rating", Map.of("stars", 1)),
            Map.entry("/api/v1/trips/{id}/ride-check", Map.of("answer", "HELP")),
            Map.entry("/api/v1/trips/{id}/start", Map.of("pin", "0000")),
            Map.entry("/api/v1/admin/drivers/{id}/decisions", Map.of("action", "APPROVE", "version", 0)),
            Map.entry("/api/v1/admin/users/{id}/block", Map.of("reason", "test")),
            Map.entry("/api/v1/admin/users/{id}/unblock", Map.of("reason", "test")),
            Map.entry("/api/v1/admin/trips/{id}/end", Map.of("note", "test")),
            Map.entry("/api/v1/admin/trips/{id}/refund", Map.of("amount", 100, "alreadyRefunded", 0, "driverPays", false, "note", "test")),
            Map.entry("/api/v1/admin/trips/{id}/refund/again", Map.of("note", "test")),
            Map.entry("/api/v1/admin/safety/cases/{id}/close", Map.of("outcome", "FALSE_ALARM", "note", "test")));

    private enum Who {
        ANYBODY, SIGNED_IN, RIDER, DRIVER, RIDER_OR_DRIVER, ADMIN;

        boolean lets(String role) {
            return this == ANYBODY || this == SIGNED_IN || Set.of(name().split("_OR_")).contains(role);
        }
    }

    private record Endpoint(String method, String path, Who who, String whose, List<String> fields) {
        static Endpoint parse(String line) {
            String[] word = line.strip().split("\\s+");
            return new Endpoint(word[0], word[1], Who.valueOf(word[2]), word[3], List.of(word).subList(4, word.length));
        }

        String name() {
            return method + " " + path;
        }

        /** With this ID in the place of {id}, and valid parameters. */
        String at(Object id) {
            return path.replace("{id}", id.toString()).replace("{day}", "2026-12-01") + switch (path) {
                case "/api/v1/routes" -> "?fromLat=12.97&fromLng=77.59&toLat=12.93&toLng=77.62";
                case "/api/v1/driver/earnings" -> "?from=2026-12-01&to=2026-12-02";
                case "/api/v1/admin/drivers" -> "?city=BLR";
                default -> "";
            };
        }
    }

    private static final List<Endpoint> ENDPOINTS = TABLE.lines().map(Endpoint::parse).toList();

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;
    @Autowired
    Road road;
    @Autowired
    Trips trips;
    @Autowired
    @AsAdmin
    JdbcTemplate jdbc;
    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Value("${local.server.port}")
    int port;

    TestApi api;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        api = new TestApi(port, redis);
    }

    @AfterEach
    void nobodyIsLeftOnTheRoad() {
        road.clear(GATEWAY);
    }

    private Answer call(Endpoint endpoint, Object id, String token) {
        Map<String, ?> body = VALID.getOrDefault(endpoint.path(), Map.of());
        return switch (endpoint.method()) {
            case "GET" -> api.get(endpoint.at(id), token);
            case "DELETE" -> api.delete(endpoint.at(id), token);
            case "PUT" -> api.put(endpoint.at(id), token, body);
            default -> api.post(endpoint.at(id), token, body, Map.of("Idempotency-Key", Road.key()));
        };
    }

    /** Everything our controllers answer to, with the fields they take. */
    private Map<String, String> inTheCode() {
        Map<String, String> found = new TreeMap<>();
        mappings.getHandlerMethods().forEach((mapping, method) -> {
            for (String path : mapping.getPathPatternsCondition().getPatternValues()) {
                if (method.getBeanType().getName().startsWith("com.uber.") && !path.startsWith("/__it/")) {
                    assertThat(mapping.getMethodsCondition().getMethods()).as("%s answers to one method only", path).hasSize(1);
                    found.put(mapping.getMethodsCondition().getMethods().iterator().next() + " " + path, fields(method));
                }
            }
        });
        return found;
    }

    private static String fields(HandlerMethod method) {
        for (MethodParameter parameter : method.getMethodParameters()) {
            if (parameter.hasParameterAnnotation(RequestBody.class)) {
                Class<?> type = parameter.getParameterType();
                assertThat(type.isRecord()).as("%s: a body is a record, so nothing but its fields can be set from outside", method).isTrue();
                return Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).collect(Collectors.joining(" "));
            }
        }
        return "";
    }

    @Test
    void whoeverAddsAnEndpointOrAFieldDecidesWhoMayUseIt() {
        Map<String, String> decided = ENDPOINTS.stream().collect(Collectors.toMap(Endpoint::name, e -> String.join(" ", e.fields()), (a, b) -> a, TreeMap::new));
        assertThat(inTheCode()).as("""
                The code (left) and TABLE in this class (right) differ. For a new endpoint, decide who may call it and what an \
                ID of somebody else does. For a new field, decide what it may change""").isEqualTo(decided);
        assertThat(ENDPOINTS).as("an ID in the path needs a decision").allMatch(e -> !e.path().contains("{id}") || !e.whose().equals("-") || e.path().equals("/api/v1/users/{id}"));
    }

    @Test
    void withoutAGoodTokenThereIsNothing() {
        UUID rider = road.rider();
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().subject(rider.toString()).claim("role", "ADMIN").claim("city_id", "BLR").claim("gen", 0)
                .issuer("uber-platform").audience("uber-apps").issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(600)));
        String good = road.login(rider).token();
        Map<String, String> bad = new TreeMap<>();
        bad.put("nonsense", "nonsense");
        bad.put("signed by a stranger", TestKeys.sign(KEYS.stranger(), claims.build()));
        bad.put("expired", TestKeys.sign(KEYS.signing(), new JWTClaimsSet.Builder(claims.build()).expirationTime(Date.from(Instant.now().minusSeconds(120))).build()));
        bad.put("for other apps", TestKeys.sign(KEYS.signing(), new JWTClaimsSet.Builder(claims.build()).audience("somebody-else").build()));
        bad.put("from somebody else", TestKeys.sign(KEYS.signing(), new JWTClaimsSet.Builder(claims.build()).issuer("somebody-else").build()));
        bad.put("another role put in", good.split("\\.")[0] + "." + base64(claims.build().toString()) + "." + good.split("\\.")[2]);
        bad.put("without a signature", base64("{\"alg\":\"none\"}") + "." + base64(claims.build().toString()) + ".");
        for (Endpoint endpoint : ENDPOINTS) {
            if (endpoint.who() == Who.ANYBODY) {
                continue;
            }
            Answer without = call(endpoint, UUID.randomUUID(), null);
            assertThat(without.status()).as(endpoint.name()).isEqualTo(401);
            assertThat(without.code()).isEqualTo("UNAUTHENTICATED");
            bad.forEach((why, token) -> assertThat(call(endpoint, UUID.randomUUID(), token).status()).as("%s with a token: %s", endpoint.name(), why).isEqualTo(401));
        }
        assertThat(api.get("/api/v1/me/trip", good).status()).as("the good one does work").isEqualTo(200);
    }

    private static String base64(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void theWrongRoleGetsNothing() {
        Map<String, String> tokens = Map.of("RIDER", road.login(road.rider()).token(), "DRIVER", road.login(road.driver(VehicleTier.MINI, Road.PICKUP)).token(),
                "ADMIN", road.login(road.admin()).token());
        int refused = 0;
        for (Endpoint endpoint : ENDPOINTS) {
            for (String role : tokens.keySet()) {
                if (!endpoint.who().lets(role)) {
                    Answer answer = call(endpoint, UUID.randomUUID(), tokens.get(role));
                    assertThat(answer.status()).as("%s as %s: %s", endpoint.name(), role, answer.text()).isEqualTo(403);
                    refused++;
                }
            }
        }
        assertThat(refused).as("so many wrong roles were tried").isGreaterThan(60);
    }

    /**
     * Another rider, another driver, and an admin through the door of the others, with the ID of a real trip. They
     * get, letter by letter, the answer for an ID that does not exist: it would be worth something to know that it does.
     */
    @Test
    void aTripOfOtherPeopleDoesNotExist() {
        UUID rider = road.rider();
        UUID driver = road.driver(VehicleTier.MINI, Road.PICKUP);
        UUID accepted = road.accepted(rider, driver);
        UUID ended = road.ended(rider, driver, Instant.now().minusSeconds(3_600), "COMPLETED");
        UUID riding = road.started(road.rider(), road.driver(VehicleTier.MINI, Road.PICKUP));
        Map<String, String> others = Map.of("RIDER", road.login(road.rider()).token(), "DRIVER", road.login(road.driver(VehicleTier.MINI, Road.north(Road.PICKUP, 20_000))).token(),
                "ADMIN", road.login(road.admin()).token());
        for (UUID trip : List.of(accepted, riding, ended)) {
            String before = everythingAbout(trip);
            for (Endpoint endpoint : ENDPOINTS) {
                for (String role : others.keySet()) {
                    if (endpoint.whose().equals("TRIP") && endpoint.who().lets(role)) {
                        Answer foreign = call(endpoint, trip, others.get(role));
                        Answer unknown = call(endpoint, UUID.randomUUID(), others.get(role));
                        assertThat(foreign.status()).as("%s as another %s: %s", endpoint.name(), role, foreign.text()).isEqualTo(404);
                        assertThat(withoutIds(foreign)).as("%s as another %s", endpoint.name(), role).isEqualTo(withoutIds(unknown));
                    }
                }
            }
            assertThat(everythingAbout(trip)).as("nothing has changed").isEqualTo(before);
        }
        assertThat(api.get("/api/v1/trips/" + accepted, road.login(rider).token()).status()).as("the rider does see it").isEqualTo(200);
        assertThat(api.get("/api/v1/trips/" + accepted, road.login(driver).token()).status()).as("and the driver").isEqualTo(200);
    }

    @Test
    void anOfferToAnotherDriverDoesNotExist() {
        UUID driver = road.driver(VehicleTier.MINI, Road.PICKUP);
        UUID trip = road.book(road.rider()).tripId();
        Road.await("an offer", () -> !GATEWAY.offers.isEmpty());
        UUID offer = UUID.fromString(GATEWAY.offers.getFirst().getOfferId());
        assertThat(GATEWAY.offers.getFirst().getDriverId()).isEqualTo(driver.toString());
        String thief = road.login(road.driver(VehicleTier.MINI, Road.north(Road.PICKUP, 20_000))).token();
        for (Endpoint endpoint : ENDPOINTS) {
            if (endpoint.whose().equals("OFFER")) {
                Answer foreign = call(endpoint, offer, thief);
                Answer unknown = call(endpoint, UUID.randomUUID(), thief);
                assertThat(foreign.status()).as(endpoint.name()).isEqualTo(unknown.status()).isNotEqualTo(200);
                assertThat(withoutIds(foreign)).isEqualTo(withoutIds(unknown));
            }
        }
        assertThat(trips.accept(offer, driver).driverId()).as("it is still there for the right one").isEqualTo(driver);
        assertThat(road.trip(trip)).isEqualTo("DRIVER_ASSIGNED");
    }

    /** What an admin asks for and is not there is a clean 404, never an error or an empty success. */
    @Test
    void anUnknownIdIsA404ForAdminsToo() {
        String admin = road.login(road.admin()).token();
        for (Endpoint endpoint : ENDPOINTS) {
            if (endpoint.whose().equals("ANY")) {
                Answer answer = call(endpoint, UUID.randomUUID(), admin);
                assertThat(answer.status()).as("%s: %s", endpoint.name(), answer.text()).isEqualTo(404);
            }
        }
    }

    /** IDs that are none, and other tricks with the address, never reach a query or an error with details. */
    @Test
    void oddAddressesAreRefusedCleanly() {
        String token = road.login(road.rider()).token();
        for (String odd : new String[]{"1", "null", "..%2f..%2fadmin%2fdrivers", "%27%20OR%201%3D1--", "00000000-0000-0000-0000-00000000000g", "%00", "%F0%9F%9A%97"}) {
            Answer answer = api.get("/api/v1/trips/" + odd, token);
            assertThat(answer.status()).as(odd).isIn(400, 404);
            assertThat(answer.text()).as(odd).doesNotContain("java.", "org.", "SQL", "Tomcat");
        }
        for (String path : new String[]{"/api/v1/admin/users/", "/api/v1/ADMIN/drivers?city=BLR", "/api/v1//admin/drivers?city=BLR", "/api/v1/admin;x=y/drivers?city=BLR",
                "/api/v1/me/../admin/drivers?city=BLR", "/api/v1/%61dmin/drivers?city=BLR"}) {
            assertThat(api.get(path, token).status()).as("%s as a rider", path).isIn(400, 403, 404);
        }
    }

    private static Object withoutIds(Answer answer) {
        Map<String, Object> body = JSON.convertValue(answer.body(), TreeMap.class);
        body.remove("request_id");
        body.remove("instance");
        return body;
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Every row that belongs to the trip. */
    private String everythingAbout(UUID trip) {
        Set<String> rows = new TreeSet<>();
        for (String table : new String[]{"trips", "active_trips", "trip_ratings", "payments", "safety_cases"}) {
            rows.addAll(jdbc.queryForList("SELECT ? || t::text FROM %s t WHERE trip_id = ?".formatted(table), String.class, table, trip));
        }
        rows.addAll(jdbc.queryForList("SELECT event_type FROM outbox_events WHERE aggregate_id = ?", String.class, trip));
        return String.join("\n", rows);
    }
}
