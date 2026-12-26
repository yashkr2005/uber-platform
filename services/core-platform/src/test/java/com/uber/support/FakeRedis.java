package com.uber.support;

import org.mockito.Mockito;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/** GET and SET in memory, for unit tests that need Redis to be slow, down or empty at the right moment. */
public final class FakeRedis {

    public enum Mode { WORKS, FORGETS, SLOW, DOWN }

    public final Map<String, String> values = new ConcurrentHashMap<>();
    public final Map<String, Duration> expiries = new ConcurrentHashMap<>();
    public volatile Mode mode = Mode.WORKS;

    @SuppressWarnings("unchecked")
    public StringRedisTemplate template() {
        ValueOperations<String, String> operations = Mockito.mock(ValueOperations.class, Mockito.withSettings().stubOnly());
        Mockito.when(operations.get(any())).thenAnswer(call -> {
            trouble();
            return mode == Mode.FORGETS ? null : values.get(call.<String>getArgument(0));
        });
        Mockito.doAnswer(call -> {
            trouble();
            values.put(call.getArgument(0), call.getArgument(1));
            expiries.put(call.getArgument(0), call.getArgument(2));
            return null;
        }).when(operations).set(anyString(), anyString(), any(Duration.class));
        StringRedisTemplate template = Mockito.mock(StringRedisTemplate.class, Mockito.withSettings().stubOnly());
        Mockito.when(template.opsForValue()).thenReturn(operations);
        return template;
    }

    private void trouble() throws InterruptedException {
        if (mode == Mode.SLOW) {
            Thread.sleep(500);
        }
        if (mode == Mode.SLOW || mode == Mode.DOWN) {
            throw new RedisConnectionFailureException("fake");
        }
    }
}
