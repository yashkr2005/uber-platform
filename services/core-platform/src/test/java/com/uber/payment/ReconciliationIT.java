package com.uber.payment;

import com.uber.common.id.UuidV7;
import com.uber.payment.Reconciliation.Difference;
import com.uber.payment.Reconciliation.Report;
import com.uber.pricing.VehicleTier;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.PaymentSimulator.Mode;
import com.uber.support.PaymentSimulator.Order;
import com.uber.support.Road;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Answer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;

import static com.uber.support.Road.await;
import static com.uber.support.Road.is;
import static org.assertj.core.api.Assertions.assertThat;

/** Every kind of mistake is made on purpose, and the comparison has to find exactly that one. */
class ReconciliationIT extends IntegrationTest {

    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    @Autowired
    Reconciliation reconciliation;
    @Autowired
    Payments payments;
    @Autowired
    Road road;
    @Autowired
    @AsAdmin
    JdbcTemplate jdbc;
    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Value("${local.server.port}")
    int port;

    UUID rider;
    UUID driver;
    LocalDate today;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        PROVIDER.behave(Mode.PAYS, 10, 1);
        rider = road.rider();
        driver = road.driver(VehicleTier.MINI, Road.PICKUP);
        today = LocalDate.now(INDIA);
        // The job of the app itself must not work on the same days meanwhile.
        jdbc.update("INSERT INTO leases VALUES ('payment-reconciliation', 'this test', now() + interval '1 hour') ON CONFLICT (name) DO UPDATE SET owner = 'this test', expires_at = excluded.expires_at");
        jdbc.update("DELETE FROM reconciliations");
    }

    @AfterEach
    void free() {
        PROVIDER.behave(Mode.PAYS, 20, 1);
        jdbc.update("DELETE FROM reconciliations");
        jdbc.update("DELETE FROM leases WHERE owner = 'this test'");
    }

    @Test
    void aDayOnWhichEverythingFitsHasNoDifference() {
        UUID paid = paid(24_500);
        UUID refunded = paid(10_000);
        payments.refund(refunded, 2_500L, true, 0, r -> { });
        await("refunded", () -> open(refunded) == 0);
        PROVIDER.behave(Mode.DECLINES, 10, 1);
        UUID declined = trip(5_000, "COMPLETED");
        payments.open(declined, Payment.Kind.FARE, rider, driver, 5_000, "INR");
        await("declined", () -> open(declined) == 0);
        Report report = reconciliation.run(today);
        assertThat(report.trips()).isGreaterThanOrEqualTo(3);
        assertThat(report.payments()).isGreaterThanOrEqualTo(3);
        assertThat(report.statement()).isGreaterThanOrEqualTo(4);
        assertThat(kindsAbout(paid)).isEmpty();
        assertThat(kindsAbout(refunded)).isEmpty();
        assertThat(kindsAbout(declined)).isEmpty();
        assertThat(reconciliation.run(today).differences()).as("the same again").isEqualTo(report.differences());
    }

    @Test
    void everyMistakeIsFound() {
        UUID notCharged = trip(12_300, "COMPLETED");
        UUID going = trip(12_300, "IN_PROGRESS");
        UUID otherAmount = paid(20_000);
        jdbc.update("UPDATE trips SET final_fare = 19900 WHERE trip_id = ?", otherAmount);

        UUID ghost = UuidV7.next();
        payments.open(ghost, Payment.Kind.FARE, rider, driver, 4_000, "INR");
        await("paid", () -> open(ghost) == 0);

        UUID missingInBooks = paid(7_000);
        jdbc.update("UPDATE payment_orders SET status = 'FAILED' WHERE order_id = ?", orderOf(missingInBooks));

        UUID vanished = paid(8_000);
        PROVIDER.forget(orderOf(vanished).toString());
        UUID stranger = UuidV7.next();
        PROVIDER.put(new Order(stranger.toString(), "charge", null, 99_900, "INR", "sim_x", System.currentTimeMillis(), "succeeded", null));
        UUID otherAtProvider = paid(6_000);
        Order real = PROVIDER.orders().stream().filter(o -> o.id().equals(orderOf(otherAtProvider).toString())).findFirst().orElseThrow();
        PROVIDER.put(new Order(real.id(), real.kind(), null, 6_100, "INR", real.reference(), real.createdMs(), real.status(), null));

        PROVIDER.behave(Mode.SILENT, 600_000, 1);
        UUID waiting = trip(3_000, "CANCELLED");
        payments.open(waiting, Payment.Kind.CANCELLATION_FEE, rider, driver, 3_000, "INR");
        await("the provider knows it", () -> PROVIDER.orders().stream().anyMatch(o -> o.id().equals(orderOf(waiting).toString())));

        Report report = reconciliation.run(today);
        assertThat(kindsAbout(notCharged)).containsExactly("TRIP_NOT_CHARGED");
        assertThat(kindsAbout(going)).containsExactly("TRIP_NOT_ENDED");
        assertThat(kindsAbout(otherAmount)).containsExactly("CHARGE_DIFFERS_FROM_TRIP");
        assertThat(kindsAbout(ghost)).containsExactly("PAYMENT_WITHOUT_TRIP");
        assertThat(kindsAbout(missingInBooks)).containsExactly("LEDGER_DIFFERS");
        assertThat(kindsAbout(orderOf(missingInBooks))).containsExactly("PROVIDER_DIFFERS");
        assertThat(kindsAbout(orderOf(vanished))).containsExactly("UNKNOWN_TO_PROVIDER");
        assertThat(kindsAbout(stranger)).containsExactly("UNKNOWN_TO_US");
        assertThat(kindsAbout(orderOf(otherAtProvider))).containsExactly("PROVIDER_DIFFERS");
        assertThat(kindsAbout(waiting)).containsExactly("PAYMENT_NOT_DECIDED");
        assertThat(report.differences()).isGreaterThanOrEqualTo(10);

        TestApi api = new TestApi(port, redis);
        String admin = road.login(road.admin()).token();
        Answer seen = api.get("/api/v1/admin/reconciliations/" + today, admin);
        assertThat(seen.body().path("report").path("differences").asLong()).isEqualTo(report.differences());
        assertThat(seen.text()).contains("TRIP_NOT_CHARGED").contains(notCharged.toString());
        is(api.get("/api/v1/admin/reconciliations/2020-01-01", admin), 404, "NOT_RECONCILED");
        is(api.get("/api/v1/admin/reconciliations/" + today, road.login(rider).token()), 403, "FORBIDDEN");
        PROVIDER.forget(stranger.toString());
        jdbc.update("UPDATE payment_orders SET status = 'SUCCEEDED' WHERE order_id = ?", orderOf(missingInBooks));
    }

    /** More orders than fit on one page of the statement. */
    @Test
    void aLongStatementIsReadToTheEnd() {
        LocalDate day = LocalDate.of(2026, 3, 1);
        long start = day.atStartOfDay(INDIA).toInstant().toEpochMilli();
        for (int i = 0; i < 1_201; i++) {
            PROVIDER.put(new Order(UuidV7.next().toString(), "charge", null, 100 + i, "INR", "sim_" + i, start + i, "succeeded", null));
        }
        Report report = reconciliation.run(day);
        assertThat(report.statement()).isEqualTo(1_201);
        assertThat(report.differences()).as("none of them is ours").isEqualTo(1_201);
        PROVIDER.orders().stream().filter(o -> o.createdMs() < start + 2_000 && o.createdMs() >= start).forEach(o -> PROVIDER.forget(o.id()));
    }

    @Test
    void everyDayComesOnceAndAlsoAfterAnOutage() {
        ZonedDateTime night = ZonedDateTime.of(2026, 12, 27, 3, 59, 0, 0, INDIA);
        assertThat(reconciliation.due(night)).as("yesterday is still too fresh").contains(LocalDate.of(2026, 12, 25));
        jdbc.update("INSERT INTO reconciliations VALUES ('2026-12-25', 0, 0, 0, 0)");
        assertThat(reconciliation.due(night)).isEmpty();
        assertThat(reconciliation.due(night.plusMinutes(1))).contains(LocalDate.of(2026, 12, 26));
        assertThat(reconciliation.due(night.plusDays(4))).as("one after the other, none is skipped").contains(LocalDate.of(2026, 12, 26));
        jdbc.update("INSERT INTO reconciliations VALUES ('2026-12-26', 0, 0, 0, 3)");
        assertThat(reconciliation.due(night.plusHours(5))).isEmpty();
    }

    private UUID paid(long amount) {
        UUID trip = trip(amount, "COMPLETED");
        payments.open(trip, Payment.Kind.FARE, rider, driver, amount, "INR");
        await("paid", () -> road.count("SELECT count(*) FROM payments WHERE trip_id = ? AND status = 'PAID'", trip) == 1);
        return trip;
    }

    private UUID trip(long fare, String status) {
        UUID id = UuidV7.next();
        Timestamp at = Timestamp.from(UuidV7.timestamp(id));
        boolean ended = !status.equals("IN_PROGRESS");
        jdbc.update("""
                INSERT INTO trips (trip_id, created_at, rider_id, driver_id, city_id, vehicle_tier, status, pickup_lat, pickup_lng, drop_lat, drop_lng,
                                   pickup_h3_index, currency, estimated_fare, final_fare, quote_token_hash, assigned_at, started_at, completed_at, cancelled_at, cancelled_by)
                VALUES (?, ?, ?, ?, 'BLR', 'MINI', ?, 12.9, 77.6, 12.9, 77.6, '8861892585fffff', 'INR', ?, ?, repeat('a', 64), ?, ?, ?, ?, ?)""",
                id, at, rider, driver, status, fare, ended ? fare : null, at, at, status.equals("COMPLETED") ? at : null,
                status.equals("CANCELLED") ? at : null, status.equals("CANCELLED") ? "RIDER" : null);
        return id;
    }

    private long open(UUID trip) {
        return road.count("SELECT count(*) FROM payment_orders o JOIN payments p USING (payment_id) WHERE p.trip_id = ? AND o.status = 'OPEN'", trip);
    }

    private UUID orderOf(UUID trip) {
        return jdbc.queryForObject("SELECT order_id FROM payment_orders o JOIN payments p USING (payment_id) WHERE p.trip_id = ? ORDER BY order_id LIMIT 1", UUID.class, trip);
    }

    /** Trips of other tests of today are in the list too, so each of ours is looked up. */
    private List<String> kindsAbout(UUID subject) {
        return reconciliation.differences(today, 100_000).stream().filter(d -> d.subjectId().equals(subject)).map(Difference::kind).toList();
    }
}
