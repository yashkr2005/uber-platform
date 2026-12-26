package com.uber.common.redis;

import com.uber.common.resilience.CircuitBreakers;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.validation.annotation.Validated;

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
                e -> e instanceof RedisConnectionFailureException || e instanceof QueryTimeoutException, meters);
    }

    @Bean
    StringRedisTemplate stringRedisTemplate(RedisConnectionFactory connectionFactory, CircuitBreaker redisCircuitBreaker) {
        return new GuardedStringRedisTemplate(connectionFactory, redisCircuitBreaker);
    }
}
