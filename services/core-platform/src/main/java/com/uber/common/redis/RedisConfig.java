package com.uber.common.redis;

import com.uber.common.resilience.CircuitBreakers;
import com.uber.common.resilience.Outages;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.lettuce.core.resource.Delay;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.autoconfigure.ClientResourcesBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Redis access with a circuit breaker (see GuardedStringRedisTemplate).
 * Defining the StringRedisTemplate bean here makes Spring Boot skip its own.
 */
@Configuration
@EnableConfigurationProperties(RedisConfig.RedisProperties.class)
public class RedisConfig {

    /** Settings under {@code uber.redis} (application.yml). */
    @ConfigurationProperties("uber.redis")
    @Validated
    public record RedisProperties(@Valid @NotNull CircuitBreakers.Settings circuitBreaker) {
    }

    @Bean
    CircuitBreaker redisCircuitBreaker(RedisProperties properties, MeterRegistry meters) {
        // Outage signals only: refused or lost connection, or no answer in time.
        // A Redis that answers with an error (a bad script, a wrong type) is up.
        return CircuitBreakers.create("redis", properties.circuitBreaker(),
                e -> e instanceof RedisConnectionFailureException || e instanceof QueryTimeoutException || Outages.isConnectionLost(e), meters);
    }

    /**
     * How long the client waits after each connection that failed: more each time, but never over a second. By itself it
     * goes up to 30 s, so after an outage of half a minute this pod would be without Redis for another half. A random
     * part keeps many pods from coming at the same moment.
     */
    @Bean
    ClientResourcesBuilderCustomizer reconnectSoon() {
        return resources -> resources.reconnectDelay(Delay.equalJitter(Duration.ZERO, Duration.ofSeconds(1), 1, TimeUnit.MILLISECONDS));
    }

    @Bean
    StringRedisTemplate stringRedisTemplate(RedisConnectionFactory connectionFactory, CircuitBreaker redisCircuitBreaker) {
        // A connection can be dead without either side knowing it: the host behind it vanished, or a firewall forgot it. All
        // commands share that one, and each would wait for its timeout until the system gives it up, many minutes later. So when
        // most calls have failed, the trial calls get a new connection.
        if (connectionFactory instanceof LettuceConnectionFactory lettuce) {
            redisCircuitBreaker.getEventPublisher().onStateTransition(change -> {
                if (change.getStateTransition().getToState() == CircuitBreaker.State.OPEN) {
                    Thread.ofVirtual().name("redis-reset").start(lettuce::resetConnection);
                }
            });
        }
        return new GuardedStringRedisTemplate(connectionFactory, redisCircuitBreaker);
    }
}
