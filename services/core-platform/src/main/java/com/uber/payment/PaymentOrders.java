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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sends the open orders to the payment provider, and asks what became of them when no
 * webhook tells us.
 *
 * <p>An order is taken for a minute (next_step_at), the provider is called without an open
 * transaction, and the answer is saved. If the pod dies in between, or the call gets no
 * answer, the order comes again with the same ID, and the provider does it once. That is
 * the whole trick against charging twice: never a new ID before the old one has ended.
 *
 * <p>Several pods work at the same time: SKIP LOCKED gives each of them other orders.
 */
@Component
class PaymentOrders {

    private static final Logger log = LoggerFactory.getLogger(PaymentOrders.class);
    /** A pod that takes an order has so long to finish. Longer than a batch can take, with every call too slow. */
    private static final Duration OURS = Duration.ofMinutes(1);
    private static final Duration LONGEST_PAUSE = Duration.ofMinutes(15);

    private final JdbcClient jdbc;
    private final Payments payments;
    private final PaymentProvider provider;
    private final PaymentProperties.Provider config;
    private final CircuitBreaker breaker;
    private final Tracing tracing;
    private final MeterRegistry meters;
    private volatile double oldestSeconds;
    private volatile boolean failing;

    PaymentOrders(JdbcClient jdbc, Payments payments, PaymentProvider provider, PaymentProperties properties, Tracing tracing, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.provider = provider;
        this.config = properties.provider();
        this.breaker = CircuitBreakers.create("payment.provider", config.circuitBreaker(), e -> e instanceof Unavailable, meters);
        this.tracing = tracing;
        this.meters = meters;
        Gauge.builder("payments.orders.oldest.seconds", this, o -> o.oldestSeconds)
                .description("How long the oldest order has been waiting for its end").baseUnit("seconds").register(meters);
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
        // As many as can be called at once, so that none waits longer than it is ours. After an outage only the few trial calls.
        int limit = breaker.getState() == CircuitBreaker.State.CLOSED ? config.parallel()
                : Math.min(config.parallel(), config.circuitBreaker().permittedCallsInHalfOpenState());
        List<PaymentOrder> orders = jdbc.sql("UPDATE payment_orders SET next_step_at = now() + :ours * interval '1 millisecond', tries = tries + 1"
                        + " WHERE order_id IN (SELECT order_id FROM payment_orders WHERE status = 'OPEN' AND next_step_at <= now()"
                        + " ORDER BY next_step_at LIMIT :limit FOR UPDATE SKIP LOCKED) AND " + Sql.WITHOUT_WAITING_FOR_THE_DISK
                        + " RETURNING " + PaymentOrder.COLUMNS)
                .param("ours", OURS.toMillis()).param("limit", limit).query(PaymentOrder.class).list();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            orders.forEach(order -> pool.submit(() -> tracing.step("payment order", order.traceParent(), null, () -> step(order))));
        }   // waits for all
        return orders.size();
    }

    private void step(PaymentOrder order) {
        Duration next;
        try {
            next = ask(order);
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
            jdbc.sql("UPDATE payment_orders SET next_step_at = now() + :next * interval '1 millisecond' WHERE order_id = :id AND status = 'OPEN' AND "
                            + Sql.WITHOUT_WAITING_FOR_THE_DISK)
                    .param("next", next.toMillis()).param("id", order.orderId()).update();
        } catch (DataAccessException e) {
            // the same
        }
    }

    /** @return when to look at the order again, if it is still open then */
    private Duration ask(PaymentOrder order) {
        OrderState state = order.providerRef() == null ? submit(order)
                : call("look", () -> provider.look(order.orderId()))
                // It had confirmed the order and does not know it any more. The same ID again is safe in any case.
                .orElseGet(() -> submit(order));
        if (payments.settle(state) == Payments.Result.PROCESSING && order.providerRef() == null) {
            jdbc.sql("""
                            UPDATE payment_orders SET provider_ref = :ref, provider_created_at = to_timestamp(:created / 1000.0)
                            WHERE order_id = :id AND status = 'OPEN' AND\s""" + Sql.WITHOUT_WAITING_FOR_THE_DISK)
                    .param("ref", state.reference()).param("created", state.createdAt().toEpochMilli()).param("id", order.orderId()).update();
        }
        return pause(order.tries(), config.answerWithin());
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
        } catch (DataAccessException | TransactionException e) {
            // the last number stays; the database has its own alerts
        }
    }
}
