package com.uber.trip;

import com.uber.common.id.UuidV7;
import com.uber.common.web.ApiException;
import com.uber.grpc.dispatch.v1.PushRideOfferRequest;
import com.uber.grpc.dispatch.v1.PushTripEventRequest;
import com.uber.pricing.VehicleTier;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.uber.support.Road.await;
import static com.uber.support.Road.is;
import static org.assertj.core.api.Assertions.assertThat;

/** A trip from the booking to its end, over HTTP: what each side sees, and what neither of them can do. */
@ExtendWith(OutputCaptureExtension.class)
class RideIT extends IntegrationTest {

    @Autowired
    Road road;
    @Autowired
    Trips trips;
    @Autowired
    RidePins pins;
    @Autowired
    MeterRegistry meters;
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
    Account driver;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        api = new TestApi(port, redis);
        rider = road.login(road.rider());
        driver = road.login(road.driver(VehicleTier.MINI, Road.PICKUP));
        road.connect(rider.id());
    }

    @Test
    void aWholeRide(CapturedOutput log) {
        UUID trip = road.book(rider.id()).tripId();
        PushRideOfferRequest offer = offer();
        assertThat(offer.getTripId()).isEqualTo(trip.toString());
        assertThat(offer.getDriverId()).isEqualTo(driver.id().toString());
        assertThat(offer.getEstimatedFareMinorUnits()).isEqualTo(fare(trip));
        assertThat(offer.getPickupLat()).isEqualTo(Road.PICKUP.lat());
        assertThat(offer.getExpiresAt().getSeconds() * 1000).isBetween(System.currentTimeMillis() - 1000, System.currentTimeMillis() + 2000);
        Answer waiting = api.get("/api/v1/me/trip", driver.token());
        assertThat(waiting.body().path("offer").path("offerId").asString()).as("an app that restarts finds the offer").isEqualTo(offer.getOfferId());
        assertThat(waiting.body().path("offer").path("expiresInMs").asInt()).as("without the hidden half second at the end").isBetween(1, 2000);

        // accepted
        Answer accepted = api.post("/api/v1/driver/offers/" + offer.getOfferId() + "/accept", driver.token(), Map.of());
        assertThat(accepted.status()).as(accepted.text()).isEqualTo(200);
        assertThat(accepted.body().path("status").asString()).isEqualTo("DRIVER_ASSIGNED");
        assertThat(accepted.body().path("riderName").asString()).as("the first name only").isEqualTo("Asha");
        assertThat(accepted.body().has("ridePin")).as("never for the driver").isFalse();
        assertThat(road.status(driver.id())).isEqualTo("ON_TRIP");
        assertThat(redis.opsForValue().get("driver:online:{BLR}:" + driver.id())).as("skipped by the search").isEqualTo("BUSY");
        assertThat(redis.hasKey("driver:lock:{BLR}:" + driver.id())).isFalse();
        PushTripEventRequest assigned = event(PushTripEventRequest.EventCase.DRIVER_ASSIGNED);
        assertThat(assigned.getTargetUserId()).isEqualTo(rider.id().toString());
        assertThat(assigned.getDriverAssigned().getDriverName()).isEqualTo("Ravi");
        String pin = assigned.getDriverAssigned().getRidePin();
        assertThat(pin).matches("[0-9]{4}");
        await("live position on", () -> GATEWAY.tracking.stream().anyMatch(t -> t.getActive() && t.getTripId().equals(trip.toString())
                && t.getRiderId().equals(rider.id().toString()) && t.getDriverId().equals(driver.id().toString())));
        Answer seen = api.get("/api/v1/trips/" + trip, rider.token());
        assertThat(seen.body().path("ridePin").asString()).as("the same PIN after a restart of the app").isEqualTo(pin);
        assertThat(seen.body().path("driver").path("name").asString()).isEqualTo("Ravi");
        assertThat(seen.body().path("driver").path("vehiclePlate").asString()).isNotBlank();

        // the ride
        assertThat(step(trip, "arrive", Map.of()).body().path("status").asString()).isEqualTo("DRIVER_ARRIVED");
        assertThat(event(PushTripEventRequest.EventCase.DRIVER_ARRIVED).getTargetUserId()).isEqualTo(rider.id().toString());
        assertThat(step(trip, "start", Map.of("pin", pin)).body().path("status").asString()).isEqualTo("IN_PROGRESS");
        event(PushTripEventRequest.EventCase.TRIP_STARTED);
        assertThat(api.get("/api/v1/trips/" + trip, rider.token()).body().has("ridePin")).as("no longer needed").isFalse();
        Answer completed = step(trip, "complete", Map.of());
        assertThat(completed.body().path("status").asString()).isEqualTo("COMPLETED");
        assertThat(completed.body().path("fare").asLong()).as("the price agreed at the booking").isEqualTo(fare(trip));
        assertThat(event(PushTripEventRequest.EventCase.TRIP_COMPLETED).getTripCompleted().getFinalFareMinorUnits()).isEqualTo(fare(trip));
        await("live position off", () -> GATEWAY.tracking.stream().anyMatch(t -> !t.getActive() && t.getTripId().equals(trip.toString())));
        await("noted as confirmed", () -> road.count("SELECT count(*) FROM tracking_stops") == 0);

        // both are free again
        assertThat(road.status(driver.id())).isEqualTo("AVAILABLE");
        assertThat(redis.opsForValue().get("driver:online:{BLR}:" + driver.id())).isEqualTo("MINI");
        assertThat(jdbc.queryForObject("SELECT total_trips FROM drivers WHERE driver_id = ?", Integer.class, driver.id())).isEqualTo(1);
        assertThat(api.get("/api/v1/me/trip", rider.token()).body().path("trip").isNull()).isTrue();
        assertThat(road.book(rider.id())).isNotNull();

        assertThat(road.events(trip)).containsExactly("TripRequested", "DriverAssigned", "DriverArrived", "TripStarted", "TripCompleted");
        String payloads = String.join("\n", jdbc.queryForList("SELECT payload::text FROM outbox_events WHERE aggregate_id = ?", String.class, trip));
        String withoutTimes = log.getAll().replaceAll("\"@timestamp\":\"[^\"]*\"", "");
        for (String secret : new String[]{"Asha", "Ravi", "12.97", "77.59", "ride_pin", "\"" + pin + "\""}) {
            assertThat(payloads).as("Kafka keeps events for a week").doesNotContain(secret);
            assertThat(withoutTimes).as("log").doesNotContain(secret);
        }
    }

    /** Every state and every request: what is not allowed answers 409 and changes nothing. */
    @Test
    void everyIllegalStepIsRefused() {
        record Case(String action, Account who, Map<String, String> body, Set<TripStatus> allowed, TripStatus result) {
        }
        Map<String, String> none = Map.of();
        for (TripStatus state : TripStatus.values()) {
            for (String action : List.of("arrive", "start", "complete", "cancel by rider", "cancel by driver", "pin")) {
                road.clear(GATEWAY);
                jdbc.update("UPDATE drivers SET current_status = 'AVAILABLE', version = version + 1 WHERE driver_id = ?", driver.id());
                UUID trip = tripIn(state);
                boolean hasDriver = trips.find(trip).orElseThrow().driverId() != null;
                Case c = switch (action) {
                    case "arrive" -> new Case(action, driver, none, Set.of(TripStatus.DRIVER_ASSIGNED, TripStatus.DRIVER_ARRIVED), TripStatus.DRIVER_ARRIVED);
                    case "start" -> new Case(action, driver, Map.of("pin", pins.pin(trip, 1)), Set.of(TripStatus.DRIVER_ARRIVED, TripStatus.IN_PROGRESS), TripStatus.IN_PROGRESS);
                    case "complete" -> new Case(action, driver, none, Set.of(TripStatus.IN_PROGRESS, TripStatus.COMPLETED), TripStatus.COMPLETED);
                    case "cancel by rider" -> new Case("cancel", rider, Map.of("reason", "OTHER"),
                            Set.of(TripStatus.REQUESTED, TripStatus.DRIVER_ASSIGNED, TripStatus.DRIVER_ARRIVED, TripStatus.CANCELLED), TripStatus.CANCELLED);
                    case "cancel by driver" -> new Case("cancel", driver, Map.of("reason", "OTHER"),
                            Set.of(TripStatus.DRIVER_ASSIGNED, TripStatus.DRIVER_ARRIVED, TripStatus.CANCELLED), TripStatus.CANCELLED);
                    default -> new Case(action, rider, none, Set.of(TripStatus.REQUESTED, TripStatus.DRIVER_ASSIGNED, TripStatus.DRIVER_ARRIVED), state);
                };
                String what = action + " while " + state;
                long version = version(trip);
                Answer answer = api.post("/api/v1/trips/" + trip + "/" + c.action(), c.who().token(), c.body());
                if (c.who() == driver && !hasDriver) {
                    assertThat(answer.status()).as(what + ": not the driver's trip").isEqualTo(404);
                    assertThat(road.trip(trip)).as(what).isEqualTo(state.name());
                } else if (c.allowed().contains(state)) {
                    assertThat(answer.status()).as(what + answer.text()).isEqualTo(200);
                    assertThat(road.trip(trip)).as(what).isEqualTo(c.result().name());
                    assertThat(version(trip) - version).as(what + ": a repeated tap changes nothing").isEqualTo(state == c.result() ? 0 : 1);
                } else {
                    assertThat(answer.status()).as(what + answer.text()).isEqualTo(409);
                    assertThat(answer.code()).as(what).isIn("INVALID_TRANSITION", "PIN_NOT_NEEDED");
                    assertThat(road.trip(trip)).as(what).isEqualTo(state.name());
                    assertThat(version(trip)).as(what).isEqualTo(version);
                }
            }
        }
    }

    /** Whoever tries out IDs learns nothing, not even which trips exist. */
    @Test
    void otherPeoplesTripsDoNotExist() {
        UUID trip = tripIn(TripStatus.DRIVER_ARRIVED);
        Account stranger = road.login(road.rider());
        Account otherDriver = road.login(road.driver(VehicleTier.MINI, Road.PICKUP));
        String nobodys = api.get("/api/v1/trips/" + UuidV7.next(), stranger.token()).body().path("detail").asString();
        for (Account who : List.of(stranger, otherDriver)) {
            Answer read = api.get("/api/v1/trips/" + trip, who.token());
            is(read, 404, "TRIP_NOT_FOUND");
            assertThat(read.body().path("detail").asString()).isEqualTo(nobodys);
            is(api.post("/api/v1/trips/" + trip + "/cancel", who.token(), Map.of("reason", "OTHER")), 404, "TRIP_NOT_FOUND");
        }
        for (String action : List.of("arrive", "start", "complete")) {
            is(api.post("/api/v1/trips/" + trip + "/" + action, otherDriver.token(), Map.of("pin", "0000")), 404, "TRIP_NOT_FOUND");
            assertThat(api.post("/api/v1/trips/" + trip + "/" + action, rider.token(), Map.of("pin", "0000")).status()).as("a rider cannot drive").isEqualTo(403);
        }
        is(api.post("/api/v1/trips/" + trip + "/pin", stranger.token(), Map.of()), 404, "TRIP_NOT_FOUND");
        assertThat(api.post("/api/v1/trips/" + trip + "/pin", driver.token(), Map.of()).status()).as("the driver never gets the PIN").isEqualTo(403);
        is(api.get("/api/v1/trips/" + UUID.randomUUID(), rider.token()), 404, "TRIP_NOT_FOUND");   // not version 7
        assertThat(api.get("/api/v1/trips/" + trip, null).status()).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT pin_attempts FROM active_trips WHERE trip_id = ?", Integer.class, trip)).isZero();
        assertThat(road.trip(trip)).isEqualTo("DRIVER_ARRIVED");
    }

    /** Thirty guesses at once must not count as five. */
    @Test
    void fiveWrongPinsLockTheRide() throws Exception {
        UUID trip = tripIn(TripStatus.DRIVER_ARRIVED);
        String right = pins.pin(trip, 1);
        for (String bad : new String[]{"", "12", "12345", "abcd", "١٢٣٤"}) {
            is(step(trip, "start", Map.of("pin", bad)), 400, "VALIDATION_FAILED");
        }
        String wrong = right.equals("0000") ? "0001" : "0000";
        double[] before = {entries("ok"), entries("wrong"), entries("locked")};
        is(step(trip, "start", Map.of("pin", wrong)), 409, "WRONG_PIN");
        List<Callable<Answer>> guesses = new ArrayList<>();
        for (int i = 0; i < 15; i++) {   // fewer than the pool has connections, so that none waits for one
            guesses.add(() -> step(trip, "start", Map.of("pin", wrong)));
        }
        List<Answer> answers = atOnce(guesses);
        assertThat(answers.stream().filter(a -> a.code().equals("WRONG_PIN"))).as("tries 2, 3 and 4").hasSize(3);
        assertThat(answers.stream().filter(a -> a.code().equals("PIN_LOCKED"))).hasSize(12);
        is(step(trip, "start", Map.of("pin", right)), 409, "PIN_LOCKED");   // even the right one

        String renewed = api.post("/api/v1/trips/" + trip + "/pin", rider.token(), Map.of()).body().path("ridePin").asString();
        assertThat(renewed).isEqualTo(pins.pin(trip, 2));
        if (!renewed.equals(right)) {
            is(step(trip, "start", Map.of("pin", right)), 409, "WRONG_PIN");   // the old one is dead
        }
        assertThat(step(trip, "start", Map.of("pin", renewed)).status()).isEqualTo(200);
        assertThat(step(trip, "start", Map.of("pin", renewed)).status()).as("tapped twice, counted once").isEqualTo(200);
        assertThat(entries("ok") - before[0]).isEqualTo(1);
        assertThat(entries("wrong") - before[1]).isEqualTo(renewed.equals(right) ? 4 : 5);
        assertThat(entries("locked") - before[2]).isEqualTo(13);
    }

    /** "The rider cancels" and "the driver accepts" in the same millisecond, fifty times: one of them wins, and everything fits together. */
    @Test
    void cancellingAndAcceptingAtTheSameMoment() throws Exception {
        int cancelledFirst = 0;
        for (int i = 0; i < 50; i++) {
            UUID who = road.rider();
            UUID trip = road.book(who).tripId();
            UUID offer = openOffer(trip);
            List<Object> results = atOnce(List.of(
                    () -> attempt(() -> trips.cancel(trip, who, CancelReason.CHANGED_MIND)),
                    () -> attempt(() -> trips.accept(offer, driver.id()))));
            Trip after = trips.find(trip).orElseThrow();
            assertThat(after.status()).isEqualTo(TripStatus.CANCELLED);   // also after the accept: the rider may still cancel then
            if (results.get(1) instanceof String refused) {
                cancelledFirst++;
                assertThat(refused).isEqualTo("OFFER_GONE");
                assertThat(after.driverId()).isNull();
                assertThat(road.events(trip)).containsExactly("TripRequested", "TripCancelled");
            } else {
                assertThat(after.driverId()).isEqualTo(driver.id());
                assertThat(road.events(trip)).containsExactly("TripRequested", "DriverAssigned", "TripCancelled");
            }
            assertThat(road.status(driver.id())).as("free for the next one").isEqualTo("AVAILABLE");
            assertThat(road.count("SELECT count(*) FROM active_trips")).isZero();
        }
        assertThat(cancelledFirst).as("both orders were tried").isBetween(1, 49);
    }

    /** A phone without an answer taps again. */
    @Test
    void theSecondTapOnAcceptGetsTheTrip() throws Exception {
        UUID trip = road.book(rider.id()).tripId();
        String offer = offer().getOfferId();
        List<Callable<Answer>> taps = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            taps.add(() -> api.post("/api/v1/driver/offers/" + offer + "/accept", driver.token(), Map.of()));
        }
        assertThat(atOnce(taps)).allMatch(a -> a.status() == 200 && a.body().path("tripId").asString().equals(trip.toString()));
        assertThat(road.events(trip)).containsExactly("TripRequested", "DriverAssigned");
        Account other = road.login(road.driver(VehicleTier.MINI, Road.PICKUP));
        is(api.post("/api/v1/driver/offers/" + offer + "/accept", other.token(), Map.of()), 409, "OFFER_GONE");
        is(api.post("/api/v1/driver/offers/" + UUID.randomUUID() + "/accept", driver.token(), Map.of()), 409, "OFFER_GONE");
        assertThat(api.post("/api/v1/driver/offers/" + offer + "/accept", rider.token(), Map.of()).status()).isEqualTo(403);
        is(api.put("/api/v1/driver/availability", driver.token(), Map.of("online", false)), 409, "DRIVER_ON_TRIP");
    }

    @Test
    void whoCancelsSaysWhyAndTheOtherSideHearsIt() {
        UUID trip = tripIn(TripStatus.DRIVER_ASSIGNED);
        for (String reason : new String[]{"NO_DRIVER_FOUND", "ENDED_BY_SUPPORT", "RIDER_NOT_THERE"}) {
            is(api.post("/api/v1/trips/" + trip + "/cancel", rider.token(), Map.of("reason", reason)), 400, "REASON_NOT_ALLOWED");
        }
        assertThat(api.post("/api/v1/trips/" + trip + "/cancel", rider.token(), Map.of("reason", "call me: +919876543210")).status()).isEqualTo(400);
        assertThat(api.post("/api/v1/trips/" + trip + "/cancel", rider.token(), Map.of()).status()).isEqualTo(400);
        GATEWAY.events.clear();

        assertThat(api.post("/api/v1/trips/" + trip + "/cancel", driver.token(), Map.of("reason", "VEHICLE_PROBLEM")).status()).isEqualTo(200);
        PushTripEventRequest told = event(PushTripEventRequest.EventCase.TRIP_CANCELLED);
        assertThat(told.getTargetUserId()).isEqualTo(rider.id().toString());
        assertThat(told.getTripCancelled().getReason()).isEqualTo("VEHICLE_PROBLEM");
        assertThat(told.getTripCancelled().getCancelledBy().name()).isEqualTo("CANCELLED_BY_DRIVER");
        assertThat(api.get("/api/v1/trips/" + trip, rider.token()).body().path("cancellationReason").asString()).isEqualTo("VEHICLE_PROBLEM");
        assertThat(jdbc.queryForObject("SELECT total_trips FROM drivers WHERE driver_id = ?", Integer.class, driver.id())).as("not a trip done").isZero();
        assertThat(GATEWAY.events).as("the driver knows").noneMatch(e -> e.getTargetUserId().equals(driver.id().toString()));
    }

    // --- helpers -----------------------------------------------------------------------

    private UUID tripIn(TripStatus state) {
        UUID trip = road.book(rider.id()).tripId();
        if (state == TripStatus.REQUESTED) {
            // A driver would be found while the test looks at something else.
            jdbc.update("UPDATE active_trips SET next_step_at = now() + interval '1 hour', offer_driver_id = NULL, offer_expires_at = NULL");
            return trip;
        }
        if (state == TripStatus.CANCELLED) {
            trips.cancel(trip, rider.id(), CancelReason.OTHER);
            return trip;
        }
        trips.accept(openOffer(trip), driver.id());
        if (state != TripStatus.DRIVER_ASSIGNED) {
            trips.arrive(trip, driver.id());
        }
        if (state == TripStatus.IN_PROGRESS || state == TripStatus.COMPLETED) {
            trips.start(trip, driver.id(), pins.pin(trip, 1));
        }
        if (state == TripStatus.COMPLETED) {
            trips.complete(trip, driver.id());
        }
        assertThat(road.trip(trip)).isEqualTo(state.name());
        return trip;
    }

    /** An offer to our driver, without waiting for the dispatcher. */
    private UUID openOffer(UUID trip) {
        UUID offer = UUID.randomUUID();
        int[] made = {0};
        await("an offer of our own", () -> {
            jdbc.update("UPDATE active_trips SET next_step_at = now() + interval '1 hour' WHERE trip_id = ?", trip);
            made[0] = jdbc.update("""
                    UPDATE active_trips SET offer_id = ?, offer_driver_id = ?, offer_expires_at = now() + interval '1 hour', pickup_eta_seconds = 60
                    WHERE trip_id = ?""", offer, driver.id(), trip);
            return made[0] == 1;
        });
        return offer;
    }

    private PushRideOfferRequest offer() {
        await("an offer", () -> !GATEWAY.offers.isEmpty());
        return GATEWAY.offers.getFirst();
    }

    private PushTripEventRequest event(PushTripEventRequest.EventCase type) {
        await(type.name(), () -> GATEWAY.events.stream().anyMatch(e -> e.getEventCase() == type));
        return GATEWAY.events.stream().filter(e -> e.getEventCase() == type).findFirst().orElseThrow();
    }

    private double entries(String result) {
        return meters.get("trips.pin.entries").tag("result", result).counter().count();
    }

    private Answer step(UUID trip, String action, Map<String, String> body) {
        return api.post("/api/v1/trips/" + trip + "/" + action, driver.token(), body);
    }

    private long fare(UUID trip) {
        return jdbc.queryForObject("SELECT estimated_fare FROM trips WHERE trip_id = ?", Long.class, trip);
    }

    private long version(UUID trip) {
        return jdbc.queryForObject("SELECT version FROM trips WHERE trip_id = ?", Long.class, trip);
    }

    /** @return the trip, or the code of the refusal */
    private static Object attempt(Callable<Trip> work) throws Exception {
        try {
            return work.call();
        } catch (ApiException e) {
            return e.code();
        }
    }

    private static <T> List<T> atOnce(List<Callable<T>> work) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<Future<T>> running = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Callable<T> w : work) {
                running.add(pool.submit(() -> {
                    go.await();
                    return w.call();
                }));
            }
            go.countDown();
        }
        List<T> results = new ArrayList<>();
        for (Future<T> f : running) {
            results.add(f.get());
        }
        return results;
    }
}
