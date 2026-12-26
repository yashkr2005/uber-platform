package com.uber.routing;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.uber.routing.Routes.Lookup;
import com.uber.routing.Routes.Result;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Remembers OSRM's answers: a few seconds in this pod's memory, a few minutes in
 * Redis for all pods.
 *
 * <p><b>One question at a time per route.</b> When a match ends, thousands of
 * phones ask for the same trip in the same second. The first request asks OSRM,
 * the others wait for its answer. That is per pod: ten pods ask at most ten
 * times. A lock in Redis would bring that down to one, but costs every request
 * more than the 5 ms OSRM needs.
 *
 * <p><b>Expiry times are spread</b> by 15%, so entries written together do not
 * all have to be asked for again together.
 *
 * <p><b>Estimates are never kept:</b> the next request asks the map again. And
 * without Redis everything works, only with more questions to OSRM.
 *
 * <p>Redis keys: {@code route:129716,775946;131989,777066} (degrees x 10,000) =
 * {@code "34416 2207"} (meters, seconds) or {@code "none"}. No rider is in it.
 */
final class RouteCache {

    private static final Pattern VALUE = Pattern.compile("(\\d{1,8}) (\\d{1,7})");
    private static final String NONE = "none";
    private static final Executor VIRTUAL = task -> Thread.ofVirtual().name("route-cache").start(task);

    private final RoutingProperties.Cache config;
    private final StringRedisTemplate redis;
    private final AsyncCache<String, Lookup> memory;
    private final Counter fromMemory;
    private final Counter waited;
    private final Counter fromRedis;
    private final Counter missed;

    RouteCache(RoutingProperties.Cache config, StringRedisTemplate redis, MeterRegistry meters) {
        this.config = config;
        this.redis = redis;
        this.memory = Caffeine.newBuilder().expireAfterWrite(config.memory()).maximumSize(config.memoryEntries()).buildAsync();
        this.fromMemory = counter(meters, "memory");
        this.waited = counter(meters, "waited");
        this.fromRedis = counter(meters, "redis");
        this.missed = counter(meters, "miss");
    }

    private static Counter counter(MeterRegistry meters, String result) {
        return Counter.builder("route.cache").tag("result", result)
                .description("Routes by where the answer came from; waited: another request was already asking").register(meters);
    }

    Lookup get(GeoPoint from, GeoPoint to, Supplier<Lookup> osrm) {
        String key = "route:" + e4(from.lat()) + ',' + e4(from.lng()) + ';' + e4(to.lat()) + ',' + e4(to.lng());
        CompletableFuture<Lookup> mine = new CompletableFuture<>();
        CompletableFuture<Lookup> first = memory.asMap().putIfAbsent(key, mine);
        if (first != null) {
            (first.isDone() ? fromMemory : waited).increment();
            return await(first);
        }
        try {
            Lookup found = read(key);
            if (found == null) {
                missed.increment();
                found = osrm.get();
                if (found.sure()) {
                    write(key, found);
                }
            } else {
                fromRedis.increment();
            }
            if (!found.sure()) {
                memory.asMap().remove(key, mine);
            }
            mine.complete(found);   // also answers everyone who waits
            return found;
        } catch (RuntimeException | Error e) {
            mine.completeExceptionally(e);   // Caffeine then forgets it by itself
            throw e;
        }
    }

    /** Never long: whoever asks has time limits for Redis and for OSRM. */
    private static Lookup await(CompletableFuture<Lookup> first) {
        try {
            return first.join();
        } catch (CompletionException e) {
            throw e.getCause() instanceof RuntimeException cause ? cause : e;
        }
    }

    private Lookup read(String key) {
        CompletableFuture<String> answer = CompletableFuture.supplyAsync(() -> redis.opsForValue().get(key), VIRTUAL);
        try {
            return parse(answer.get(config.redisWait().toNanos(), TimeUnit.NANOSECONDS));
        } catch (TimeoutException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof DataAccessException) {
                return null;   // Redis is down: ask OSRM
            }
            throw new IllegalStateException(e.getCause());
        }
    }

    private static Lookup parse(String value) {
        if (NONE.equals(value)) {
            return new Lookup(Result.NO_ROUTE, null);
        }
        Matcher m = value == null ? null : VALUE.matcher(value);
        return m == null || !m.matches() ? null
                : new Lookup(Result.ROAD, new Route(Long.parseLong(m.group(1)), Long.parseLong(m.group(2)), false));
    }

    /** In the background: the rider does not wait for it. */
    private void write(String key, Lookup found) {
        String value = found.result() == Result.NO_ROUTE ? NONE : found.route().distanceMeters() + " " + found.route().durationSeconds();
        Duration ttl = Duration.ofMillis((long) (config.redis().toMillis() * ThreadLocalRandom.current().nextDouble(0.85, 1)));
        VIRTUAL.execute(() -> {
            try {
                redis.opsForValue().set(key, value, ttl);
            } catch (DataAccessException e) {
                // only a cache
            }
        });
    }

    private static long e4(double degrees) {
        return Math.round(degrees * 1e4);
    }
}
