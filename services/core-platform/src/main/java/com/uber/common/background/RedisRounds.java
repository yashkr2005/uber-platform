package com.uber.common.background;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * For jobs that copy something from Postgres to Redis now and then, on one pod at a time.
 *
 * <p>The note "done for the next minute" is kept in Redis itself. When Redis restarts, it
 * forgets the note together with the copy. So a job that asks every two seconds usually
 * has nothing to do, and repairs everything two seconds after Redis is back. With a plain
 * timer, a restart of Redis left a whole city without drivers for up to a minute.
 */
@Component
public class RedisRounds {

    private static final Logger log = LoggerFactory.getLogger(RedisRounds.class);

    private final StringRedisTemplate redis;
    private final Set<String> failing = ConcurrentHashMap.newKeySet();

    public RedisRounds(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * Never fails because Postgres or Redis is away: the next call tries again.
     *
     * @param note  key of the note in Redis
     * @param every so often the work is done while all is well
     * @param work  returns false when it could not be finished
     */
    public void run(String note, Duration every, BooleanSupplier work) {
        try {
            if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(note, "1", every))) {
                boolean done = false;
                try {
                    done = work.getAsBoolean();
                } finally {
                    if (!done) {
                        redis.delete(note);
                    }
                }
            }
            failing.remove(note);
        } catch (DataAccessException | TransactionException e) {
            if (failing.add(note)) {   // once per outage, not every two seconds
                log.atWarn().addKeyValue("job", note).addKeyValue("error", e.getClass().getSimpleName()).log("redis_round_failed_will_retry");
            }
        }
    }
}
