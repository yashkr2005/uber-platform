package com.uber.common.tracing;

import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.PaymentSimulator.Mode;
import com.uber.support.Road;
import com.uber.support.Spans;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.uber.support.Road.await;
import static org.assertj.core.api.Assertions.assertThat;

/** The definition of done of this day: one trace shows a ride from the tap to the payment. */
class RideTraceIT extends IntegrationTest {

    @Autowired
    Road road;
    @Autowired
    Spans spans;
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
    UUID trip;
    String pin;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        PROVIDER.behave(Mode.PAYS, 20, 1);
        api = new TestApi(port, redis);
        rider = api.rider();
        driver = api.driver();
        road.ready(driver.id(), Road.PICKUP);
        road.connect(rider.id());
    }

    private Answer tap(Account who, String path, Map<String, ?> body, String traceparent) {
        Answer answer = api.post(path, who.token(), body, traceparent == null ? Map.of("Idempotency-Key", Road.key())
                : Map.of("Idempotency-Key", Road.key(), "traceparent", traceparent));
        assertThat(answer.status()).as(answer.text()).isBetween(200, 299);
        return answer;
    }

    /** From the tap to the payment. The rider's tap has one trace, each tap of the driver another. */
    private void ride(String booking, String others) {
        trip = UUID.fromString(tap(rider, "/api/v1/trips", Map.of("quoteToken", road.quote(rider.id()), "vehicleTier", "MINI"), booking)
                .body().path("tripId").asString());
        await("an offer", () -> !GATEWAY.offers.isEmpty());
        tap(driver, "/api/v1/driver/offers/" + GATEWAY.offers.getFirst().getOfferId() + "/accept", Map.of(), others);
        tap(driver, "/api/v1/trips/" + trip + "/arrive", Map.of(), others);
        pin = api.get("/api/v1/trips/" + trip, rider.token()).body().path("ridePin").asString();
        tap(driver, "/api/v1/trips/" + trip + "/start", Map.of("pin", pin), others);
        tap(driver, "/api/v1/trips/" + trip + "/complete", Map.of(), others);
        await("paid", () -> jdbc.queryForList("SELECT status FROM payments WHERE trip_id = ?", String.class, trip).contains("PAID"));
        await("the rider hears of it", () -> GATEWAY.events.stream().anyMatch(e -> e.hasPaymentUpdated()));
    }

    @Test
    void aRideIsOneTrace() {
        String trace = Spans.newTrace();
        String taps = Spans.newTrace();
        String envoy = Spans.traceparent(trace, true);
        ride(envoy, Spans.traceparent(taps, true));
        String[] expected = {"http post /api/v1/trips", "look for a driver", "dispatch.v1.LocationGatewayService/PushRideOffer",
                "trip DRIVER_ASSIGNED", "dispatch.v1.LocationGatewayService/SyncTripTracking", "trip DRIVER_ARRIVED", "trip IN_PROGRESS", "trip COMPLETED",
                "dispatch.v1.LocationGatewayService/PushTripEvent", "payment order", "payment provider submit", "payment charge succeeded"};
        await("all of its steps", () -> names(trace).containsAll(List.of(expected)));
        List<SpanData> ride = spans.of(trace);
        assertThat(names(trace)).as("everybody who reads the events").contains("trip-push reads trip.events", "payments reads trip.events", "trip-signals reads trip.events");

        Set<String> ids = ride.stream().map(SpanData::getSpanId).collect(Collectors.toCollection(HashSet::new));
        ids.add(envoy.substring(36, 52));
        assertThat(ride).as("nothing hangs in the air").allSatisfy(span -> assertThat(ids).contains(span.getParentSpanId()));
        assertThat(ride.stream().filter(span -> span.getName().startsWith("trip ")))
                .allSatisfy(span -> assertThat(span.getLinks()).as("the driver's tap").singleElement()
                        .satisfies(link -> assertThat(link.getSpanContext().getTraceId()).isEqualTo(taps)));
        assertThat(ride.stream().filter(span -> span.getName().startsWith("trip ")).map(span -> attributes(span)))
                .allSatisfy(a -> assertThat(a).contains(trip.toString()));
        assertThat(GATEWAY.traces).filteredOn(call -> call.contains(trace)).as("the gateway goes on in it")
                .anyMatch(call -> call.startsWith("PushRideOffer")).anyMatch(call -> call.startsWith("PushTripEvent"));
        assertThat(names(taps)).as("a tap of the driver has its own").contains("http post /api/v1/trips/{id}/start");

        String everything = spans.all().stream().map(RideTraceIT::attributes).collect(Collectors.joining("\n"));
        for (String secret : new String[]{rider.phone().substring(3), driver.phone().substring(3), "Ravi", "12.97", "77.59", "12.93", "77.62", rider.token(),
                driver.token(), "\"" + pin + "\"", "=" + pin, rider.id().toString(), driver.id().toString(), PAYMENT_API_KEY}) {
            assertThat(everything).doesNotContain(secret);
        }
    }

    /** Envoy has decided not to record this ride, or did not say anything: then nobody does. */
    @Test
    void aRideThatIsNotRecordedLeavesNothing() {
        String trace = Spans.newTrace();
        int before = spans.all().size();
        ride(Spans.traceparent(trace, false), null);
        assertThat(spans.all()).hasSize(before);
        assertThat(GATEWAY.traces).isEmpty();
        assertThat(jdbc.queryForList("SELECT DISTINCT headers::text FROM outbox_events WHERE aggregate_id = ?", String.class, trip)).containsExactly("{}");
        assertThat(road.count("SELECT count(*) FROM payment_orders o JOIN payments p USING (payment_id) WHERE p.trip_id = ? AND o.trace_parent IS NOT NULL", trip)).isZero();
    }

    private List<String> names(String trace) {
        return spans.of(trace).stream().map(SpanData::getName).toList();
    }

    private static String attributes(SpanData span) {
        return span.getName() + " " + span.getAttributes() + " " + span.getStatus() + " " + span.getEvents();
    }
}
