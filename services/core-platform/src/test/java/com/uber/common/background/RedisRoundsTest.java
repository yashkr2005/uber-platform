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
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class RedisRoundsTest {

    /** What Redis remembers. */
    Map<String, Duration> notes = new HashMap<>();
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
            return notes.putIfAbsent(call.getArgument(0), call.getArgument(2)) == null;
        });
        when(redis.delete(anyString())).thenAnswer(call -> {
            if (down) {
                throw new RedisConnectionFailureException("away");
            }
            return notes.remove(call.<String>getArgument(0)) != null;
        });
        when(redis.expire(anyString(), any(Duration.class))).thenAnswer(call ->
                notes.computeIfPresent(call.getArgument(0), (note, before) -> call.getArgument(1)) != null);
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
        assertThat(notes).containsEntry("job", Duration.ofMinutes(1));
        notes.clear();
        run();
        assertThat(done).hasValue(2);
    }

    /** It said "done for the next minute", and for that minute nobody was found who drives. */
    @Test
    void ifRedisGoesAwayInTheMiddleTheNoteIsSoonGone() {
        rounds.run("job", Duration.ofMinutes(1), () -> {
            down = true;
            throw new RedisConnectionFailureException("away");
        });
        assertThat(notes).as("it could not be deleted").containsEntry("job", RedisRounds.WORKING);
    }

    @Test
    void aRedisThatRestartsDuringTheWorkIsNotToldThatAllIsWell() {
        rounds.run("job", Duration.ofMinutes(1), () -> {
            notes.clear();
            return true;
        });
        assertThat(notes).isEmpty();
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
