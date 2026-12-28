package com.uber.payment;

import com.uber.common.db.ReadReplica;
import com.uber.common.id.UuidV7;
import com.uber.common.tracing.Tracing;
import com.uber.common.web.ApiException;
import com.uber.payment.Ledger.Account;
import com.uber.payment.Ledger.Type;
import com.uber.payment.PaymentProvider.OrderState;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.uber.payment.Ledger.credit;
import static com.uber.payment.Ledger.debit;

/**
 * Every change of a payment: a trip is over, the provider has answered, the rider pays
 * again, support gives money back. Each is one transaction over the payment, its orders
 * and the ledger.
 *
 * <p><b>Nothing counts twice.</b> A trip has at most one payment (a unique column). An
 * order ends once: each change first locks the payment, and whoever comes second finds
 * the order ended. So the event from Kafka, the provider's webhook and our own question
 * may each come three times and in any order.
 *
 * <p><b>No call to the provider happens here.</b> A transaction only writes down what the
 * provider has to do; {@link PaymentOrders} sends it afterwards, and again until there
 * is an answer.
 */
@Service
public class Payments {

    private static final Logger log = LoggerFactory.getLogger(Payments.class);
    /** So many times a rider can try to pay for one trip, and so many times a refund goes out by itself. */
    static final int MAX_ORDERS = 10;
    private static final Duration REFUND_AGAIN_AFTER = Duration.ofHours(1);

    /** What became of an answer of the provider. */
    enum Result {
        /** It has changed something. */
        APPLIED,
        /** The order is still being worked on. */
        PROCESSING,
        /** The order had ended like this before: a repetition. */
        REPEATED,
        /** "Declined" after "paid": the first answer stays, and the daily comparison would find a mistake. */
        TOO_LATE,
        /** Another amount, currency or kind than we asked for. Nothing is changed; somebody has to look. */
        MISMATCH,
        /** Not our order. */
        UNKNOWN
    }

    /** A payment was decided: for the rider's phone (Spring event, after the commit). */
    public record PaymentDecided(UUID paymentId, UUID tripId, UUID riderId, String status, long amount, String currency) {
    }

    private final JdbcClient jdbc;
    private final Ledger ledger;
    private final PaymentProperties properties;
    private final ReadReplica replica;
    private final Tracing tracing;
    private final ApplicationEventPublisher events;
    private final MeterRegistry meters;
    private final Timer decision;
    private final Counter refundedTwice;
    private final TransactionTemplate transaction;

    public Payments(JdbcClient jdbc, Ledger ledger, PaymentProperties properties, ReadReplica replica, Tracing tracing, ApplicationEventPublisher events,
                    MeterRegistry meters, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.properties = properties;
        this.replica = replica;
        this.tracing = tracing;
        this.events = events;
        this.meters = meters;
        this.transaction = new TransactionTemplate(transactions);
        this.decision = Timer.builder("payments.decision").description("From the order to charge a rider until the provider's answer was in the books")
                .serviceLevelObjectives(Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15))
                .register(meters);
        this.refundedTwice = Counter.builder("payments.refunds.twice").description("Refunds that went out twice: somebody has to get the money back")
                .register(meters);
        for (Payment.Status status : Payment.Status.values()) {   // all from the start: a graph shows 0, not a gap
            changes(status);
        }
        for (Result result : Result.values()) {
            answers(result);
        }
    }

    // --- A trip is over ----------------------------------------------------------------------

    /** @return false if this trip has its payment already */
    boolean open(UUID tripId, Payment.Kind kind, UUID riderId, UUID driverId, long amount, String currency) {
        UUID id = UuidV7.next();
        Split split = Split.of(amount, properties.taxPercent(), properties.platformFeePercent());
        boolean opened = Boolean.TRUE.equals(transaction.execute(status -> {
            int isNew = jdbc.sql("""
                            INSERT INTO payments (payment_id, trip_id, kind, rider_id, driver_id, currency, amount, tax, platform_fee, driver_share)
                            VALUES (:id, :trip, :kind, :rider, :driver, :currency, :amount, :tax, :fee, :share) ON CONFLICT (trip_id) DO NOTHING""")
                    .param("id", id).param("trip", tripId).param("kind", kind.name()).param("rider", riderId).param("driver", driverId)
                    .param("currency", currency).param("amount", amount)
                    .param("tax", split.tax()).param("fee", split.platformFee()).param("share", split.driverShare())
                    .update();
            if (isNew == 0) {
                return false;
            }
            ledger.post("charge:" + tripId, kind == Payment.Kind.FARE ? Type.TRIP_CHARGE : Type.CANCELLATION_FEE, tripId, currency,
                    debit(Account.RIDER, riderId, amount), credit(Account.DRIVER, driverId, split.driverShare()),
                    credit(Account.PLATFORM_REVENUE, null, split.platformFee()), credit(Account.TAX_PAYABLE, null, split.tax()));
            order(tripId, id, PaymentOrder.Kind.CHARGE, null, null, amount, currency, Duration.ZERO);
            return true;
        }));
        if (opened) {
            changes(Payment.Status.PENDING).increment();
            replica.changed(riderId, driverId);
            log.atInfo().addKeyValue("trip_id", tripId).addKeyValue("payment_id", id).addKeyValue("kind", kind).log("payment_opened");
        }
        return opened;
    }

    // --- The provider has answered -------------------------------------------------------------

    /** The provider has the order and works on it: the usual answer to a new one. Nothing changes, so nothing is locked. */
    void stillProcessing() {
        answers(Result.PROCESSING).increment();
    }

    /** Takes over what the provider says about an order: by webhook, or because we have asked. */
    Result settle(OrderState state) {
        return settle(state, result -> { });
    }

    /** @param alsoSave runs in the same transaction, whatever the result is */
    Result settle(OrderState state, Consumer<Result> alsoSave) {
        Runnable[] afterwards = {() -> { }};
        String[] ride = new String[1];
        Result result = transaction.execute(status -> {
            Result r = settleLocked(state, afterwards, ride);
            alsoSave.accept(r);
            return r;
        });
        answers(result).increment();
        if (result == Result.MISMATCH || result == Result.TOO_LATE) {
            log.atError().addKeyValue("order_id", state.orderId()).addKeyValue("result", result).addKeyValue("provider_status", state.status())
                    .log("payment_provider_disagrees");
        }
        Tracing.in(ride[0], afterwards[0]);
        return result;
    }

    private Result settleLocked(OrderState state, Runnable[] afterwards, String[] ride) {
        // First the payment, then its orders, in every transaction: so two of them never wait for each other in a circle.
        Payment payment = jdbc.sql("SELECT " + Payment.COLUMNS
                        + " FROM payments WHERE payment_id = (SELECT payment_id FROM payment_orders WHERE order_id = :order) FOR UPDATE")
                .param("order", state.orderId()).query(Payment.class).optional().orElse(null);
        if (payment == null) {
            return Result.UNKNOWN;
        }
        PaymentOrder order = jdbc.sql("SELECT " + PaymentOrder.COLUMNS + " FROM payment_orders WHERE order_id = :id")
                .param("id", state.orderId()).query(PaymentOrder.class).single();
        if (!order.matches(state)) {
            return Result.MISMATCH;
        }
        if (state.status() == PaymentProvider.Status.PROCESSING) {
            return Result.PROCESSING;   // also when it has ended: the webhook was faster than the answer to our call
        }
        PaymentOrder.Status now = PaymentOrder.Status.valueOf(state.status().name());
        if (order.status() == now) {
            return Result.REPEATED;
        }
        if (order.status() == PaymentOrder.Status.SUCCEEDED) {
            return Result.TOO_LATE;
        }
        ride[0] = order.traceParent();
        tracing.step("payment " + order.kind().name().toLowerCase(Locale.ROOT) + " " + now.name().toLowerCase(Locale.ROOT), ride[0], payment.tripId(),
                () -> end(payment, order, now, state, afterwards));
        return Result.APPLIED;
    }

    private void end(Payment payment, PaymentOrder order, PaymentOrder.Status now, OrderState state, Runnable[] afterwards) {
        // Also from FAILED to SUCCEEDED: money that has arrived has to be in the books, whatever was said before.
        long tookMs = jdbc.sql("""
                        UPDATE payment_orders SET status = :status, failure_code = :failure, ended_at = now(),
                               provider_ref = :ref, provider_created_at = to_timestamp(:created / 1000.0)
                        WHERE order_id = :id RETURNING (extract(epoch FROM ended_at - created_at) * 1000)::bigint""")
                .param("status", now.name()).param("failure", state.failureCode()).param("ref", state.reference())
                .param("created", state.createdAt().toEpochMilli()).param("id", order.orderId()).query(Long.class).single();
        if (order.kind() != PaymentOrder.Kind.CHARGE) {
            refundEnded(payment, order, now);
        } else if (now == PaymentOrder.Status.SUCCEEDED) {
            paid(payment, order, tookMs, afterwards);
        } else {
            declined(payment, state.failureCode(), tookMs, afterwards);
        }
    }

    private void paid(Payment payment, PaymentOrder order, long tookMs, Runnable[] afterwards) {
        ledger.post("received:" + order.orderId(), Type.PAYMENT_RECEIVED, payment.tripId(), order.currency(),
                debit(Account.PAYMENT_GATEWAY_CLEARING, null, order.amount()), credit(Account.RIDER, payment.riderId(), order.amount()));
        if (payment.status() == Payment.Status.PAID || payment.status() == Payment.Status.WAIVED) {
            // An order that was "declined" went through after all, and the rider has paid with another one, or did not have to.
            order(payment.tripId(), payment.paymentId(), PaymentOrder.Kind.RETURN, order.orderId(), null, order.amount(), order.currency(), Duration.ZERO);
            log.atWarn().addKeyValue("payment_id", payment.paymentId()).addKeyValue("order_id", order.orderId()).log("paid_twice_returning_it");
            return;
        }
        jdbc.sql("UPDATE payments SET status = 'PAID', paid_at = now(), paid_by = :order, failure_code = NULL WHERE payment_id = :id")
                .param("order", order.orderId()).param("id", payment.paymentId()).update();
        afterwards[0] = () -> decided(payment, Payment.Status.PAID, tookMs);
    }

    private void declined(Payment payment, String why, long tookMs, Runnable[] afterwards) {
        if (payment.status() != Payment.Status.PENDING) {
            return;
        }
        jdbc.sql("UPDATE payments SET status = 'FAILED', failure_code = :why WHERE payment_id = :id")
                .param("why", why).param("id", payment.paymentId()).update();
        afterwards[0] = () -> decided(payment, Payment.Status.FAILED, tookMs);
    }

    /** How the orders of one debt stand, see {@link PaymentOrder#refundOf}. */
    private record Debt(long open, long succeeded, long failed) {
    }

    private void refundEnded(Payment payment, PaymentOrder order, PaymentOrder.Status now) {
        UUID first = order.refundOf() == null ? order.orderId() : order.refundOf();
        if (now == PaymentOrder.Status.SUCCEEDED) {
            ledger.post("refunded:" + order.orderId(), Type.REFUND_PAID, payment.tripId(), order.currency(),
                    debit(Account.RIDER, payment.riderId(), order.amount()), credit(Account.PAYMENT_GATEWAY_CLEARING, null, order.amount()));
            // It may have been "failed" before, and another one waits to go out in its place. That one is not needed any more.
            // One that has been sent already cannot be taken back here: PaymentOrders asks about this one before it sends that one.
            jdbc.sql("UPDATE payment_orders SET status = 'CANCELLED', ended_at = now() WHERE payment_id = :id AND refund_of = :first AND status = 'OPEN' AND tries = 0")
                    .param("id", payment.paymentId()).param("first", first).update();
            if (debt(payment, first).succeeded() > 1) {
                refundedTwice.increment();
                log.atError().addKeyValue("payment_id", payment.paymentId()).addKeyValue("order_id", order.orderId()).log("refund_paid_twice");
            }
            return;
        }
        Debt debt = debt(payment, first);
        if (debt.open() + debt.succeeded() > 0) {
            return;   // the money has arrived with another one, or another one is on its way
        }
        // The books say that we owe it, so it goes out again, as a new order: the old one is over for the provider.
        boolean again = debt.failed() < MAX_ORDERS;
        if (again) {
            order(payment.tripId(), payment.paymentId(), PaymentOrder.Kind.RETURN, order.chargeId(), first, order.amount(), order.currency(), REFUND_AGAIN_AFTER);
        }
        log.atError().addKeyValue("payment_id", payment.paymentId()).addKeyValue("order_id", order.orderId()).addKeyValue("again", again).log("refund_failed");
    }

    private Debt debt(Payment payment, UUID first) {
        return jdbc.sql("""
                        SELECT count(*) FILTER (WHERE status = 'OPEN') AS open, count(*) FILTER (WHERE status = 'SUCCEEDED') AS succeeded,
                               count(*) FILTER (WHERE status = 'FAILED') AS failed
                        FROM payment_orders WHERE payment_id = :id AND (order_id = :first OR refund_of = :first)""")
                .param("id", payment.paymentId()).param("first", first).query(Debt.class).single();
    }

    /** The refunds this one is to replace: they have failed, as far as we know. */
    List<UUID> failedBefore(PaymentOrder order) {
        return order.refundOf() == null ? List.of()
                : jdbc.sql("SELECT order_id FROM payment_orders WHERE payment_id = :id AND (order_id = :first OR refund_of = :first) AND status = 'FAILED' ORDER BY order_id")
                .param("id", order.paymentId()).param("first", order.refundOf()).query(UUID.class).list();
    }

    /** The refund that this one is to replace, or another replacement, went through after all. */
    boolean arrivedWithAnother(PaymentOrder order) {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM payment_orders WHERE payment_id = :payment AND (order_id = :first OR refund_of = :first)
                                       AND status = 'SUCCEEDED')""")
                .param("payment", order.paymentId()).param("first", order.refundOf()).query(Boolean.class).single();
    }

    /** Only for an order that the provider does not know, and only by whoever has taken it to send it. */
    boolean withdraw(PaymentOrder order) {
        return jdbc.sql("UPDATE payment_orders SET status = 'CANCELLED', ended_at = now() WHERE order_id = :id AND status = 'OPEN'")
                .param("id", order.orderId()).update() == 1;
    }

    private void decided(Payment payment, Payment.Status status, long tookMs) {
        changes(status).increment();
        decision.record(tookMs, TimeUnit.MILLISECONDS);
        replica.changed(payment.riderId(), payment.driverId());
        log.atInfo().addKeyValue("trip_id", payment.tripId()).addKeyValue("payment_id", payment.paymentId()).addKeyValue("status", status)
                .log("payment_decided");
        try {
            events.publishEvent(new PaymentDecided(payment.paymentId(), payment.tripId(), payment.riderId(), status.name(),
                    payment.amount(), payment.currency()));
        } catch (RuntimeException e) {   // it is saved; the phone asks by itself
            log.atError().setCause(e).addKeyValue("payment_id", payment.paymentId()).log("payment_not_followed_up");
        }
    }

    // --- The rider pays again ----------------------------------------------------------------------

    /**
     * For a payment that was declined. A second tap finds it PENDING, and nothing more happens.
     *
     * @return what this call has found: FAILED if it has started a new try
     */
    Payment.Status payAgain(UUID tripId, UUID riderId) {
        Payment.Status before = transaction.execute(status -> {
            Payment payment = lock(tripId).filter(p -> p.riderId().equals(riderId)).orElseThrow(Payments::notFound);
            if (payment.status() != Payment.Status.FAILED) {
                return payment.status();
            }
            long orders = jdbc.sql("SELECT count(*) FROM payment_orders WHERE payment_id = :id AND kind = 'CHARGE'")
                    .param("id", payment.paymentId()).query(Long.class).single();
            if (orders >= MAX_ORDERS) {
                throw new ApiException(HttpStatus.CONFLICT, "TOO_MANY_TRIES", "This payment was declined too often; please contact support");
            }
            jdbc.sql("UPDATE payments SET status = 'PENDING', failure_code = NULL WHERE payment_id = :id").param("id", payment.paymentId()).update();
            order(tripId, payment.paymentId(), PaymentOrder.Kind.CHARGE, null, null, payment.amount(), payment.currency(), Duration.ZERO);
            return payment.status();
        });
        if (before == Payment.Status.FAILED) {
            changes(Payment.Status.PENDING).increment();
            replica.changed(riderId);
        }
        return before;
    }

    /**
     * The trip this rider has not paid for: nobody drives on with a card that does not work. A payment that was declined
     * and is being tried again counts too: "pay again" is quickly tapped, and says nothing about the card.
     */
    public Optional<UUID> owedBy(UUID riderId) {
        return jdbc.sql("""
                        SELECT p.trip_id FROM payments p WHERE p.rider_id = :id AND p.status IN ('PENDING', 'FAILED')
                            AND (p.status = 'FAILED' OR EXISTS (SELECT 1 FROM payment_orders o
                                WHERE o.payment_id = p.payment_id AND o.kind = 'CHARGE' AND o.status = 'FAILED'))
                        LIMIT 1""")
                .param("id", riderId).query(UUID.class).optional();
    }

    // --- Support gives money back -----------------------------------------------------------------------

    /** @param refunded all refunds of this payment so far. waived: the rider had not paid, and does not have to any more */
    record Refund(UUID paymentId, long amount, String currency, long refunded, boolean waived) {
    }

    /**
     * @param amount      null: everything that is left
     * @param driverPays  the driver gives back their share (they took a detour); else we pay it
     * @param soFar       what the admin has seen as already refunded. Two admins with the same complaint in
     *                    front of them, or one who taps twice, would otherwise refund it twice
     * @param alsoSave    runs in the same transaction
     */
    Refund refund(UUID tripId, Long amount, boolean driverPays, long soFar, Consumer<Refund> alsoSave) {
        Payment[] was = new Payment[1];
        Refund refund = transaction.execute(status -> {
            Payment payment = lock(tripId).orElseThrow(Payments::notFound);
            was[0] = payment;
            if (payment.refunded() != soFar || payment.status() == Payment.Status.WAIVED) {
                throw new ApiException(HttpStatus.CONFLICT, "ALREADY_REFUNDED",
                        payment.status() == Payment.Status.WAIVED ? "This payment was waived" : "Meanwhile " + payment.refunded() + " was refunded; look again");
            }
            long left = payment.amount() - payment.refunded();
            long now = amount == null ? left : amount;
            if (now <= 0 || now > left) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "REFUND_TOO_HIGH", "At most " + left + " can be refunded");
            }
            boolean waived = payment.status() == Payment.Status.FAILED;
            if (payment.status() == Payment.Status.PENDING || waived && now != payment.amount()) {
                throw new ApiException(HttpStatus.CONFLICT, "NOT_PAID_YET", waived ? "The rider has not paid; only the whole amount can be waived"
                        : "The provider has not decided yet; try again later");
            }
            Split parts = payment.split().ofRefund(payment.refunded(), now);
            UUID orderId = waived ? null
                    : order(tripId, payment.paymentId(), PaymentOrder.Kind.REFUND, payment.paidBy(), null, now, payment.currency(), Duration.ZERO);
            ledger.post("refund:" + (waived ? "waived:" + tripId : orderId), Type.TRIP_REFUND, tripId, payment.currency(),
                    credit(Account.RIDER, payment.riderId(), now), debit(Account.TAX_PAYABLE, null, parts.tax()),
                    debit(Account.PLATFORM_REVENUE, null, parts.platformFee() + (driverPays ? 0 : parts.driverShare())),
                    debit(Account.DRIVER, payment.driverId(), driverPays ? parts.driverShare() : 0));
            jdbc.sql("UPDATE payments SET status = :status, refunded = refunded + :now WHERE payment_id = :id")
                    .param("status", (waived ? Payment.Status.WAIVED : payment.status()).name()).param("now", waived ? 0 : now)
                    .param("id", payment.paymentId()).update();
            Refund r = new Refund(payment.paymentId(), now, payment.currency(), payment.refunded() + (waived ? 0 : now), waived);
            alsoSave.accept(r);
            return r;
        });
        if (refund.waived()) {
            changes(Payment.Status.WAIVED).increment();
        }
        replica.changed(was[0].riderId(), was[0].driverId());
        log.atInfo().addKeyValue("trip_id", tripId).addKeyValue("payment_id", refund.paymentId()).addKeyValue("waived", refund.waived()).log("payment_refunded");
        return refund;
    }

    /** @param orders how many refunds go out again */
    record SentAgain(UUID paymentId, int orders, long amount, String currency) {
    }

    /** The last order of a refund that has failed so often that nobody sends it any more. The rider has seen "refunded", and has no money. */
    private static final String GIVEN_UP = """
            FROM payment_orders o WHERE o.kind <> 'CHARGE' AND o.status = 'FAILED'
                AND NOT EXISTS (SELECT 1 FROM payment_orders l WHERE l.payment_id = o.payment_id
                    AND coalesce(l.refund_of, l.order_id) = coalesce(o.refund_of, o.order_id) AND (l.status IN ('OPEN', 'SUCCEEDED') OR l.order_id > o.order_id))""";

    /** How many of them there are: an alert watches this. */
    long refundsGivenUp() {
        return jdbc.sql("SELECT count(*) " + GIVEN_UP).query(Long.class).single();
    }

    /** What the rider of this payment still waits for because of that. */
    long refundGivenUp(UUID paymentId) {
        return jdbc.sql("SELECT coalesce(sum(o.amount), 0) " + GIVEN_UP + " AND o.payment_id = :id").param("id", paymentId).query(Long.class).single();
    }

    /**
     * Sends those of this trip once more, after somebody has found out why the bank says no.
     *
     * @param alsoSave runs in the same transaction
     */
    SentAgain refundAgain(UUID tripId, Consumer<SentAgain> alsoSave) {
        SentAgain again = transaction.execute(status -> {
            Payment payment = lock(tripId).orElseThrow(Payments::notFound);
            List<PaymentOrder> last = jdbc.sql("SELECT " + PaymentOrder.COLUMNS + " " + GIVEN_UP + " AND o.payment_id = :id ORDER BY o.order_id")
                    .param("id", payment.paymentId()).query(PaymentOrder.class).list();
            if (last.isEmpty()) {
                throw new ApiException(HttpStatus.CONFLICT, "NO_FAILED_REFUND", "No refund of this trip has to be sent again");
            }
            last.forEach(o -> order(tripId, payment.paymentId(), PaymentOrder.Kind.RETURN, o.chargeId(), o.refundOf() == null ? o.orderId() : o.refundOf(),
                    o.amount(), o.currency(), Duration.ZERO));
            SentAgain s = new SentAgain(payment.paymentId(), last.size(), last.stream().mapToLong(PaymentOrder::amount).sum(), payment.currency());
            alsoSave.accept(s);
            return s;
        });
        log.atInfo().addKeyValue("trip_id", tripId).addKeyValue("payment_id", again.paymentId()).addKeyValue("orders", again.orders()).log("refund_sent_again");
        return again;
    }

    // --- What they share --------------------------------------------------------------------------------------

    private Optional<Payment> lock(UUID tripId) {
        return jdbc.sql("SELECT " + Payment.COLUMNS + " FROM payments WHERE trip_id = :trip FOR UPDATE")
                .param("trip", tripId).query(Payment.class).optional();
    }

    Optional<Payment> find(UUID tripId) {
        return jdbc.sql("SELECT " + Payment.COLUMNS + " FROM payments WHERE trip_id = :trip")
                .param("trip", tripId).query(Payment.class).optional();
    }

    /** For whoever holds the lock of the payment: two orders with the same number would have the same ID. */
    private UUID order(UUID tripId, UUID paymentId, PaymentOrder.Kind kind, UUID chargeId, UUID refundOf, long amount, String currency, Duration later) {
        int number = 1 + jdbc.sql("SELECT count(*) FROM payment_orders WHERE payment_id = :id").param("id", paymentId).query(Integer.class).single();
        UUID id = PaymentOrder.id(tripId, kind, number);
        jdbc.sql("""
                        INSERT INTO payment_orders (order_id, payment_id, kind, charge_id, refund_of, currency, amount, next_step_at, trace_parent)
                        VALUES (:id, :payment, :kind, :charge, :refundOf, :currency, :amount, now() + :later * interval '1 millisecond',
                                coalesce((SELECT o.trace_parent FROM payment_orders o WHERE o.payment_id = :payment ORDER BY o.order_id LIMIT 1), :here))""")
                .param("id", id).param("payment", paymentId).param("kind", kind.name()).param("charge", chargeId).param("refundOf", refundOf)
                .param("currency", currency).param("amount", amount).param("later", later.toMillis()).param("here", Tracing.here()).update();   // a second try belongs to the ride too
        return id;
    }

    private Counter changes(Payment.Status status) {
        return Counter.builder("payments.changes").description("Payments that reached a state")
                .tag("status", status.name().toLowerCase(Locale.ROOT)).register(meters);
    }

    private Counter answers(Result result) {
        return Counter.builder("payments.provider.answers").description("What became of the provider's answers and webhooks")
                .tag("result", result.name().toLowerCase(Locale.ROOT)).register(meters);
    }

    static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "There is no payment for this trip");
    }
}
