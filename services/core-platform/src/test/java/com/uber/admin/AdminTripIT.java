package com.uber.admin;

import com.uber.common.id.UuidV7;
import com.uber.pricing.VehicleTier;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import com.uber.trip.Trips;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.uber.support.Road.await;
import static com.uber.support.Road.is;
import static org.assertj.core.api.Assertions.assertThat;

/** Support ends a trip that is stuck, and it is written down who did it and why. */
class AdminTripIT extends IntegrationTest {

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
    Account admin;
    UUID rider;
    UUID driver;
    UUID trip;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        api = new TestApi(port, redis);
        admin = road.login(road.admin());
        rider = road.rider();
        driver = road.driver(VehicleTier.MINI, Road.PICKUP);
        road.connect(rider);
        trip = road.book(rider).tripId();
        await("an offer", () -> !GATEWAY.offers.isEmpty());
        trips.accept(UUID.fromString(GATEWAY.offers.getFirst().getOfferId()), driver);
        trips.arrive(trip, driver);
    }

    private Answer end(String token, UUID id, String note) {
        return api.post("/api/v1/admin/trips/" + id + "/end", token, Map.of("note", note));
    }

    private List<Map<String, Object>> audit() {
        return jdbc.queryForList("SELECT admin_id, details->>'note' AS note, details->>'from' AS was FROM admin_audit_log WHERE action = 'TRIP_ENDED' AND target_id = ?", trip);
    }

    @Test
    void aTripThatIsStuckIsEnded() {
        Answer ended = end(admin.token(), trip, "  the driver's phone is broken ");
        assertThat(ended.status()).as(ended.text()).isEqualTo(200);
        assertThat(ended.body().path("status").asString()).isEqualTo("CANCELLED");
        assertThat(ended.body().path("cancellationReason").asString()).isEqualTo("ENDED_BY_SUPPORT");
        assertThat(ended.body().properties()).as("no places, people or prices").hasSize(4);
        assertThat(audit()).containsExactly(Map.of("admin_id", admin.id(), "note", "the driver's phone is broken", "was", "DRIVER_ARRIVED"));
        assertThat(road.status(driver)).isEqualTo("AVAILABLE");
        await("both are told", () -> GATEWAY.events.stream().filter(e -> e.hasTripCancelled()).map(e -> e.getTargetUserId()).toList()
                .containsAll(List.of(rider.toString(), driver.toString())));
        assertThat(road.book(rider)).as("can book again").isNotNull();

        assertThat(end(admin.token(), trip, "again").status()).isEqualTo(200);
        assertThat(audit()).as("nothing happened, so nothing is written down").hasSize(1);
    }

    /** The rider has arrived, and the phone that has to say so is broken. The driver has earned it all the same. */
    @Test
    void aRideThatWasDrivenCanBeCompleted() {
        Map<String, Object> done = Map.of("note", "phone broke at the airport", "outcome", "COMPLETED");
        String path = "/api/v1/admin/trips/" + trip + "/end";
        is(api.post(path, admin.token(), done), 409, "INVALID_TRANSITION");   // nobody has got in yet
        trips.start(trip, driver, api.get("/api/v1/trips/" + trip, road.login(rider).token()).body().path("ridePin").asString());
        Answer ended = api.post(path, admin.token(), done);
        assertThat(ended.body().path("status").asString()).as(ended.text()).isEqualTo("COMPLETED");
        assertThat(ended.body().path("cancelledBy").isNull()).isTrue();
        assertThat(audit()).containsExactly(Map.of("admin_id", admin.id(), "note", "phone broke at the airport", "was", "IN_PROGRESS"));
        assertThat(road.status(driver)).isEqualTo("AVAILABLE");
        await("it is paid", () -> road.count("SELECT count(*) FROM payments p JOIN trips t USING (trip_id) WHERE trip_id = ? AND p.amount = t.estimated_fare", trip) == 1);
        assertThat(end(admin.token(), trip, "and now for free").body().path("status").asString()).as("an ended trip stays as it is").isEqualTo("COMPLETED");
        assertThat(api.post(path, admin.token(), Map.of("note", "x", "outcome", "FREE")).status()).isEqualTo(400);
    }

    @Test
    void onlyForAdminsAndOnlyWithAReason() {
        assertThat(end(road.login(rider).token(), trip, "x").status()).isEqualTo(403);
        assertThat(end(road.login(driver).token(), trip, "x").status()).isEqualTo(403);
        assertThat(end(null, trip, "x").status()).isEqualTo(401);
        for (String bad : new String[]{"", "   ", "x".repeat(501), "a\nforged line"}) {
            is(end(admin.token(), trip, bad), 400, "VALIDATION_FAILED");
        }
        is(end(admin.token(), UuidV7.next(), "x"), 404, "TRIP_NOT_FOUND");
        assertThat(road.trip(trip)).isEqualTo("DRIVER_ARRIVED");
        assertThat(audit()).isEmpty();
    }

    /** No trip ends without a trace. */
    @Test
    void withoutTheAuditEntryNothingHappens() {
        jdbc.execute("ALTER TABLE admin_audit_log ADD CONSTRAINT it_broken CHECK (action <> 'TRIP_ENDED') NOT VALID");
        try {
            assertThat(end(admin.token(), trip, "x").status()).isEqualTo(500);
        } finally {
            jdbc.execute("ALTER TABLE admin_audit_log DROP CONSTRAINT it_broken");
        }
        assertThat(road.trip(trip)).isEqualTo("DRIVER_ARRIVED");
        assertThat(road.status(driver)).isEqualTo("ON_TRIP");
    }
}
