package com.uber.payment;

import com.uber.common.id.UuidV7;
import com.uber.common.web.ApiException;
import com.uber.grpc.dispatch.v1.PushTripEventRequest;
import com.uber.pricing.VehicleTier;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.PaymentSimulator;
import com.uber.support.PaymentSimulator.Mode;
import com.uber.support.PaymentSimulator.Order;
import com.uber.support.Road;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import com.uber.trip.CancelReason;
import com.uber.trip.Trip;
import com.uber.trip.Trips;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.uber.support.Road.await;
import static com.uber.support.Road.is;
import static org.assertj.core.api.Assertions.assertThat;

/** From the end of a trip to the last entry in the books, with a payment provider that behaves in every bad way. */
@ExtendWith(OutputCaptureExtension.class)
class PaymentsIT extends IntegrationTest {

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
    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    MeterRegistry meters;
    @Value("${local.server.port}")
    int port;

    TestApi api;
    Account rider;
    Account driver;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        PROVIDER.behave(Mode.PAYS, 20, 1);
        api = new TestApi(port, redis);
        rider = road.login(road.rider());
        driver = road.login(road.driver(VehicleTier.MINI, Road.PICKUP));
        road.connect(rider.id());
    }

    @AfterEach
    void theProviderIsWellAgain() {
        PROVIDER.behave(Mode.PAYS, 20, 1);
    }

    // --- One trip, one charge -----------------------------------------------------------------------

    /** The definition of done of this day: everything three times and in every order, and one charge comes out. */
    @Test
    void everythingThreeTimesAndOutOfOrderIsOneCharge(CapturedOutput log) throws Exception {
        PROVIDER.behave(Mode.PAYS, 20, 3);
        double accepted = meters.get("payments.webhooks").tag("result", "accepted").counter().count();
        long decided = meters.get("payments.decision").timer().count();
        long saved = road.count("SELECT count(*) FROM payment_webhooks");
        UUID trip = ride();
        List<String> events = jdbc.queryForList("SELECT payload::text FROM outbox_events WHERE aggregate_id = ? ORDER BY seq", String.class, trip);
        List<String> mixed = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            mixed.addAll(events);
        }
        Collections.shuffle(mixed);
        for (String event : mixed) {
            kafka.send(Trips.TOPIC, trip.toString(), event).get();
        }
        awaitStatus(trip, "PAID");
        Order order = orderOf(trip);
        List<String> messages = new ArrayList<>();
        for (String[] state : new String[][]{{"processing", null}, {"succeeded", null}, {"failed", "insufficient_funds"}}) {
            String body = PaymentSimulator.event("evt_it_" + UUID.randomUUID().toString().substring(0, 8), order.with(state[0], state[1]));
            messages.addAll(List.of(body, body, body));
        }
        Collections.shuffle(messages);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            messages.forEach(body -> pool.execute(() -> assertThat(PROVIDER.send(body, PROVIDER.signature(body, now()))).isEqualTo(200)));
        }
        Road.pause(500);

        assertThat(status(trip)).as("'failed' after 'paid' changes nothing").isEqualTo("PAID");
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_id = ?::uuid", String.class, order.id())).as("nor for the order").isEqualTo("SUCCEEDED");
        assertThat(road.count("SELECT count(*) FROM payments WHERE trip_id = ?", trip)).isEqualTo(1);
        assertThat(road.count("SELECT count(*) FROM payment_orders o JOIN payments p USING (payment_id) WHERE p.trip_id = ?", trip)).isEqualTo(1);
        assertThat(PROVIDER.orders().stream().filter(o -> o.id().equals(order.id())).count()).isEqualTo(1);
        assertThat(road.count("SELECT count(*) FROM payment_webhooks WHERE order_id = ?::uuid", order.id())).as("four events, however often they came").isEqualTo(4);
        assertThat(meters.get("payments.webhooks").tag("result", "accepted").counter().count() - accepted).as("the copies are not counted")
                .isEqualTo(road.count("SELECT count(*) FROM payment_webhooks") - saved);
        assertThat(meters.get("payments.decision").timer().count() - decided).as("decided once, so counted once for the service goal").isEqualTo(1);
        long fare = fare(trip);
        Split split = Split.of(fare, 5, 20);
        assertThat(books(trip)).containsExactlyInAnyOrder(
                "TRIP_CHARGE RIDER DEBIT " + fare, "TRIP_CHARGE DRIVER CREDIT " + split.driverShare(),
                "TRIP_CHARGE PLATFORM_REVENUE CREDIT " + split.platformFee(), "TRIP_CHARGE TAX_PAYABLE CREDIT " + split.tax(),
                "PAYMENT_RECEIVED PAYMENT_GATEWAY_CLEARING DEBIT " + fare, "PAYMENT_RECEIVED RIDER CREDIT " + fare);
        everythingAddsUpToZero();
        for (String secret : new String[]{"Asha", "Ravi", PAYMENT_API_KEY, PAYMENT_WEBHOOK_SECRET}) {
            assertThat(log.getAll()).as("log").doesNotContain(secret);
        }
    }

    @Test
    void twentyListenersAtTheSameMomentOpenOnePayment(@Autowired Payments payments) {
        UUID trip = UuidV7.next();
        AtomicInteger opened = new AtomicInteger();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 20; i++) {
                pool.execute(() -> {
                    if (payments.open(trip, Payment.Kind.FARE, rider.id(), driver.id(), 24_500, "INR")) {
                        opened.incrementAndGet();
                    }
                });
            }
        }
        assertThat(opened).hasValue(1);
        assertThat(road.count("SELECT count(*) FROM ledger_transactions WHERE trip_id = ? AND transaction_type = 'TRIP_CHARGE'", trip)).isEqualTo(1);
        awaitStatus(trip, "PAID");
    }

    /** Twenty messages at the same moment, each with an ID of its own: one of them books the money, and none fails. */
    @Test
    void theSameNewsTwentyTimesAtTheSameMoment() {
        PROVIDER.behave(Mode.SILENT, 60_000, 1);
        UUID trip = ride();
        await("the provider has the order", () -> orderOf(trip) != null);
        Order paid = orderOf(trip).with("succeeded", null);
        List<Integer> statuses = Collections.synchronizedList(new ArrayList<>());
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 20; i++) {
                pool.execute(() -> {
                    String body = PaymentSimulator.event("evt_" + UUID.randomUUID().toString().replace("-", ""), paid);
                    statuses.add(PROVIDER.send(body, PROVIDER.signature(body, now())));
                });
            }
        }
        assertThat(statuses).hasSize(20).containsOnly(200);
        assertThat(books(trip).stream().filter(entry -> entry.startsWith("PAYMENT_RECEIVED")).count()).as("two entries, once").isEqualTo(2);
        everythingAddsUpToZero();
    }

    // --- The provider behaves badly -------------------------------------------------------------------

    /** Nobody knows whether the money moved. Asking again with a new ID would charge twice. */
    @Test
    void noAnswerIsAskedAgainWithTheSameId() {
        PROVIDER.behave(Mode.LOSES_ANSWER, 4_000, 1);   // after the second try
        long started = System.currentTimeMillis();
        UUID trip = ride();
        awaitStatus(trip, "PAID");
        assertThat(jdbc.queryForObject("SELECT max(tries) FROM payment_orders o JOIN payments p USING (payment_id) WHERE p.trip_id = ?", Integer.class, trip))
                .as("the first call got no answer").isGreaterThan(1);
        long fare = fare(trip);
        assertThat(PROVIDER.orders().stream().filter(o -> o.amount() == fare && o.createdMs() >= started).map(Order::id).toList())
                .as("the provider has it once, under whatever ID").containsExactly(orderOf(trip).id());
        assertThat(road.count("SELECT count(*) FROM payment_orders o JOIN payments p USING (payment_id) WHERE p.trip_id = ?", trip)).isEqualTo(1);
        everythingAddsUpToZero();
    }

    @Test
    void withoutAWebhookWeAsk() {
        PROVIDER.behave(Mode.SILENT, 20, 1);
        UUID trip = ride();
        awaitStatus(trip, "PAID");
        assertThat(road.count("SELECT count(*) FROM payment_webhooks WHERE order_id = ?::uuid", orderOf(trip).id())).isZero();
        everythingAddsUpToZero();
    }

    /** The provider is down: rides still end, drivers are free, and it is paid later. */
    @Test
    void whileTheProviderIsDownRidesGoOn() {
        PROVIDER.behave(Mode.BROKEN, 20, 1);
        UUID trip = ride();
        awaitStatus(trip, "PENDING");
        await("a try", () -> road.count("SELECT count(*) FROM payment_orders o JOIN payments p USING (payment_id) WHERE p.trip_id = ? AND tries > 0", trip) == 1);
        assertThat(road.status(driver.id())).isEqualTo("AVAILABLE");
        assertThat(api.get("/api/v1/trips/" + trip + "/receipt", rider.token()).body().path("status").asString()).isEqualTo("PENDING");
        assertThat(road.book(rider.id())).as("not the rider's fault").isNotNull();
        jdbc.update("UPDATE payment_orders SET created_at = created_at - interval '10 minutes' WHERE status = 'OPEN'");
        double before = meters.get("payments.decision").timer().totalTime(TimeUnit.MINUTES);
        PROVIDER.behave(Mode.PAYS, 20, 1);
        awaitStatus(trip, "PAID");
        await("the wait is measured from the order on", () -> meters.get("payments.decision").timer().totalTime(TimeUnit.MINUTES) - before >= 10);
    }

    /** So many failures that we stop asking. Then the provider is back, and every payment has to go on by itself. */
    @Test
    void afterALongOutageEveryPaymentGoesOn(@Autowired Payments payments) {
        PROVIDER.behave(Mode.BROKEN, 20, 1);
        List<UUID> all = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            UUID trip = UuidV7.next();
            payments.open(trip, Payment.Kind.FARE, rider.id(), driver.id(), 10_000 + i, "INR");
            all.add(trip);
        }
        await("we have stopped asking", () -> meters.get("payment.provider.circuit.state").gauge().value() == 1);
        PROVIDER.behave(Mode.PAYS, 20, 1);
        await("all are paid", () -> all.stream().allMatch(trip -> status(trip).equals("PAID")));
        assertThat(meters.get("payment.provider.circuit.state").gauge().value()).isZero();
        everythingAddsUpToZero();
    }

    @Test
    void anotherAmountThanAskedForChangesNothing() {
        double before = answers("mismatch");
        PROVIDER.behave(Mode.WRONG_AMOUNT, 20, 1);
        UUID trip = ride();
        await("the mistake is seen", () -> answers("mismatch") > before);
        assertThat(status(trip)).isEqualTo("PENDING");
        assertThat(books(trip)).as("nothing received").noneMatch(entry -> entry.startsWith("PAYMENT_RECEIVED"));
        everythingAddsUpToZero();
    }

    @Test
    void aDeclinedPaymentIsPaidBeforeTheNextTrip() {
        PROVIDER.behave(Mode.DECLINES, 20, 1);
        UUID trip = ride();
        awaitStatus(trip, "FAILED");
        await("the rider hears it", () -> GATEWAY.events.stream().anyMatch(e -> e.hasPaymentUpdated() && !e.getPaymentUpdated().getPaid()
                && e.getTripId().equals(trip.toString()) && e.getTargetUserId().equals(rider.id().toString())
                && e.getPaymentUpdated().getAmountMinorUnits() == fare(trip)));
        Answer receipt = api.get("/api/v1/trips/" + trip + "/receipt", rider.token());
        assertThat(receipt.body().path("status").asString()).isEqualTo("FAILED");
        assertThat(receipt.body().path("failure").asString()).isEqualTo("insufficient_funds");
        Map<String, Object> booking = Map.of("quoteToken", road.quote(rider.id()), "vehicleTier", "MINI");
        Answer refused = api.post("/api/v1/trips", rider.token(), booking, Map.of("Idempotency-Key", Road.key()));
        is(refused, 402, "PAYMENT_DUE");
        assertThat(refused.text()).contains("/api/v1/trips/" + trip + "/pay");
        assertThat(books(trip)).as("the driver has earned it anyway").anyMatch(entry -> entry.startsWith("TRIP_CHARGE DRIVER CREDIT"));

        PROVIDER.behave(Mode.PAYS, 300, 1);
        for (int tap = 0; tap < 3; tap++) {
            assertThat(api.post("/api/v1/trips/" + trip + "/pay", rider.token(), Map.of()).status()).isEqualTo(202);
        }
        awaitStatus(trip, "PAID");
        assertThat(road.count("SELECT count(*) FROM payment_orders o JOIN payments p USING (payment_id) WHERE p.trip_id = ?", trip)).as("one more, not three").isEqualTo(2);
        assertThat(api.post("/api/v1/trips", rider.token(), booking, Map.of("Idempotency-Key", Road.key())).status()).as("the same price is still good").isEqualTo(201);
        everythingAddsUpToZero();
    }

    /** "Declined", so the rider pays again, and then the first one went through after all. */
    @Test
    void moneyThatCameTwiceGoesBack() {
        PROVIDER.behave(Mode.DECLINES, 20, 1);
        UUID trip = ride();
        awaitStatus(trip, "FAILED");
        Order first = orderOf(trip);
        PROVIDER.behave(Mode.PAYS, 20, 1);
        api.post("/api/v1/trips/" + trip + "/pay", rider.token(), Map.of());
        awaitStatus(trip, "PAID");
        webhook(first.with("succeeded", null));
        await("the second one is given back", () -> road.count("""
                SELECT count(*) FROM payment_orders o JOIN payments p USING (payment_id)
                WHERE p.trip_id = ? AND o.kind = 'RETURN' AND o.status = 'SUCCEEDED' AND o.charge_id = ?::uuid""", trip, first.id()) == 1);
        assertThat(account(trip, "RIDER")).as("paid once in the end").isZero();
        assertThat(account(trip, "PAYMENT_GATEWAY_CLEARING")).isEqualTo(fare(trip));
        everythingAddsUpToZero();
    }

    @Test
    void theProviderMayChangeItsMind() {
        PROVIDER.behave(Mode.CHANGES_ITS_MIND, 20, 1);
        UUID trip = ride();
        awaitStatus(trip, "FAILED");
        awaitStatus(trip, "PAID");
        assertThat(account(trip, "RIDER")).isZero();
        everythingAddsUpToZero();
    }

    // --- Webhooks -----------------------------------------------------------------------------------------

    @Test
    void onlyTheProviderCanSayThatSomethingIsPaid() {
        PROVIDER.behave(Mode.SILENT, 600_000, 1);   // so that nothing happens by itself
        UUID trip = ride();
        await("the provider knows it", () -> orderOf(trip) != null);
        String body = PaymentSimulator.event("evt_forged", orderOf(trip).with("succeeded", null));
        String good = PROVIDER.signature(body, now());
        assertThat(PROVIDER.send(body, null)).isEqualTo(401);
        assertThat(PROVIDER.send(body, "t=" + now() + ",v1=" + "0".repeat(64))).isEqualTo(401);
        assertThat(PROVIDER.send(body.replace("succeeded", "succeeded "), good)).as("one byte more").isEqualTo(401);
        assertThat(PROVIDER.send(body, PROVIDER.signature(body, now() - 360))).as("recorded six minutes ago").isEqualTo(401);
        assertThat(PROVIDER.send(body, PROVIDER.signature(body, now() + 360))).as("signed for later").isEqualTo(401);
        String huge = "{\"id\":\"" + "x".repeat(20_000) + "\"}";
        assertThat(PROVIDER.send(huge, PROVIDER.signature(huge, now()))).isEqualTo(401);
        for (String strange : new String[]{"{}", "[]", "null", "not json", "{\"id\":\"evt_1\",\"type\":\"charge.succeeded\"}",
                body.replace("\"succeeded\"", "\"perhaps\""), body.replace("evt_forged", "'; DROP TABLE payments; --")}) {
            assertThat(PROVIDER.send(strange, PROVIDER.signature(strange, now()))).as(strange).isEqualTo(400);
        }
        assertThat(status(trip)).isEqualTo("PENDING");
        assertThat(PROVIDER.send(body, good)).isEqualTo(200);
        assertThat(status(trip)).isEqualTo("PAID");
        String unknown = PaymentSimulator.event("evt_unknown", new Order(UUID.randomUUID().toString(), "charge", null, 100, "INR", "x", now() * 1000, "succeeded", null));
        assertThat(PROVIDER.send(unknown, PROVIDER.signature(unknown, now()))).as("not ours; repeating it would not help").isEqualTo(200);
    }

    // --- Refunds ---------------------------------------------------------------------------------------------

    @Test
    void supportGivesMoneyBackOnce() {
        UUID trip = ride();
        awaitStatus(trip, "PAID");
        Account admin = road.login(road.admin());
        long fare = fare(trip);
        String path = "/api/v1/admin/trips/" + trip + "/refund";
        is(api.post(path, rider.token(), refund(null, 0, false)), 403, "FORBIDDEN");
        is(api.post(path, admin.token(), refund(fare + 1, 0, false)), 400, "REFUND_TOO_HIGH");
        assertThat(api.post(path, admin.token(), refund(-5L, 0, false)).status()).isEqualTo(400);
        assertThat(api.post(path, admin.token(), Map.of("alreadyRefunded", 0)).status()).as("without a reason").isEqualTo(400);

        // two admins, one complaint
        List<Answer> answers = Collections.synchronizedList(new ArrayList<>());
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 8; i++) {
                pool.execute(() -> answers.add(api.post(path, admin.token(), refund(1_001L, 0, false))));
            }
        }
        assertThat(answers).filteredOn(a -> a.status() == 200).hasSize(1);
        assertThat(answers).filteredOn(a -> a.code().equals("ALREADY_REFUNDED")).hasSize(7);
        assertThat(account(trip, "DRIVER")).as("we pay for our mistakes").isEqualTo(-Split.of(fare, 5, 20).driverShare());

        // the rest, and it was the driver's fault
        assertThat(api.post(path, admin.token(), refund(null, 1_001, true)).body().path("amount").asLong()).isEqualTo(fare - 1_001);
        await("both have arrived", () -> account(trip, "PAYMENT_GATEWAY_CLEARING") == 0 && account(trip, "RIDER") == 0);
        assertThat(account(trip, "TAX_PAYABLE")).as("no trip, no tax").isZero();
        assertThat(api.get("/api/v1/trips/" + trip + "/receipt", rider.token()).body().path("refunded").asLong()).isEqualTo(fare);
        is(api.post(path, admin.token(), refund(null, fare, false)), 400, "REFUND_TOO_HIGH");
        assertThat(jdbc.queryForList("SELECT details->>'note' FROM admin_audit_log WHERE target_id = ? AND action = 'PAYMENT_REFUNDED'", String.class, trip))
                .containsExactly("detour", "detour");
        everythingAddsUpToZero();
    }

    /** The bank says no to a refund. The rider still gets it. */
    @Test
    void aRefundThatFailsGoesOutAgain() {
        UUID trip = ride();
        awaitStatus(trip, "PAID");
        PROVIDER.behave(Mode.DECLINES, 20, 1);
        Account admin = road.login(road.admin());
        assertThat(api.post("/api/v1/admin/trips/" + trip + "/refund", admin.token(), refund(500L, 0, false)).status()).isEqualTo(200);
        await("it failed, and the next one waits", () -> road.count("""
                SELECT count(*) FROM payment_orders o JOIN payments p USING (payment_id)
                WHERE p.trip_id = ? AND o.kind = 'RETURN' AND o.status = 'OPEN' AND next_step_at > now() + interval '50 minutes'""", trip) == 1);
        assertThat(account(trip, "RIDER")).as("we owe it").isEqualTo(-500);
        PROVIDER.behave(Mode.PAYS, 20, 1);
        jdbc.update("UPDATE payment_orders SET next_step_at = now() WHERE status = 'OPEN' AND kind = 'RETURN'");
        await("arrived", () -> account(trip, "RIDER") == 0);
        everythingAddsUpToZero();
    }

    @Test
    void whoShouldNotPayAtAllIsLetGo() {
        PROVIDER.behave(Mode.DECLINES, 20, 1);
        UUID trip = ride();
        awaitStatus(trip, "FAILED");
        Account admin = road.login(road.admin());
        String path = "/api/v1/admin/trips/" + trip + "/refund";
        is(api.post(path, admin.token(), refund(100L, 0, false)), 409, "NOT_PAID_YET");
        assertThat(api.post(path, admin.token(), refund(null, 0, false)).body().path("waived").asBoolean()).isTrue();
        assertThat(status(trip)).isEqualTo("WAIVED");
        assertThat(account(trip, "RIDER")).isZero();
        is(api.post(path, admin.token(), refund(null, 0, false)), 409, "ALREADY_REFUNDED");
        assertThat(api.post("/api/v1/trips/" + trip + "/pay", rider.token(), Map.of()).status()).isEqualTo(202);
        assertThat(status(trip)).as("there is nothing to pay").isEqualTo("WAIVED");
        assertThat(road.book(rider.id())).isNotNull();
        everythingAddsUpToZero();
    }

    // --- Cancellation fees ---------------------------------------------------------------------------------------

    @Test
    void cancellingLateCostsTheRiderAFee() {
        UUID trip = accepted();
        Answer seen = api.get("/api/v1/trips/" + trip, rider.token());
        assertThat(seen.body().path("cancellationFee").asLong(-1)).as("free for the first minutes").isZero();
        assertThat(seen.body().path("freeCancellationUntil").asString()).isNotBlank();
        assertThat(api.get("/api/v1/trips/" + trip, driver.token()).body().has("cancellationFee")).as("not the driver's business").isFalse();
        Road.pause(2_100);   // here "the first minutes" are two seconds
        assertThat(api.get("/api/v1/trips/" + trip, rider.token()).body().path("cancellationFee").asLong()).isEqualTo(3_000);
        Answer cancelled = api.post("/api/v1/trips/" + trip + "/cancel", rider.token(), Map.of("reason", "CHANGED_MIND"));
        assertThat(cancelled.body().path("fare").asLong()).isEqualTo(3_000);
        awaitStatus(trip, "PAID");
        assertThat(api.get("/api/v1/trips/" + trip + "/receipt", rider.token()).body().path("kind").asString()).isEqualTo("CANCELLATION_FEE");
        assertThat(account(trip, "DRIVER")).as("for the way they drove").isEqualTo(-Split.of(3_000, 5, 20).driverShare());
        everythingAddsUpToZero();
    }

    @Test
    void aRiderWhoIsNotThereOwesTheFeeOnlyIfTheDriverHasWaited() {
        UUID inAHurry = accepted();
        trips.arrive(inAHurry, driver.id());
        Trip free = trips.cancel(inAHurry, driver.id(), CancelReason.RIDER_NOT_THERE);
        assertThat(free.finalFare()).isZero();

        UUID patient = accepted();
        trips.arrive(patient, driver.id());
        Road.pause(2_100);   // and a driver who waits "five minutes" waits two seconds
        assertThat(trips.cancel(patient, driver.id(), CancelReason.RIDER_NOT_THERE).finalFare()).isEqualTo(3_000);
        await("the rider hears why", () -> GATEWAY.events.stream().anyMatch(e -> e.getEventCase() == PushTripEventRequest.EventCase.TRIP_CANCELLED
                && e.getTripId().equals(patient.toString()) && e.getTripCancelled().getFeeMinorUnits() == 3_000 && e.getTripCancelled().getCurrency().equals("INR")));
        awaitStatus(patient, "PAID");
        assertThat(road.count("SELECT count(*) FROM payments WHERE trip_id = ?", inAHurry)).isZero();
    }

    // --- Who sees what ----------------------------------------------------------------------------------------------

    @Test
    void everybodySeesTheirOwnSide() {
        UUID trip = ride();
        awaitStatus(trip, "PAID");
        long fare = fare(trip);
        Split split = Split.of(fare, 5, 20);
        Answer forRider = api.get("/api/v1/trips/" + trip + "/receipt", rider.token());
        assertThat(forRider.body().path("amount").asLong()).isEqualTo(fare);
        assertThat(forRider.body().path("tax").asLong()).isEqualTo(split.tax());
        assertThat(forRider.body().has("earned") || forRider.body().has("platformFee")).isFalse();
        Answer forDriver = api.get("/api/v1/trips/" + trip + "/receipt", driver.token());
        assertThat(forDriver.body().path("earned").asLong()).isEqualTo(split.driverShare());
        assertThat(forDriver.body().has("status") || forDriver.body().has("refunded")).isFalse();

        Account stranger = road.login(road.rider());
        is(api.get("/api/v1/trips/" + trip + "/receipt", stranger.token()), 404, "TRIP_NOT_FOUND");
        is(api.post("/api/v1/trips/" + trip + "/pay", stranger.token(), Map.of()), 404, "PAYMENT_NOT_FOUND");
        is(api.post("/api/v1/trips/" + trip + "/pay", driver.token(), Map.of()), 403, "FORBIDDEN");
        is(api.get("/api/v1/admin/trips/" + trip + "/payment", rider.token()), 403, "FORBIDDEN");
        assertThat(api.get("/api/v1/trips/" + trip + "/receipt", null).status()).isEqualTo(401);
    }

    @Test
    void aDriverSeesWhatTheyEarnedEachDay() {
        UUID first = ride();
        UUID second = ride();
        awaitStatus(first, "PAID");
        awaitStatus(second, "PAID");
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        String path = "/api/v1/driver/earnings?from=" + today.minusDays(6) + "&to=" + today;
        long share = Split.of(fare(first), 5, 20).driverShare() + Split.of(fare(second), 5, 20).driverShare();
        Answer week = api.get(path, driver.token());
        assertThat(week.body().path("days").size()).as(week.text()).isEqualTo(1);
        assertThat(week.body().path("days").get(0).path("day").asString()).isEqualTo(today.toString());
        assertThat(week.body().path("days").get(0).path("trips").asLong()).isEqualTo(2);
        assertThat(week.body().path("days").get(0).path("earned").asLong()).isEqualTo(share);
        api.post("/api/v1/admin/trips/" + first + "/refund", road.login(road.admin()).token(), refund(null, 0, true));
        assertThat(api.get(path, driver.token()).body().path("days").get(0).path("earned").asLong()).isEqualTo(Split.of(fare(second), 5, 20).driverShare());

        assertThat(api.get(path, road.login(road.driver(VehicleTier.MINI, Road.PICKUP)).token()).body().path("days").size()).isZero();
        is(api.get(path, rider.token()), 403, "FORBIDDEN");
        is(api.get("/api/v1/driver/earnings?from=" + today + "&to=" + today.minusDays(1), driver.token()), 400, "INVALID_PERIOD");
        is(api.get("/api/v1/driver/earnings?from=2020-01-01&to=" + today, driver.token()), 400, "INVALID_PERIOD");
        assertThat(api.get("/api/v1/driver/earnings?from=yesterday&to=" + today, driver.token()).status()).isEqualTo(400);
    }

    // --- Tools ---------------------------------------------------------------------------------------------------------

    private UUID accepted() {
        UUID trip = road.book(rider.id()).tripId();
        await("an offer", () -> GATEWAY.offers.stream().anyMatch(o -> o.getTripId().equals(trip.toString())));
        String offer = GATEWAY.offers.stream().filter(o -> o.getTripId().equals(trip.toString())).findFirst().orElseThrow().getOfferId();
        try {
            trips.accept(UUID.fromString(offer), driver.id());
        } catch (ApiException e) {
            throw new AssertionError(e.code(), e);
        }
        return trip;
    }

    private UUID ride() {
        UUID trip = accepted();
        trips.arrive(trip, driver.id());
        String pin = api.get("/api/v1/trips/" + trip, rider.token()).body().path("ridePin").asString();
        trips.start(trip, driver.id(), pin);
        trips.complete(trip, driver.id());
        return trip;
    }

    private void webhook(Order order) {
        String body = PaymentSimulator.event("evt_" + UUID.randomUUID().toString().replace("-", ""), order);
        assertThat(PROVIDER.send(body, PROVIDER.signature(body, now()))).isEqualTo(200);
    }

    private static Map<String, Object> refund(Long amount, long already, boolean driverPays) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("alreadyRefunded", already, "driverPays", driverPays, "note", "detour"));
        if (amount != null) {
            body.put("amount", amount);
        }
        return body;
    }

    private Order orderOf(UUID trip) {
        List<String> ids = jdbc.queryForList("SELECT order_id FROM payment_orders o JOIN payments p USING (payment_id) WHERE p.trip_id = ? ORDER BY order_id",
                String.class, trip);
        return ids.isEmpty() ? null : PROVIDER.orders().stream().filter(o -> o.id().equals(ids.getFirst())).findFirst().orElse(null);
    }

    private void awaitStatus(UUID trip, String status) {
        await(trip + " " + status, () -> status.equals(status(trip)));
    }

    private String status(UUID trip) {
        return jdbc.queryForList("SELECT status FROM payments WHERE trip_id = ?", String.class, trip).stream().findFirst().orElse(null);
    }

    private long fare(UUID trip) {
        return jdbc.queryForObject("SELECT estimated_fare FROM trips WHERE trip_id = ?", Long.class, trip);
    }

    private List<String> books(UUID trip) {
        return jdbc.queryForList("""
                SELECT transaction_type || ' ' || account_type || ' ' || direction || ' ' || amount_minor_units
                FROM ledger_transactions t JOIN ledger_entries e USING (transaction_id) WHERE t.trip_id = ?""", String.class, trip);
    }

    /** Debits minus credits: what this account owes because of this trip. */
    private long account(UUID trip, String account) {
        return road.count("""
                SELECT coalesce(sum(CASE WHEN direction = 'DEBIT' THEN amount_minor_units ELSE -amount_minor_units END), 0)
                FROM ledger_transactions t JOIN ledger_entries e USING (transaction_id) WHERE t.trip_id = ? AND account_type = ?""", trip, account);
    }

    private void everythingAddsUpToZero() {
        assertThat(road.count("SELECT coalesce(sum(CASE WHEN direction = 'DEBIT' THEN amount_minor_units ELSE -amount_minor_units END), 0) FROM ledger_entries")).isZero();
    }

    private double answers(String result) {
        return meters.counter("payments.provider.answers", "result", result).count();
    }

    private static long now() {
        return System.currentTimeMillis() / 1000;
    }
}
