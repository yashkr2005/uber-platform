package com.uber.pricing.surge;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Who was where in the last minutes, for all pods, in Redis:
 * <pre>
 *   surge:{BLR}:drivers:29970432 = hash: driver ID -> hexagon     (29970432 = Unix time in minutes)
 *   surge:{BLR}:riders:29970432  = hash: rider ID  -> hexagon of the pickup they asked a price for
 * </pre>
 * One hash per minute. It makes three things true without any extra work:
 * <ul>
 *   <li>everybody counts once, in the last hexagon they were seen in, however
 *       often they ask or drive around;</li>
 *   <li>writing something twice changes nothing, so Kafka may deliver twice;</li>
 *   <li>what is old is simply not read, also when it arrives late.</li>
 * </ul>
 * It is a movement profile of a few minutes, so it is deleted after ten.
 */
@Component
public class Sightings {

    enum Who { DRIVERS, RIDERS }

    static final Duration KEPT = Duration.ofMinutes(10);

    private final StringRedisTemplate redis;

    public Sightings(StringRedisTemplate redis) {
        this.redis = redis;
    }

    static long minute(long epochMs) {
        return Math.floorDiv(epochMs, 60_000L);
    }

    void add(Who who, String cityId, long minute, Map<String, String> cellById) {
        String key = key(who, cityId, minute);
        redis.opsForHash().putAll(key, cellById);
        redis.expire(key, KEPT);
    }

    /** The last known hexagon of everybody seen in the last {@code minutes} minutes, the current one included. */
    Map<String, String> latest(Who who, String cityId, long currentMinute, int minutes) {
        Map<String, String> cells = new HashMap<>();
        for (long m = currentMinute - minutes + 1; m <= currentMinute; m++) {   // oldest first: newer ones overwrite
            cells.putAll(redis.<String, String>opsForHash().entries(key(who, cityId, m)));
        }
        return cells;
    }

    private static String key(Who who, String cityId, long minute) {
        return "surge:{" + cityId + "}:" + who.name().toLowerCase(java.util.Locale.ROOT) + ':' + minute;
    }
}
