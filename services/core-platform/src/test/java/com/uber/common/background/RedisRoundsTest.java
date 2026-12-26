package com.uber.common.background;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class RedisRoundsTest {

    /** What Redis remembers. */
    Set<String> notes = new HashSet<>();
    boolean down;
    AtomicInteger done = new AtomicInteger();
    RedisRounds rounds;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(call -> {
            if (down) {
                throw new RedisConnectionFailureException("away");
            }
            return notes.add(call.getArgument(0));
        });
        when(redis.delete(anyString())).thenAnswer(call -> notes.remove(call.<String>getArgument(0)));
        rounds = new RedisRounds(redis);
    }

    private void run() {
        rounds.run("job", Duration.ofMinutes(1), () -> done.incrementAndGet() > 0);
    }

    @Test
    void onceAndAgainWhenRedisHasForgotten() {
        run();
        run();
        assertThat(done).hasValue(1);
        notes.clear();
        run();
        assertThat(done).hasValue(2);
    }

    @Test
    void workThatIsNotFinishedIsTriedAgain() {
        rounds.run("job", Duration.ofMinutes(1), () -> false);
        assertThat(notes).isEmpty();
        rounds.run("job", Duration.ofMinutes(1), () -> {
            throw new QueryTimeoutException("Postgres is away");
        });
        assertThat(notes).isEmpty();
        run();
        assertThat(done).hasValue(1);
    }

    @Test
    void anOutageIsReportedOnce(CapturedOutput log) {
        down = true;
        run();
        run();
        assertThat(log.getOut().split("redis_round_failed_will_retry", -1)).hasSize(2);
        down = false;
        run();
        assertThat(done).hasValue(1);
        down = true;
        run();
        assertThat(log.getOut().split("redis_round_failed_will_retry", -1)).as("the next outage").hasSize(3);
    }
}
