package com.uber.common.redis;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Redis access with a circuit breaker (see GuardedStringRedisTemplate).
 * Defining the StringRedisTemplate bean here makes Spring Boot skip its own.
 */
@Configuration
@EnableConfigurationProperties(RedisConfig.BreakerProperties.class)
public class RedisConfig {

    private static final Logger log = LoggerFactory.getLogger(RedisConfig.class);

    /** Settings under {@code uber.redis.circuit-breaker} (application.yml). */
    @ConfigurationProperties("uber.redis.circuit-breaker")
    @Validated
    public record BreakerProperties(
            /* Open when this % of the recent calls failed ... */
            @Min(1) @Max(100) int failureRateThreshold,
            /* ... counting the last N calls ... */
            @Positive int slidingWindowSize,
            /* ... once at least this many were made. */
            @Positive int minimumNumberOfCalls,
            /* How long calls fail at once before trial calls are allowed. */
            @NotNull Duration waitInOpenState,
            /* Trial calls; if they work, the breaker closes. */
            @Positive int permittedCallsInHalfOpenState) {
    }

    @Bean
    CircuitBreaker redisCircuitBreaker(BreakerProperties properties, MeterRegistry meters) {
        CircuitBreaker breaker = CircuitBreaker.of("redis", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(properties.slidingWindowSize())
                .minimumNumberOfCalls(properties.minimumNumberOfCalls())
                .failureRateThreshold(properties.failureRateThreshold())
                .waitDurationInOpenState(properties.waitInOpenState())
                .permittedNumberOfCallsInHalfOpenState(properties.permittedCallsInHalfOpenState())
                // Outage signals only: refused or lost connection, or no answer in time.
                // A Redis that answers with an error (a bad script, a wrong type) is up.
                .recordException(e -> e instanceof RedisConnectionFailureException || e instanceof QueryTimeoutException)
                .build());
        breaker.getEventPublisher().onStateTransition(event -> {
            CircuitBreaker.State to = event.getStateTransition().getToState();
            var line = to == CircuitBreaker.State.OPEN ? log.atWarn() : log.atInfo();
            line.addKeyValue("from", event.getStateTransition().getFromState())
                    .addKeyValue("to", to)
                    .log("redis_circuit_breaker_state_changed");
        });
        // 0 closed, 1 open, 2 half-open: alert when it is not 0 for long.
        Gauge.builder("redis.circuit.state", breaker, b -> switch (b.getState()) {
                    case CLOSED -> 0;
                    case OPEN, FORCED_OPEN -> 1;
                    default -> 2;
                })
                .description("Redis circuit breaker: 0 closed, 1 open, 2 half-open")
                .register(meters);
        return breaker;
    }

    @Bean
    StringRedisTemplate stringRedisTemplate(RedisConnectionFactory connectionFactory, CircuitBreaker redisCircuitBreaker) {
        return new GuardedStringRedisTemplate(connectionFactory, redisCircuitBreaker);
    }
}
