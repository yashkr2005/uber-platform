package com.uber.common.redis;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.TimeUnit;

/**
 * The app's only StringRedisTemplate, with a circuit breaker around every call.
 *
 * <p>Without it, a stalled Redis costs every call its full 500 ms timeout: a
 * profile lookup makes three Redis calls (Bloom filter, cache read, cache
 * write), so it took 1.8 s during an outage, close to Envoy's 2.5 s limit.
 * Once most recent calls have failed, the breaker "opens": calls then fail
 * at once, without touching the network, and the existing fallbacks take over
 * immediately (profiles from Postgres; logins and refreshes a quick 503).
 * After a pause a few trial calls go through; if they work, it closes again.
 *
 * <p>Every template operation (commands, Lua scripts, pipelines) runs through
 * {@link #execute(RedisCallback, boolean, boolean)}, so overriding that one
 * method guards them all. An open breaker throws the same
 * RedisConnectionFailureException a dead Redis would, so callers need no
 * changes. Only outage signals count as failures (see RedisConfig): a Redis
 * that answers with an error is up.
 */
public class GuardedStringRedisTemplate extends StringRedisTemplate {

    private final CircuitBreaker breaker;

    public GuardedStringRedisTemplate(RedisConnectionFactory connectionFactory, CircuitBreaker breaker) {
        super(connectionFactory);
        this.breaker = breaker;
    }

    @Override
    public <T> T execute(RedisCallback<T> action, boolean exposeConnection, boolean pipeline) {
        if (!breaker.tryAcquirePermission()) {
            throw new RedisConnectionFailureException("Redis circuit breaker is open; not calling Redis");
        }
        long started = System.nanoTime();
        try {
            T result = super.execute(action, exposeConnection, pipeline);
            breaker.onSuccess(System.nanoTime() - started, TimeUnit.NANOSECONDS);
            return result;
        } catch (RuntimeException e) {
            // Counted as a failure only if it is an outage signal; ignored otherwise.
            breaker.onError(System.nanoTime() - started, TimeUnit.NANOSECONDS, e);
            throw e;
        }
    }
}
