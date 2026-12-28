package com.uber.payment;

import com.uber.common.background.Leases;
import com.uber.common.db.Sql;
import com.uber.common.id.UuidV7;
import com.uber.payment.PaymentProvider.OrderState;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Compares, every night, three things that should say the same about yesterday: the
 * trips, our books and the provider's statement. Each difference is a row in
 * reconciliation_differences, and an alert.
 *
 * <p>It repairs nothing. Whatever it finds should be impossible, so a person has to see why
 * it happened; a job that quietly evens things out would hide the mistake that makes them.
 *
 * <p>IDs are UUIDv7, so "everything of that day" is a range of the primary key: it needs
 * no other index, and one day costs the same after ten years.
 */
@Component
public class Reconciliation {

    private static final Logger log = LoggerFactory.getLogger(Reconciliation.class);
    private static final String LEASE = "payment-reconciliation";

    /**
     * Each query finds one kind of difference: subject_id, expected, found.
     * :from and :to are IDs, the first of an hour and of the next one, :start and :end the same as times, :day is the day.
     *
     * <p>Hour by hour, because the app gives up a statement after ten seconds. A check of the whole day in one statement
     * needs those for some 100,000 trips, and then it would fail every night from the day on which there are that many.
     */
    private static final Map<String, String> CHECKS = checks();

    private static Map<String, String> checks() {
        Map<String, String> checks = new LinkedHashMap<>();
        String endedTrips = """
                (SELECT trip_id, status, final_fare, currency FROM trips
                 WHERE trip_id >= :from AND trip_id < :to AND created_at >= :start AND created_at < :end) t""";
        checks.put("TRIP_NOT_CHARGED", """
                SELECT t.trip_id, t.final_fare || ' ' || t.currency, NULL FROM""" + endedTrips + """
                 LEFT JOIN payments p ON p.trip_id = t.trip_id
                WHERE t.status IN ('COMPLETED', 'CANCELLED') AND t.final_fare > 0 AND p.trip_id IS NULL""");
        checks.put("CHARGE_DIFFERS_FROM_TRIP", """
                SELECT t.trip_id, coalesce(t.final_fare, 0) || ' ' || t.currency, p.amount || ' ' || p.currency FROM""" + endedTrips + """
                 JOIN payments p ON p.trip_id = t.trip_id
                WHERE (p.amount, p.currency) IS DISTINCT FROM (t.final_fare, t.currency)""");
        // The trip may be from the evening before, or from last week if the payment had to wait. Its ID says when it was booked.
        checks.put("PAYMENT_WITHOUT_TRIP", """
                SELECT p.trip_id, NULL, p.amount || ' ' || p.currency FROM payments p
                WHERE p.payment_id >= :from AND p.payment_id < :to
                  AND NOT EXISTS (SELECT 1 FROM trips t WHERE t.trip_id = p.trip_id AND t.created_at = uuid_v7_to_timestamptz(p.trip_id))""");
        // The night after its day, no trip should still be going on.
        checks.put("TRIP_NOT_ENDED", "SELECT t.trip_id, NULL, t.status FROM" + endedTrips + " WHERE t.status NOT IN ('COMPLETED', 'CANCELLED')");
        checks.put("PAYMENT_NOT_DECIDED", """
                SELECT trip_id, NULL, status FROM payments WHERE payment_id >= :from AND payment_id < :to AND status = 'PENDING'""");
        // What the rider still owes, or gets back, has to follow from the payment and its orders.
        checks.put("LEDGER_DIFFERS", """
                SELECT x.trip_id, x.expected::text, x.found::text FROM (
                    SELECT p.trip_id,
                           p.amount - p.refunded - CASE WHEN p.status = 'WAIVED' THEN p.amount ELSE 0 END
                               - coalesce((SELECT sum(CASE WHEN o.kind = 'CHARGE' THEN o.amount ELSE -o.amount END)
                                           FROM payment_orders o WHERE o.payment_id = p.payment_id AND o.status = 'SUCCEEDED'), 0) AS expected,
                           coalesce((SELECT sum(CASE WHEN e.direction = 'DEBIT' THEN e.amount_minor_units ELSE -e.amount_minor_units END)
                                     FROM ledger_transactions l JOIN ledger_entries e ON e.transaction_id = l.transaction_id
                                     WHERE l.trip_id = p.trip_id AND e.account_type = 'RIDER'), 0) AS found
                    FROM payments p WHERE p.payment_id >= :from AND p.payment_id < :to) x
                WHERE x.expected <> x.found""");
        // What the riders got back, or will get, is what was decided, and every charge that came too often. The books alone do not
        // show it: money that goes out twice is written down twice. Compared on the day on which a refund was ordered.
        checks.put("REFUND_DIFFERS", """
                SELECT x.trip_id, x.expected::text, x.found::text FROM (
                    SELECT p.trip_id,
                           p.refunded + coalesce((SELECT sum(o.amount) FROM payment_orders o WHERE o.payment_id = p.payment_id AND o.kind = 'CHARGE'
                                                  AND o.status = 'SUCCEEDED' AND o.order_id IS DISTINCT FROM p.paid_by), 0) AS expected,
                           coalesce((SELECT sum(o.amount) FROM payment_orders o WHERE o.payment_id = p.payment_id AND o.kind <> 'CHARGE'
                                     AND o.status IN ('OPEN', 'SUCCEEDED')), 0) AS found
                    FROM payments p WHERE p.payment_id IN (SELECT payment_id FROM payment_orders
                                                           WHERE created_at >= :start AND created_at < :end AND kind <> 'CHARGE')) x
                WHERE x.expected <> x.found""");
        checks.put("LEDGER_NOT_BALANCED", """
                SELECT transaction_id, '0', sum(CASE WHEN direction = 'DEBIT' THEN amount_minor_units ELSE -amount_minor_units END)::text
                FROM ledger_entries
                WHERE transaction_id IN (SELECT transaction_id FROM ledger_transactions WHERE transaction_id >= :from AND transaction_id < :to)
                GROUP BY transaction_id
                HAVING sum(CASE WHEN direction = 'DEBIT' THEN amount_minor_units ELSE -amount_minor_units END) <> 0""");
        checks.put("UNKNOWN_TO_US", """
                SELECT s.order_id, NULL, s.kind || ' ' || s.status || ' ' || s.amount || ' ' || s.currency
                FROM payment_statements s LEFT JOIN payment_orders o ON o.order_id = s.order_id
                WHERE s.day = :day AND o.order_id IS NULL""");
        checks.put("PROVIDER_DIFFERS", """
                SELECT s.order_id, o.kind || ' ' || o.status || ' ' || o.amount || ' ' || o.currency,
                       s.kind || ' ' || s.status || ' ' || s.amount || ' ' || s.currency
                FROM payment_statements s JOIN payment_orders o ON o.order_id = s.order_id
                WHERE s.day = :day AND (s.amount <> o.amount OR s.currency <> o.currency
                    OR s.kind <> CASE WHEN o.kind = 'CHARGE' THEN 'charge' ELSE 'refund' END
                    OR s.status <> CASE o.status WHEN 'OPEN' THEN 'PROCESSING' ELSE o.status END)""");
        // By the provider's clock: an order may reach it days after it was made, if it was down.
        checks.put("UNKNOWN_TO_PROVIDER", """
                SELECT o.order_id, o.kind || ' ' || o.status || ' ' || o.amount || ' ' || o.currency, NULL FROM payment_orders o
                WHERE o.provider_created_at >= :start AND o.provider_created_at < :end
                  AND NOT EXISTS (SELECT 1 FROM payment_statements s WHERE s.day = :day AND s.order_id = o.order_id)""");
        return checks;
    }

    /** @param statement how many orders were on the provider's statement */
    public record Report(LocalDate day, long trips, long payments, long statement, long differences, Instant finishedAt) {
    }

    /** @param subjectId a trip or an order, depending on the kind */
    public record Difference(String kind, UUID subjectId, String expected, String found) {
    }

    private final JdbcClient jdbc;
    private final PaymentProvider provider;
    private final Leases leases;
    private final ZoneId zone;
    private final LocalTime at;
    private final TransactionTemplate transaction;
    private volatile double differences;
    private volatile double hoursSinceLast;

    Reconciliation(JdbcClient jdbc, PaymentProvider provider, Leases leases, PaymentProperties properties, MeterRegistry meters,
                   PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.provider = provider;
        this.leases = leases;
        this.zone = properties.timeZone();
        this.at = properties.reconcileAt();
        this.transaction = new TransactionTemplate(transactions);
        Gauge.builder("payments.reconciliation.differences", this, r -> r.differences)
                .description("Differences between trips, books and the provider, in the last seven days").register(meters);
        Gauge.builder("payments.reconciliation.age.hours", this, r -> r.hoursSinceLast)
                .description("Hours since the end of the last day that was compared").register(meters);
    }

    /** Asks often and works once a day, so a pod that was restarted at the wrong minute costs nothing. */
    @Scheduled(initialDelay = 60_000, fixedDelay = 300_000)
    void runWhenDue() {
        try {
            Optional<LocalDate> due = due(ZonedDateTime.now(Clock.system(zone)));
            if (due.isPresent() && leases.hold(LEASE, Duration.ofMinutes(30))) {
                run(due.get());
                leases.release(LEASE);
            }
            measure();
        } catch (DataAccessException | TransactionException | PaymentProvider.Unavailable e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("reconciliation_failed_will_retry");
        }
    }

    /** The oldest day that was not compared yet, up to yesterday. After an outage of three days, all three are done. */
    Optional<LocalDate> due(ZonedDateTime now) {
        LocalDate yesterday = now.toLocalDate().minusDays(1);
        LocalDate newest = now.toLocalTime().isBefore(at) ? yesterday.minusDays(1) : yesterday;
        LocalDate next = jdbc.sql("SELECT max(day) + 1 FROM reconciliations").query(LocalDate.class).optional().orElse(newest);
        return next.isAfter(newest) ? Optional.empty() : Optional.of(next);
    }

    /** Can be repeated for the same day, also by hand after something was repaired. */
    public Report run(LocalDate day) {
        Instant start = day.atStartOfDay(zone).toInstant();
        Instant end = day.plusDays(1).atStartOfDay(zone).toInstant();
        // Page by page and without an open transaction: the provider may be slow.
        jdbc.sql("DELETE FROM payment_statements WHERE day = :day").param("day", day).update();
        jdbc.sql("DELETE FROM payment_statements WHERE day < :day - 90").param("day", day).update();   // the differences stay
        provider.statement(start, end, page -> save(day, page));
        Report report = transaction.execute(status -> compare(day, start, end));
        var line = report.differences() == 0 ? log.atInfo() : log.atError();
        line.addKeyValue("day", day).addKeyValue("trips", report.trips()).addKeyValue("payments", report.payments())
                .addKeyValue("statement", report.statement()).addKeyValue("differences", report.differences()).log("reconciliation_finished");
        return report;
    }

    private void save(LocalDate day, List<OrderState> page) {
        if (page.isEmpty()) {
            return;
        }
        // One statement for up to 500 rows; a round trip for each would take minutes for a busy day.
        StringBuilder rows = new StringBuilder();
        Map<String, Object> params = new LinkedHashMap<>(Map.of("day", day));
        for (int i = 0; i < page.size(); i++) {
            OrderState o = page.get(i);
            rows.append(i == 0 ? "" : ", ").append("(:day, :id").append(i).append(", :kind").append(i).append(", :status").append(i)
                    .append(", :currency").append(i).append(", :amount").append(i).append(')');
            params.put("id" + i, o.orderId());
            params.put("kind" + i, o.kind());
            params.put("status" + i, o.status().name());
            params.put("currency" + i, o.currency());
            params.put("amount" + i, o.amount());
        }
        jdbc.sql("INSERT INTO payment_statements (day, order_id, kind, status, currency, amount) VALUES " + rows + " ON CONFLICT (day, order_id) DO NOTHING")
                .params(params).update();
    }

    private Report compare(LocalDate day, Instant start, Instant end) {
        Map<String, Object> params = between(day, start, end);
        jdbc.sql("DELETE FROM reconciliations WHERE day = :day").param("day", day).update();   // and its differences with it
        jdbc.sql("""
                        INSERT INTO reconciliations (day, trips, payments, statement, differences) SELECT :day,
                            (SELECT count(*) FROM trips WHERE trip_id >= :from AND trip_id < :to AND created_at >= :start AND created_at < :end),
                            (SELECT count(*) FROM payments WHERE payment_id >= :from AND payment_id < :to),
                            (SELECT count(*) FROM payment_statements WHERE day = :day), 0""")
                .params(params).update();
        int found = 0;
        for (Map.Entry<String, String> check : CHECKS.entrySet()) {
            if (check.getValue().contains("s.day = :day")) {   // the statement of the provider has a day and no hours; two lists of IDs, which is quick
                found += save(check, params);
                continue;
            }
            Instant next;
            for (Instant hour = start; hour.isBefore(end); hour = next) {
                next = hour.plus(Duration.ofHours(1)).isBefore(end) ? hour.plus(Duration.ofHours(1)) : end;
                found += save(check, between(day, hour, next));
            }
        }
        return jdbc.sql("UPDATE reconciliations SET differences = :found WHERE day = :day RETURNING day, trips, payments, statement, differences, finished_at")
                .param("found", found).param("day", day).query(Report.class).single();
    }

    private static Map<String, Object> between(LocalDate day, Instant start, Instant end) {
        return Map.of("day", day, "start", Sql.time(start), "end", Sql.time(end), "from", UuidV7.lowerBound(start), "to", UuidV7.lowerBound(end));
    }

    /** A trip can be in the lists of two hours, if there was a refund in both. It is one difference. */
    private int save(Map.Entry<String, String> check, Map<String, Object> params) {
        return jdbc.sql("INSERT INTO reconciliation_differences (day, kind, subject_id, expected, found) SELECT :day, '" + check.getKey()
                + "', d.* FROM (" + check.getValue() + ") d ON CONFLICT DO NOTHING").params(params).update();
    }

    public Optional<Report> report(LocalDate day) {
        return jdbc.sql("SELECT day, trips, payments, statement, differences, finished_at FROM reconciliations WHERE day = :day")
                .param("day", day).query(Report.class).optional();
    }

    public List<Difference> differences(LocalDate day, int limit) {
        return jdbc.sql("""
                        SELECT kind, subject_id, expected, found FROM reconciliation_differences WHERE day = :day
                        ORDER BY kind, subject_id LIMIT :limit""")
                .param("day", day).param("limit", limit).query(Difference.class).list();
    }

    void measure() {
        differences = jdbc.sql("SELECT coalesce(sum(differences), 0) FROM reconciliations WHERE day > current_date - 8").query(Double.class).single();
        // Before the very first one there is nothing that could be late.
        hoursSinceLast = jdbc.sql("SELECT max(day) + 1 FROM reconciliations").query(LocalDate.class).optional()
                .map(d -> Duration.between(d.atStartOfDay(zone).toInstant(), Instant.now()).toMinutes() / 60.0).orElse(0.0);
    }
}
