package com.uber.payment;

import com.uber.common.db.Sql;
import com.uber.common.resilience.CircuitBreakers;
import com.uber.common.tracing.Tracing;
import com.uber.payment.PaymentProvider.OrderState;
import com.uber.payment.PaymentProvider.Unavailable;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.sql.Types;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * Sends the open orders to the payment provider, and asks what became of them when no
 * webhook tells us.
 *
 * <p>An order is taken for a minute (next_step_at), the provider is called without an open
 * transaction, and the answer is saved. If the pod dies in between, or the call gets no
 * answer, the order comes again with the same ID, and the provider does it once. That is
 * the whole trick against charging twice: never a new ID before the old one has ended.
 *
 * <p>Several pods work at the same time: SKIP LOCKED gives each of them other orders. And each
 * pod has a few places for calls. Whoever has finished makes room for the next order at once,
 * so one call that hangs costs one place, not the time of all others.
 */
@Component
class PaymentOrders {

    private static final Logger log = LoggerFactory.getLogger(PaymentOrders.class);
    /** A pod that takes an order has so long to finish. Longer than its calls can take, with every one too slow. */
    private static final Duration OURS = Duration.ofMinutes(1);
    private static final Duration LONGEST_PAUSE = Duration.ofMinutes(15);

    private final JdbcClient jdbc;
    private final Payments payments;
    private final PaymentProvider provider;
    private final PaymentProperties.Provider config;
    private final CircuitBreaker breaker;
    private final Tracing tracing;
    private final MeterRegistry meters;
    private final Semaphore free;
    private final ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();
    private volatile double oldestSeconds;
    private volatile double refundsGivenUp;
    private volatile boolean failing;

    PaymentOrders(JdbcClient jdbc, Payments payments, PaymentProvider provider, PaymentProperties properties, Tracing tracing, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.provider = provider;
        this.config = properties.provider();
        this.breaker = CircuitBreakers.create("payment.provider", config.circuitBreaker(), e -> e instanceof Unavailable, meters);
        this.tracing = tracing;
        this.meters = meters;
        this.free = new Semaphore(config.parallel());
        Gauge.builder("payments.orders.oldest.seconds", this, o -> o.oldestSeconds)
                .description("How long the oldest order has been waiting for its end").baseUnit("seconds").register(meters);
        Gauge.builder("payments.refunds.given.up", this, o -> o.refundsGivenUp)
                .description("Refunds that failed so often that nobody sends them any more: the rider has no money").register(meters);
        for (String call : new String[]{"submit", "look"}) {   // all from the start: a graph shows 0, not a gap
            calls(call, "ok");
            calls(call, "failed");
        }
    }

    @Scheduled(fixedDelayString = "${uber.payments.provider.poll}")
    void run() {
        try {
            while (work() > 0 && breaker.getState() == CircuitBreaker.State.CLOSED) {
                // the next ones at once
            }
            failing = false;
        } catch (DataAccessException | TransactionException e) {
            if (!failing) {   // once per outage, not once a second
                failing = true;
                log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("payment_orders_failed_will_retry");
            }
        }
    }

    /**
     * No note of this class waits for the disk. If a crash loses one, the provider is asked once more about an order with
     * the same ID, which is the same order. What comes out of it, paid or not, is written by {@link Payments}, and waits.
     *
     * @return how many orders were taken
     */
    private int work() {
        // Asking for permission, not for the state: the breaker only goes from "open" to "trying again" when
        // somebody asks after its pause. Looking at the state would leave it open for ever.
        if (!breaker.tryAcquirePermission()) {
            return 0;
        }
        breaker.releasePermission();   // it was only a question, the calls ask for themselves
        // As many as can be called now, so that none waits while it is ours. After an outage only the few trial calls.
        int places = places();
        int limit = breaker.getState() == CircuitBreaker.State.CLOSED ? places : Math.min(places, config.circuitBreaker().permittedCallsInHalfOpenState());
        List<PaymentOrder> orders = List.of();
        try {
            orders = take(limit);
        } finally {
            free.release(places - orders.size());
        }
        orders.forEach(order -> calls.execute(() -> {
            try {
                tracing.step("payment order", order.traceParent(), null, () -> step(order));
            } finally {
                free.release();
            }
        }));
        return orders.size();
    }

    /** Waits for one, and takes all that are free. */
    private int places() {
        free.acquireUninterruptibly();   // not for long: every call has a limit
        return 1 + free.drainPermits();
    }

    private List<PaymentOrder> take(int limit) {
        return jdbc.sql("UPDATE payment_orders SET next_step_at = now() + :ours * interval '1 millisecond', tries = tries + 1"
                        + " WHERE order_id IN (SELECT order_id FROM payment_orders WHERE status = 'OPEN' AND next_step_at <= now()"
                        + " ORDER BY next_step_at LIMIT :limit FOR UPDATE SKIP LOCKED) AND " + Sql.WITHOUT_WAITING_FOR_THE_DISK
                        + " RETURNING " + PaymentOrder.COLUMNS)
                .param("ours", OURS.toMillis()).param("limit", limit).query(PaymentOrder.class).list();
    }

    /** The answers to calls that are on their way are still saved. */
    @PreDestroy
    void stop() {
        calls.close();
    }

    private void step(PaymentOrder order) {
        OrderState state = null;
        Duration next;
        try {
            state = ask(order);
            if (state == null) {
                return;   // it has ended
            }
            next = pause(order.tries(), config.answerWithin());
        } catch (Unavailable | CallNotPermittedException e) {
            next = pause(order.tries(), Duration.ofSeconds(2));
            log.atWarn().addKeyValue("order_id", order.orderId()).addKeyValue("tries", order.tries()).addKeyValue("why", e.getMessage())
                    .log("payment_provider_gave_no_answer");
        } catch (DataAccessException | TransactionException e) {
            return;   // Postgres is away: the order is due again in a minute
        } catch (RuntimeException e) {
            log.atError().setCause(e).addKeyValue("order_id", order.orderId()).log("payment_order_failed");
            return;
        }
        try {
            // The reference says that the provider knows the order: from now on we ask, and do not send it again.
            jdbc.sql("""
                            UPDATE payment_orders SET next_step_at = now() + :next * interval '1 millisecond',
                                provider_ref = coalesce(provider_ref, :ref), provider_created_at = coalesce(provider_created_at, to_timestamp(:created / 1000.0))
                            WHERE order_id = :id AND status = 'OPEN' AND\s""" + Sql.WITHOUT_WAITING_FOR_THE_DISK)
                    .param("next", next.toMillis()).param("ref", state == null ? null : state.reference(), Types.VARCHAR)
                    .param("created", state == null ? null : state.createdAt().toEpochMilli(), Types.BIGINT).param("id", order.orderId()).update();
        } catch (DataAccessException e) {
            // the same
        }
    }

    /** @return what the provider says, if the order is still open after it; else null */
    private OrderState ask(PaymentOrder order) {
        if (order.refundOf() != null && order.providerRef() == null && arrivedWithAnEarlierOne(order)) {
            return null;
        }
        OrderState state = order.providerRef() == null ? submit(order)
                : call("look", () -> provider.look(order.orderId()))
                // It had confirmed the order and does not know it any more. The same ID again is safe in any case.
                .orElseGet(() -> submit(order));
        if (state.status() == PaymentProvider.Status.PROCESSING && order.matches(state)) {
            payments.stillProcessing();
            return state;
        }
        return payments.settle(state) == Payments.Result.MISMATCH ? state : null;
    }

    /**
     * A refund was "failed" and is about to go out again, with a new ID. If the bank has changed its mind since and the news did
     * not reach us, the rider would get the money twice. So the provider is asked first about all that went before.
     */
    private boolean arrivedWithAnEarlierOne(PaymentOrder order) {
        for (UUID earlier : payments.failedBefore(order)) {
            OrderState now = call("look", () -> provider.look(earlier)).orElse(null);
            if (now != null && now.status() == PaymentProvider.Status.SUCCEEDED) {
                payments.settle(now);
            }
        }
        // This one may be there too: sent, and the answer was lost. Then it goes its way, and Payments notices that it went out twice.
        return payments.arrivedWithAnother(order) && call("look", () -> provider.look(order.orderId())).isEmpty() && payments.withdraw(order);
    }

    private OrderState submit(PaymentOrder order) {
        return call("submit", () -> provider.submit(order.request()));
    }

    /** Twice as long after each try: a provider that is down for an hour must not come back to a storm. */
    private static Duration pause(int tries, Duration first) {
        Duration pause = first.multipliedBy(1L << Math.clamp(tries - 1, 0, 20));
        return pause.compareTo(LONGEST_PAUSE) < 0 ? pause : LONGEST_PAUSE;
    }

    private <T> T call(String name, java.util.function.Supplier<T> work) {
        long started = System.nanoTime();
        String result = "failed";
        try {
            // Its ID is not sent along: the provider is another company.
            T answer = tracing.step("payment provider " + name, Tracing.here(), null, () -> breaker.executeSupplier(work));
            result = "ok";
            return answer;
        } finally {
            calls(name, result).record(Duration.ofNanos(System.nanoTime() - started));
        }
    }

    private Timer calls(String call, String result) {
        return Timer.builder("payments.provider.calls").description("Calls to the payment provider")
                .tag("call", call).tag("result", result)
                .serviceLevelObjectives(Duration.ofMillis(100), Duration.ofMillis(300), Duration.ofSeconds(1), Duration.ofSeconds(3))
                .register(meters);
    }

    /** Money that nobody knows the whereabouts of: an alert watches this. An order that is not to start yet does not count. */
    @Scheduled(fixedDelay = 15_000, initialDelay = 5_000)
    void measure() {
        try {
            oldestSeconds = jdbc.sql("SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0) FROM payment_orders"
                            + " WHERE status = 'OPEN' AND (tries > 0 OR next_step_at <= now())")
                    .query(Double.class).single();
            refundsGivenUp = payments.refundsGivenUp();
        } catch (DataAccessException | TransactionException e) {
            // the last number stays; the database has its own alerts
        }
    }
}
