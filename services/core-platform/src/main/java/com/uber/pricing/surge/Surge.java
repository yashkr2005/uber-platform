package com.uber.pricing.surge;

import com.uber.pricing.PricingProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * The surge at one place, from this pod's memory. A copy of the whole city comes
 * from Redis every 5 seconds in the background, so no price ever waits for it,
 * and a stadium full of people costs Redis nothing.
 *
 * <p>Older than 2 minutes, or missing, means no surge: when in doubt, the rider
 * pays the normal price.
 */
@Component
public class Surge {

    static final Duration USABLE = Duration.ofMinutes(2);

    private final PricingProperties properties;
    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final Map<String, SurgeMap> cities = new ConcurrentHashMap<>();

    public Surge(PricingProperties properties, StringRedisTemplate redis, JsonMapper json, MeterRegistry meters) {
        this.properties = properties;
        this.redis = redis;
        this.json = json;
        properties.cities().keySet().forEach(city -> {
            Gauge.builder("surge.active", () -> active(city) ? 1 : 0).tag("city", city)
                    .description("1: surge is calculated; 0: its data is missing or old, every price is normal").register(meters);
            Gauge.builder("surge.hexagons", () -> percents(city).size()).tag("city", city)
                    .description("Hexagons above the normal price").register(meters);
            Gauge.builder("surge.max", () -> percents(city).values().stream().mapToInt(p -> p).max().orElse(100) / 100.0).tag("city", city)
                    .description("The highest surge in the city; 1 = normal price").register(meters);
        });
    }

    /** 100 = normal price, 140 = 1.4x. */
    public int percentAt(String cityId, String cell) {
        return percents(cityId).getOrDefault(cell, 100);
    }

    private Map<String, Integer> percents(String cityId) {
        SurgeMap map = cities.get(cityId);
        return usable(map, System.currentTimeMillis()) ? map.percents() : Map.of();
    }

    private boolean active(String cityId) {
        SurgeMap map = cities.get(cityId);
        return usable(map, System.currentTimeMillis()) && map.known();
    }

    @Scheduled(fixedDelay = 5, timeUnit = TimeUnit.SECONDS)
    void refresh() {
        for (String cityId : properties.cities().keySet()) {
            try {
                SurgeMap map = parse(redis.opsForValue().get(key(cityId)), json);
                if (map != null) {
                    cities.put(cityId, map);
                }
            } catch (DataAccessException e) {
                // Keep the copy; it expires by itself. The breaker has logged the outage.
            }
        }
    }

    static String key(String cityId) {
        return "surge:{" + cityId + "}";
    }

    static SurgeMap parse(String value, JsonMapper json) {
        try {
            SurgeMap map = value == null ? null : json.readValue(value, SurgeMap.class);
            return map == null || map.percents() == null ? null : map;
        } catch (JacksonException e) {
            return null;
        }
    }

    static boolean usable(SurgeMap map, long nowMs) {
        return map != null && nowMs - map.atMs() < USABLE.toMillis();
    }
}
