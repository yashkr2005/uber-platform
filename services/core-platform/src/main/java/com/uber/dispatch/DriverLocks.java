package com.uber.dispatch;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Keeps a driver for one offer: {@code driver:lock:{BLR}:<driver id>} = offer ID.
 *
 * <p>The lock makes the search fast, not safe. Hundreds of trips look for the same
 * drivers at once, and a locked one is skipped without asking Postgres. That nobody
 * gets two offers or two trips is guaranteed by the unique columns of active_trips,
 * also when Redis restarts and forgets every lock.
 */
@Component
class DriverLocks {

    /**
     * Deletes the lock only if it is still ours. After it has expired it may belong to
     * another trip, and "GET, compare, DEL" from here would leave a gap in between.
     */
    private static final RedisScript<Long> RELEASE = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    DriverLocks(StringRedisTemplate redis) {
        this.redis = redis;
    }

    boolean take(String cityId, UUID driverId, UUID offerId, Duration time) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key(cityId, driverId), offerId.toString(), time));
    }

    void release(String cityId, UUID driverId, UUID offerId) {
        redis.execute(RELEASE, List.of(key(cityId, driverId)), offerId.toString());
    }

    private static String key(String cityId, UUID driverId) {
        return "driver:lock:{" + cityId + "}:" + driverId;
    }
}
