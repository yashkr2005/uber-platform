package com.uber.safety;

import com.uber.common.background.Leases;
import com.uber.common.id.UuidV7;
import com.uber.grpc.dispatch.v1.PushTripEventRequest;
import com.uber.grpc.dispatch.v1.RideCheckReason;
import com.uber.pricing.VehicleTier;
import com.uber.routing.GeoPoint;
import com.uber.safety.SafetyCases.Ride;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Mailpit;
import com.uber.support.Road;
import com.uber.support.SmallCity;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import com.uber.trip.Trips;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static com.uber.support.Road.await;
import static com.uber.support.Road.is;
import static com.uber.support.Road.pause;
import static org.assertj.core.api.Assertions.assertThat;

/** From a position in Kafka to the question on the phone, and to the person who looks. */
@ExtendWith(OutputCaptureExtension.class)
class SafetyIT extends IntegrationTest {

    private static final String OPS = "it-safety@uber-platform.test";
    private static final GeoPoint MIDWAY = new GeoPoint(12.9550, 77.6100);

    @Autowired
    Road road;
    @Autowired
    Trips trips;
    @Autowired
    SafetyCases cases;
    @Autowired
    SafetyProperties properties;
    @Autowired
    RideWatch watch;
    @Autowired
    Leases leases;
    @Autowired
    @AsAdmin
    JdbcTemplate jdbc;
    @Autowired
    JdbcClient client;
    @Autowired
    JsonMapper json;
    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    /** Only the gateway may write positions; the app itself is refused. */
    static KafkaProducer<String, String> positions;
    @Autowired
    KafkaListenerEndpointRegistry listeners;
    @Autowired
    MeterRegistry meters;
    @Value("${local.server.port}")
    int port;

    TestApi api;
    Account rider;
    Account driver;
    UUID trip;
    long start;

    @BeforeAll
    static void actAsTheGateway() {
        positions = new KafkaProducer<>(kafkaAs("location-gateway"), new StringSerializer(), new StringSerializer());
    }

    @AfterAll
    static void close() {
        positions.close();
    }

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        api = new TestApi(port, redis);
        rider = road.login(road.rider());
        driver = road.login(road.driver(VehicleTier.MINI, Road.PICKUP));
        road.connect(rider.id());
        trip = road.started(rider.id(), driver.id());
        redis.delete(redis.keys("driver:loc:*"));   // what TripSignals finds in finished trips is not looked at here
        watch.look();
        start = System.currentTimeMillis();
    }

    // --- Positions ------------------------------------------------------------------------------

    /** The way location-gateway writes it (api/testdata/driver-location.json). */
    private String position(long atMs, GeoPoint at, double speed, Double impact) {
        return String.format(Locale.ROOT, "{\"driver_id\":\"%s\",\"city_id\":\"BLR\",\"h3\":\"8860145b49fffff\",\"lat\":%.6f,\"lng\":%.6f,\"seen_ms\":%d,"
                + "\"heading\":90,\"speed_mps\":%.1f,\"accuracy_m\":5%s}", driver.id(), at.lat(), at.lng(), atMs, speed,
                impact == null ? "" : ",\"impact_g\":" + impact);
    }

    /** The clock of the phone runs ahead of ours here: what counts is the time in the positions, and nobody waits for five minutes. */
    private void stands(int fromSecond, int toSecond) {
        for (int second = fromSecond; second <= toSecond; second += 10) {
            positions.send(new ProducerRecord<>("driver.location", driver.id().toString(), position(start + second * 1000L, MIDWAY, 0, null)));
        }
        positions.flush();
    }

    private double used() {
        return meters.get("safety.positions").tag("result", "used").counter().count();
    }

    private String status(CaseKind kind) {
        List<String> found = jdbc.queryForList("SELECT status || coalesce(' ' || outcome, '') FROM safety_cases WHERE trip_id = ? AND kind = ?",
                String.class, trip, kind.name());
        assertThat(found).as("one case, not several").hasSizeLessThan(2);
        return found.isEmpty() ? "" : found.getFirst();
    }

    private List<PushTripEventRequest> questions() {
        return GATEWAY.events.stream().filter(PushTripEventRequest::hasRideCheckAlert).toList();
    }

    private Answer say(Account who, Object... answer) {
        return api.post("/api/v1/trips/" + trip + "/ride-check", who.token(),
                answer.length == 1 ? Map.of("answer", answer[0]) : Map.of("answer", answer[0], "lat", answer[1], "lng", answer[2]));
    }

    private String shown(Account who) {
        return api.get("/api/v1/me/trip", who.token()).body().path("trip").path("rideCheck").asString("");
    }

    @Test
    void aLongStopIsOneQuestionToTheRider(CapturedOutput log) {
        positions.send(new ProducerRecord<>("driver.location", driver.id().toString(), "{\"lat\":"));   // does not hold up the ones behind it
        stands(0, 310);
        await("a case", () -> status(CaseKind.LONG_STOP).equals("ASKED"));
        await("the question", () -> !questions().isEmpty());
        assertThat(questions()).singleElement().satisfies(q -> {
            assertThat(q.getTargetUserId()).as("only the rider: it may be the driver who is the danger").isEqualTo(rider.id().toString());
            assertThat(q.getRideCheckAlert().getReason()).isEqualTo(RideCheckReason.RIDE_CHECK_REASON_LONG_STOP);
        });
        assertThat(shown(rider)).as("also for an app that was gone").isEqualTo("LONG_STOP");
        assertThat(shown(driver)).isEmpty();
        stands(320, 640);
        pause(300);
        assertThat(questions()).hasSize(1);
        assertThat(status(CaseKind.LONG_STOP)).isEqualTo("ASKED");

        Account stranger = road.login(road.rider());
        is(say(stranger, "OK"), 404, "TRIP_NOT_FOUND");
        is(say(stranger, "HELP"), 404, "TRIP_NOT_FOUND");
        is(say(driver, "OK"), 403, "ONLY_THE_RIDER");
        assertThat(api.post("/api/v1/trips/" + trip + "/ride-check", null, Map.of("answer", "OK")).status()).isEqualTo(401);
        assertThat(api.post("/api/v1/trips/" + trip + "/ride-check", road.login(road.admin()).token(), Map.of("answer", "OK")).status()).isEqualTo(403);
        assertThat(status(CaseKind.LONG_STOP)).isEqualTo("ASKED");
        assertThat(say(rider, "OK").status()).isEqualTo(204);
        assertThat(status(CaseKind.LONG_STOP)).isEqualTo("CLOSED RIDER_OK");
        assertThat(shown(rider)).isEmpty();
        assertThat(say(rider, "OK").status()).as("a second tap").isEqualTo(204);

        assertThat(cases.open(CaseKind.LONG_STOP, new Ride(trip, rider.id(), driver.id()), MIDWAY, Map.of())).as("not asked again a moment later").isFalse();
        jdbc.update("UPDATE safety_cases SET closed_at = now() - interval '16 minutes' WHERE trip_id = ?", trip);
        assertThat(cases.open(CaseKind.LONG_STOP, new Ride(trip, rider.id(), driver.id()), MIDWAY, Map.of())).isTrue();

        UUID caseId = jdbc.queryForObject("SELECT case_id FROM safety_cases WHERE trip_id = ? AND status = 'CLOSED'", UUID.class, trip);
        assertThat(road.events(caseId)).containsExactly("RiderAsked", "CaseClosed");
        String event = jdbc.queryForObject("SELECT payload::text FROM outbox_events WHERE aggregate_id = ? ORDER BY seq LIMIT 1", String.class, caseId);
        assertThat(event).as("no place and no person in Kafka").contains("LONG_STOP").doesNotContain("12.9", "77.6", rider.id().toString(), driver.id().toString());
        assertThat(withoutTimes(log.getAll())).doesNotContain("12.955", "77.61", "Asha", "Ravi");
    }

    /** What a monitor remembers is lost with its pod. The next one reads the last minutes again. */
    @Test
    void anotherPodGoesOnWhereThisOneDied() {
        double before = used();
        stands(0, 200);
        await("21 positions", () -> used() - before >= 21);
        MessageListenerContainer listener = listeners.getListenerContainer("safety");
        listener.stop();
        try {
            assertThat(status(CaseKind.LONG_STOP)).isEmpty();
            stands(210, 310);
        } finally {
            listener.start();
        }
        await("found with what was before", () -> status(CaseKind.LONG_STOP).equals("ASKED"));
        listener.stop();
        double read = used();
        listener.start();
        await("all of it once more", () -> used() - read >= 32);
        pause(300);
        assertThat(status(CaseKind.LONG_STOP)).as("the same case").isEqualTo("ASKED");
        assertThat(questions()).hasSize(1);
    }

    @Test
    void aCrashThatEndsWithSilenceIsUrgent() {
        double before = used();
        for (int i = 0; i < 5; i++) {
            positions.send(new ProducerRecord<>("driver.location", driver.id().toString(), position(start + i * 4000L, Road.north(MIDWAY, i * 50), 12, i == 4 ? 9.5 : null)));
        }
        positions.flush();
        await("five positions", () -> used() - before >= 5);
        watch.look(start + 16_000 + 59_000);
        pause(200);
        assertThat(status(CaseKind.POSSIBLE_CRASH)).isEmpty();

        String last = "driver:last:{BLR}:" + driver.id();
        String silent = redis.opsForValue().get(last);
        redis.opsForValue().set(last, "12.955 77.61 8860145b49fffff 0 " + (start + 20_000));
        watch.look(start + 16_000 + 90_000);
        pause(200);
        assertThat(status(CaseKind.POSSIBLE_CRASH)).as("the phone is not silent, only Kafka or this pod is behind").isEmpty();
        redis.opsForValue().set(last, silent);
        watch.look(start + 16_000 + 60_000);
        await("a case", () -> status(CaseKind.POSSIBLE_CRASH).equals("ASKED"));
        assertThat(road.count("SELECT count(*) FROM safety_cases WHERE trip_id = ? AND answer_by < now() + interval '31 seconds'", trip))
                .as("30 seconds to answer, not two minutes").isEqualTo(1);
    }

    /** With the real map service: the driver goes north, the destination is in the south. */
    @Test
    void theWrongWayIsNoticed() {
        GeoPoint south = SmallCity.crossing(0, 5);
        jdbc.update("UPDATE trips SET drop_lat = ?, drop_lng = ? WHERE trip_id = ?", south.lat(), south.lng(), trip);
        RideWatch withMap = new RideWatch(client, redis, json, SmallCity.routes(Duration.ofSeconds(3)), cases, properties, new SimpleMeterRegistry());
        withMap.look();
        GeoPoint at = SmallCity.crossing(4, 5);
        for (int i = 0; i < 90; i++) {
            if (at.lat() < SmallCity.crossing(SmallCity.SIZE - 1, 5).lat() - 0.0006) {
                at = Road.north(at, 60);
            }
            withMap.read(List.of(new ConsumerRecord<>("driver.location", 0, i, driver.id().toString(), position(start + i * 6000L, at, 10, null))));
            pause(15);   // the map answers in the meantime
        }
        await("a case", () -> status(CaseKind.ROUTE_LEFT).equals("ASKED"));
        withMap.stop();
        assertThat(jdbc.queryForObject("SELECT (details->>'longer_by_meters')::int FROM safety_cases WHERE trip_id = ? AND kind = 'ROUTE_LEFT'", Integer.class, trip))
                .isGreaterThan(1_500);
    }

    /** Only a ride with a passenger is followed: where a driver goes alone is nobody's business. */
    @Test
    void nobodyIsFollowedWithoutAPassenger() {
        trips.complete(trip, driver.id());
        watch.look();
        double before = used();
        stands(0, 310);
        positions.send(new ProducerRecord<>("driver.location", UUID.randomUUID().toString(), position(start, MIDWAY, 0, null)));
        pause(700);
        assertThat(used()).isEqualTo(before);
        assertThat(status(CaseKind.LONG_STOP)).isEmpty();
    }

    /** Whoever takes over reads the last ten minutes again. In those the driver may have waited for the passenger. */
    @Test
    void waitingForThePassengerIsNoLongStop() {
        jdbc.update("UPDATE trips SET started_at = to_timestamp(?) WHERE trip_id = ?", start / 1000.0 + 299, trip);
        watch.look();
        double before = used();
        stands(0, 590);
        await("30 positions", () -> used() - before >= 30);
        pause(300);
        assertThat(used() - before).as("only those with the passenger in the car").isEqualTo(30);
        assertThat(status(CaseKind.LONG_STOP)).isEmpty();
        stands(600, 610);
        await("but five minutes with a passenger", () -> status(CaseKind.LONG_STOP).equals("ASKED"));
    }

    @Test
    void aSilentPhoneIsNoticedAndAnOutageIsNot() {
        SafetyProperties p = properties;
        SilentRides silent = new SilentRides(client, redis, leases, cases,
                new SafetyProperties(p.checks(), p.answerWithin(), p.answerWithinCrash(), p.pause(), Duration.ofSeconds(1), p.opsMail(), p.signals()));
        pause(1_100);
        road.at(driver.id(), MIDWAY);
        assertThat(silent.look()).isZero();
        pause(1_100);
        assertThat(silent.look()).isEqualTo(1);
        assertThat(silent.look()).as("once").isZero();
        assertThat(status(CaseKind.NO_SIGNAL)).isEqualTo("ASKED");
        await("the question", () -> !questions().isEmpty());
        assertThat(questions().getFirst().getRideCheckAlert().getReason()).isEqualTo(RideCheckReason.RIDE_CHECK_REASON_DRIVER_SILENT);
        redis.opsForValue().set("driver:last:{BLR}:" + driver.id(), "x");
        assertThat(silent.look()).as("a value that nobody can read is no reason to fall over").isZero();

        // Now everybody is silent: that is our fault, and hundreds of riders are not asked whether they are in danger.
        jdbc.update("DELETE FROM safety_cases");
        for (int i = 0; i < 12; i++) {
            UUID d = road.driver(VehicleTier.MINI, Road.PICKUP);
            road.started(road.rider(), d);
        }
        pause(1_100);
        assertThat(silent.look()).isZero();
        assertThat(road.count("SELECT count(*) FROM safety_cases")).isZero();
    }

    // --- Cases ---------------------------------------------------------------------------------------

    @Test
    void twentyPodsAtTheSameMomentOpenOneCase() {
        List<Future<Boolean>> pods;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            pods = IntStream.range(0, 20)
                    .mapToObj(i -> pool.submit(() -> cases.open(CaseKind.LONG_STOP, new Ride(trip, rider.id(), driver.id()), MIDWAY, Map.of()))).toList();
        }
        assertThat(pods).as("being second is no error").allMatch(pod -> pod.state() == Future.State.SUCCESS);
        assertThat(pods).filteredOn(Future::resultNow).hasSize(1);
        assertThat(status(CaseKind.LONG_STOP)).isEqualTo("ASKED");
        await("the question", () -> !questions().isEmpty());
        pause(200);
        assertThat(questions()).hasSize(1);
    }

    /** Real accounts here, because somebody has to call them. */
    @Test
    void whoDoesNotAnswerGetsAPersonWhoCanCall(CapturedOutput log) {
        trips.complete(trip, driver.id());
        jdbc.update("UPDATE drivers SET current_status = 'OFFLINE' WHERE driver_id = ?", driver.id());
        road.clear(GATEWAY);
        pause(200);   // mails that are still on their way
        cases.mailedAt.set(0);
        int mails = MAILPIT.mailsTo(OPS);
        rider = api.rider();
        driver = api.driver();
        road.ready(driver.id(), Road.PICKUP);
        road.connect(rider.id());
        trip = road.started(rider.id(), driver.id());
        cases.open(CaseKind.LONG_STOP, new Ride(trip, rider.id(), driver.id()), MIDWAY, Map.of("since_ms", start));
        jdbc.update("UPDATE safety_cases SET answer_by = now() WHERE trip_id = ?", trip);
        await("nobody has answered", () -> status(CaseKind.LONG_STOP).equals("WAITING"));
        await("a mail", () -> MAILPIT.mailsTo(OPS) == mails + 1);
        Mailpit.Mail mail = MAILPIT.mailTo(OPS);
        assertThat(mail.subject()).isEqualTo("A ride needs somebody to look at it");
        assertThat(mail.text()).as("mail is no safe place").doesNotContain(trip.toString(), "12.9", "Ravi", rider.phone());
        assertThat(shown(rider)).as("no longer a question").isEmpty();

        Account admin = road.login(road.admin());
        cases.open(CaseKind.SAME_PAIR, new Ride(trip, rider.id(), driver.id()), null, Map.of("trips_in_24_h", 5));
        assertThat(say(driver, "HELP", 12.95, 77.61).status()).isEqualTo(204);
        Answer list = api.get("/api/v1/admin/safety/cases", admin.token());
        assertThat(list.body().path("cases").valueStream().map(c -> c.path("kind").asString())).as("urgent first, then the oldest")
                .containsExactly("LONG_STOP", "HELP", "SAME_PAIR");
        assertThat(list.body().path("next").isNull()).isTrue();
        assertThat(list.text()).as("no names and no numbers in a list").doesNotContain("Ravi", rider.phone(), driver.phone());
        Answer page = api.get("/api/v1/admin/safety/cases?limit=2", admin.token());
        Answer rest = api.get("/api/v1/admin/safety/cases?limit=2&after=" + page.body().path("next").asString(), admin.token());
        assertThat(rest.body().path("cases").valueStream().map(c -> c.path("kind").asString())).containsExactly("SAME_PAIR");

        String one = "/api/v1/admin/safety/cases/" + list.body().path("cases").get(0).path("caseId").asString();
        Answer contacts = api.post(one + "/contacts", admin.token(), Map.of());
        assertThat(contacts.body().path("rider").path("phone").asString()).isEqualTo(rider.phone());
        assertThat(contacts.body().path("driver").path("phone").asString()).isEqualTo(driver.phone());
        assertThat(contacts.body().path("driver").path("name").asString()).isEqualTo("Ravi Kumar");

        for (Account no : new Account[]{rider, driver}) {
            assertThat(api.get("/api/v1/admin/safety/cases", no.token()).status()).isEqualTo(403);
            assertThat(api.post(one + "/contacts", no.token(), Map.of()).status()).isEqualTo(403);
            assertThat(api.post(one + "/close", no.token(), Map.of("outcome", "HELPED", "note", "x")).status()).isEqualTo(403);
        }
        is(api.post(one + "/close", admin.token(), Map.of("outcome", "RIDER_OK", "note", "x")), 400, "INVALID_OUTCOME");
        is(api.post(one + "/close", admin.token(), Map.of("outcome", "HELPED", "note", " ")), 400, "VALIDATION_FAILED");
        Answer closed = api.post(one + "/close", admin.token(), Map.of("outcome", "HELPED", "note", " called, flat tyre ", "closedBy", rider.id()));
        assertThat(closed.status()).as(closed.text()).isEqualTo(200);
        assertThat(closed.body().path("closedBy").asString()).isEqualTo(admin.id().toString());
        is(api.post(one + "/close", admin.token(), Map.of("outcome", "CONFIRMED", "note", "x")), 409, "CASE_CLOSED");
        is(api.post("/api/v1/admin/safety/cases/" + UuidV7.next() + "/close", admin.token(), Map.of("outcome", "HELPED", "note", "x")), 404, "CASE_NOT_FOUND");
        is(api.post("/api/v1/admin/safety/cases/" + UuidV7.next() + "/contacts", admin.token(), Map.of()), 404, "CASE_NOT_FOUND");
        assertThat(jdbc.queryForList("SELECT action || coalesce(' ' || (details->>'outcome') || ': ' || (details->>'note'), '') FROM admin_audit_log WHERE admin_id = ? ORDER BY audit_id",
                String.class, admin.id())).containsExactly("SAFETY_CONTACTS_SEEN", "SAFETY_CASE_CLOSED HELPED: called, flat tyre");
        assertThat(withoutTimes(log.getAll())).doesNotContain(rider.phone(), driver.phone(), "12.955", "flat tyre");
    }

    /** No trace, no change. */
    @Test
    void withoutTheAuditEntryNothingIsShownAndNothingIsClosed() {
        cases.open(CaseKind.HELP, new Ride(trip, rider.id(), driver.id()), null, Map.of());
        String one = "/api/v1/admin/safety/cases/" + jdbc.queryForObject("SELECT case_id FROM safety_cases WHERE trip_id = ?", UUID.class, trip);
        Account admin = road.login(road.admin());
        jdbc.execute("ALTER TABLE admin_audit_log ADD CONSTRAINT it_broken CHECK (action NOT LIKE 'SAFETY%') NOT VALID");
        try {
            assertThat(api.post(one + "/contacts", admin.token(), Map.of()).status()).isEqualTo(500);
            assertThat(api.post(one + "/close", admin.token(), Map.of("outcome", "HELPED", "note", "x")).status()).isEqualTo(500);
        } finally {
            jdbc.execute("ALTER TABLE admin_audit_log DROP CONSTRAINT it_broken");
        }
        assertThat(status(CaseKind.HELP)).isEqualTo("WAITING");
    }

    @Test
    void helpFromEitherSideDuringTheRideAndAnHourAfterIt() {
        is(say(driver, "HELP", 91, 77), 400, "VALIDATION_FAILED");
        is(api.post("/api/v1/trips/" + trip + "/ride-check", driver.token(), Map.of("answer", "HELP", "lat", 12.9)), 400, "INVALID_PLACE");
        assertThat(api.post("/api/v1/trips/" + trip + "/ride-check", driver.token(), Map.of("answer", "PERHAPS")).status()).isEqualTo(400);
        assertThat(status(CaseKind.HELP)).isEmpty();
        assertThat(say(driver, "HELP").status()).isEqualTo(204);
        assertThat(say(rider, "HELP", 12.95, 77.61).status()).as("the second call for the same ride").isEqualTo(204);
        assertThat(status(CaseKind.HELP)).as("at once, nobody is asked first").isEqualTo("WAITING");
        assertThat(jdbc.queryForObject("SELECT details->>'by' || ' ' || (details->'calls'->'RIDER'->>'lat') || ' ' || lat FROM safety_cases WHERE trip_id = ?",
                String.class, trip)).as("both have called, and the place is the first that anybody has told").isEqualTo("DRIVER 12.95 12.95");
        assertThat(say(rider, "OK").status()).isEqualTo(204);
        assertThat(status(CaseKind.HELP)).as("whoever holds the phone now may not be the one who has called").isEqualTo("WAITING");
        assertThat(questions()).isEmpty();

        trips.complete(trip, driver.id());
        jdbc.update("DELETE FROM safety_cases");
        assertThat(say(rider, "HELP").status()).isEqualTo(204);
        jdbc.update("DELETE FROM safety_cases");
        trip = road.ended(rider.id(), driver.id(), Instant.now().minus(Duration.ofMinutes(61)), "COMPLETED");
        is(say(rider, "HELP"), 409, "NO_RIDE");
        assertThat(road.count("SELECT count(*) FROM safety_cases")).isZero();
    }

    /** An app that repeats itself has to wait; a person who calls again after we have looked does not. */
    @Test
    void whoCallsAgainAfterTheCaseWasClosedGetsSomebodyAgain() {
        assertThat(say(rider, "HELP").status()).isEqualTo(204);
        UUID first = jdbc.queryForObject("SELECT case_id FROM safety_cases WHERE trip_id = ?", UUID.class, trip);
        Account admin = road.login(road.admin());
        assertThat(api.post("/api/v1/admin/safety/cases/" + first + "/close", admin.token(), Map.of("outcome", "FALSE_ALARM", "note", "x")).status()).isEqualTo(200);
        cases.mailedAt.set(0);
        int mails = MAILPIT.mailsTo(OPS);
        assertThat(say(rider, "HELP", 12.95, 77.61).status()).isEqualTo(204);
        assertThat(road.count("SELECT count(*) FROM safety_cases WHERE trip_id = ? AND status = 'WAITING' AND lat = 12.95", trip)).isEqualTo(1);
        await("a mail", () -> MAILPIT.mailsTo(OPS) == mails + 1);
        cases.mailedAt.set(0);
        assertThat(say(rider, "HELP").status()).as("the same finger").isEqualTo(204);
        assertThat(say(driver, "HELP").status()).isEqualTo(204);
        await("a mail for the other side", () -> MAILPIT.mailsTo(OPS) == mails + 2);
        assertThat(road.count("SELECT count(*) FROM safety_cases WHERE trip_id = ?", trip)).isEqualTo(2);
    }

    /** With the account would go the plate that the police ask for. */
    @Test
    void nobodyDeletesTheirAccountWhileSomebodyMayBeInDanger() {
        trips.complete(trip, driver.id());
        road.clear(GATEWAY);
        rider = api.rider();
        driver = api.driver();
        road.ready(driver.id(), Road.PICKUP);
        trip = road.started(rider.id(), driver.id());
        assertThat(say(rider, "HELP").status()).isEqualTo(204);
        trips.complete(trip, driver.id());
        is(api.post("/api/v1/me/deletion", driver.token(), Map.of("password", TestApi.PASSWORD)), 409, "CASE_OPEN");
        is(api.post("/api/v1/me/deletion", rider.token(), Map.of("password", TestApi.PASSWORD)), 409, "CASE_OPEN");
        jdbc.update("UPDATE safety_cases SET status = 'CLOSED', closed_at = now(), outcome = 'FALSE_ALARM' WHERE trip_id = ?", trip);
        assertThat(api.post("/api/v1/me/deletion", driver.token(), Map.of("password", TestApi.PASSWORD)).status()).isEqualTo(204);
    }

    /** A driver who ends the trip does not end the question. */
    @Test
    void theQuestionOutlivesTheTrip() {
        cases.open(CaseKind.ROUTE_LEFT, new Ride(trip, rider.id(), driver.id()), MIDWAY, Map.of());
        trips.complete(trip, driver.id());
        assertThat(status(CaseKind.ROUTE_LEFT)).isEqualTo("ASKED");
        assertThat(api.get("/api/v1/trips/" + trip, rider.token()).body().path("rideCheck").asString()).isEqualTo("ROUTE_DEVIATION");
        assertThat(api.get("/api/v1/trips/" + trip, driver.token()).body().has("rideCheck")).isFalse();
        Answer started = api.get("/api/v1/me/trip", rider.token());   // an app that was closed has no trip any more, and still has to ask
        assertThat(started.body().path("trip").isNull()).isTrue();
        assertThat(started.body().path("rideCheck").path("tripId").asString()).isEqualTo(trip.toString());
        assertThat(started.body().path("rideCheck").path("reason").asString()).isEqualTo("ROUTE_DEVIATION");
        assertThat(api.get("/api/v1/me/trip", driver.token()).body().path("rideCheck").isNull()).as("it may be the driver who is the danger").isTrue();
        assertThat(say(rider, "OK").status()).isEqualTo(204);
    }

    @Test
    void placesAreForgottenAfterNinetyDays() {
        Ride ride = new Ride(trip, rider.id(), driver.id());
        cases.open(CaseKind.HELP, ride, MIDWAY, Map.of());
        cases.open(CaseKind.LONG_STOP, ride, MIDWAY, Map.of());
        jdbc.update("UPDATE safety_cases SET created_at = now() - interval '100 days'");
        assertThat(cases.forgetPlaces()).as("still open").isZero();
        jdbc.update("UPDATE safety_cases SET status = 'CLOSED', outcome = 'HELPED', closed_at = now() - interval '91 days' WHERE kind = 'HELP'");
        jdbc.update("UPDATE safety_cases SET status = 'CLOSED', outcome = 'RIDER_OK', closed_at = now() - interval '89 days' WHERE kind = 'LONG_STOP'");
        assertThat(cases.forgetPlaces()).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT kind FROM safety_cases WHERE lat IS NOT NULL", String.class)).containsExactly("LONG_STOP");
    }

    @Test
    void theDashboardSeesHowLongSomebodyWaits() {
        cases.open(CaseKind.HELP, new Ride(trip, rider.id(), driver.id()), null, Map.of());
        cases.open(CaseKind.SAME_PAIR, new Ride(trip, rider.id(), driver.id()), null, Map.of());
        jdbc.update("UPDATE safety_cases SET created_at = now() - interval '10 minutes'");
        cases.measure();
        assertThat(meters.get("safety.cases.waiting").tag("urgent", "yes").gauge().value()).isEqualTo(1);
        assertThat(meters.get("safety.cases.waiting").tag("urgent", "no").gauge().value()).isEqualTo(1);
        assertThat(meters.get("safety.cases.oldest.urgent").gauge().value()).isBetween(599.0, 610.0);
        assertThat(cases.mailedAt.get()).as("a call for help sends a mail at once").isGreaterThan(0);
    }
}
