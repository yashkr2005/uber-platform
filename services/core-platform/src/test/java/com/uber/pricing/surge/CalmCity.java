package com.uber.pricing.surge;

import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/** For tests that need normal prices: others may have booked hundreds of rides at the same corner a moment ago. */
public final class CalmCity {

    private CalmCity() {
    }

    public static void everythingAtTheNormalPrice(StringRedisTemplate redis, Surge surge) {
        redis.opsForValue().set("surge:{BLR}:round", "the test", Duration.ofMinutes(1));   // nobody calculates meanwhile
        redis.opsForValue().set(Surge.key("BLR"), "{\"atMs\":0,\"known\":true,\"percents\":{}}");
        surge.refresh();
    }
}
