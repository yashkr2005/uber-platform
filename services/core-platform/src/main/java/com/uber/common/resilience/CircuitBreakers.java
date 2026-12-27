package com.uber.common.resilience;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.hibernate.validator.constraints.time.DurationMin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.function.Predicate;

/**
 * One circuit breaker per dependency (Redis, OSRM), all built the same way.
 *
 * <p>When most recent calls to a dependency failed, the breaker "opens": calls
 * fail at once for a while, instead of each waiting for its timeout, and the
 * fallback answers. Then a few trial calls go through; if they work, it closes.
 *
 * <p>"Most recent" means the last few seconds, not the last few calls: with a thousand calls
 * a second, ten calls are ten milliseconds. One pause of our own program (half a second, for
 * whatever reason) made ten calls in a row fail, and Redis was left alone for five seconds
 * although nothing was wrong with it.
 *
 * <p>Only the change of state is logged, never every failed call: in an outage
 * that would be thousands of lines a second. The gauge
 * {@code <name>.circuit.state} shows it to Prometheus.
 */
public final class CircuitBreakers {

    private static final Logger log = LoggerFactory.getLogger(CircuitBreakers.class);

    private CircuitBreakers() {
    }

    /** Settings of one breaker (application.yml). */
    public record Settings(
            /* Open when this % of the recent calls failed ... */
            @Min(1) @Max(100) int failureRateThreshold,
            /* ... counting the calls of the last seconds ... */
            @NotNull @DurationMin(seconds = 1) Duration slidingWindow,
            /* ... once at least this many were made. */
            @Positive int minimumNumberOfCalls,
            /* How long calls fail at once before trial calls are allowed. */
            @NotNull Duration waitInOpenState,
            /* Trial calls; if they work, the breaker closes. */
            @Positive int permittedCallsInHalfOpenState) {
    }

    /** @param outage which errors mean "the dependency is down"; all others are no failure of it */
    public static CircuitBreaker create(String name, Settings settings, Predicate<Throwable> outage, MeterRegistry meters) {
        CircuitBreaker breaker = CircuitBreaker.of(name, CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.TIME_BASED)
                .slidingWindowSize((int) settings.slidingWindow().toSeconds())
                .minimumNumberOfCalls(settings.minimumNumberOfCalls())
                .failureRateThreshold(settings.failureRateThreshold())
                .waitDurationInOpenState(settings.waitInOpenState())
                .permittedNumberOfCallsInHalfOpenState(settings.permittedCallsInHalfOpenState())
                .recordException(outage)
                .build());
        breaker.getEventPublisher().onStateTransition(event -> {
            CircuitBreaker.State to = event.getStateTransition().getToState();
            var line = to == CircuitBreaker.State.OPEN ? log.atWarn() : log.atInfo();
            line.addKeyValue("from", event.getStateTransition().getFromState())
                    .addKeyValue("to", to)
                    .log(name + "_circuit_breaker_state_changed");
        });
        // 0 closed, 1 open, 2 half-open: alert when it is not 0 for long.
        Gauge.builder(name + ".circuit.state", breaker, b -> switch (b.getState()) {
                    case CLOSED -> 0;
                    case OPEN, FORCED_OPEN -> 1;
                    default -> 2;
                })
                .description("Circuit breaker " + name + ": 0 closed, 1 open, 2 half-open")
                .register(meters);
        return breaker;
    }
}
