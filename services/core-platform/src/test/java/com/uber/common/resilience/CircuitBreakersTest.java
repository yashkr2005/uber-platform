package com.uber.common.resilience;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.State;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class CircuitBreakersTest {

    private final CircuitBreaker breaker = CircuitBreakers.create("test",
            new CircuitBreakers.Settings(50, Duration.ofSeconds(5), 5, Duration.ofSeconds(5), 3), e -> true, new SimpleMeterRegistry());

    private void calls(int many, boolean good) {
        for (int i = 0; i < many; i++) {
            if (good) {
                breaker.onSuccess(1, TimeUnit.MILLISECONDS);
            } else {
                breaker.onError(500, TimeUnit.MILLISECONDS, new RuntimeException("no answer in time"));
            }
        }
    }

    /** Our own program stood still for half a second, and all calls that were on their way came too late. */
    @Test
    void oneHiccupInABusySecondIsNoOutage() {
        calls(1000, true);
        calls(50, false);
        calls(100, true);
        assertThat(breaker.getState()).isEqualTo(State.CLOSED);
    }

    @Test
    void whenMostCallsFailItOpens() {
        calls(100, true);
        calls(99, false);
        assertThat(breaker.getState()).isEqualTo(State.CLOSED);
        calls(1, false);
        assertThat(breaker.getState()).as("half of them").isEqualTo(State.OPEN);
    }

    @Test
    void withFewCallsItOpensToo() {
        calls(4, false);
        assertThat(breaker.getState()).as("four are not enough to judge").isEqualTo(State.CLOSED);
        calls(1, false);
        assertThat(breaker.getState()).isEqualTo(State.OPEN);
    }
}
