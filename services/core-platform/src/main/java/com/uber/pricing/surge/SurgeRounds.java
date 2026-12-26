package com.uber.pricing.surge;

import com.uber.pricing.PricingProperties;
import com.uber.pricing.surge.Sightings.Who;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Calculates the surge of every city, every 30 seconds, on one pod for all.
 *
 * <p><b>Riders:</b> everybody who asked for a price in the last 5 minutes.
 * <b>Drivers:</b> free in Postgres and seen in Kafka in the last 2 minutes. Both
 * are needed: Postgres knows who has a rider in the car, Kafka who is where.
 *
 * <p><b>When positions stop arriving</b> (Kafka or a gateway is down), it looks as
 * if all drivers had gone home, and prices would shoot up. So if fewer than 70%
 * of the free drivers were seen, supply is unknown and every price is normal.
 */
@Component
class SurgeRounds {

    private static final Logger log = LoggerFactory.getLogger(SurgeRounds.class);
    static final int RIDER_MINUTES = 5;
    static final int DRIVER_MINUTES = 2;
    private static final Duration ROUND = Duration.ofSeconds(30);

    private final PricingProperties properties;
    private final Sightings sightings;
    private final SurgeCalculator calculator;
    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final JsonMapper json;

    SurgeRounds(PricingProperties properties, Sightings sightings, SurgeCalculator calculator, JdbcClient jdbc,
                StringRedisTemplate redis, JsonMapper json) {
        this.properties = properties;
        this.sightings = sightings;
        this.calculator = calculator;
        this.jdbc = jdbc;
        this.redis = redis;
        this.json = json;
    }

    /** Every pod looks every 5 s; whoever finds the lock expired does the round. */
    @Scheduled(initialDelay = 5, fixedDelay = 5, timeUnit = TimeUnit.SECONDS)
    void runIfDue() {
        for (String cityId : properties.cities().keySet()) {
            try {
                if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("surge:{" + cityId + "}:round", "1", ROUND.minusSeconds(1)))) {
                    run(cityId, System.currentTimeMillis());
                }
            } catch (DataAccessException | TransactionException e) {
                // The last result gets old, and after 2 minutes every price is normal (see Surge).
                log.atWarn().addKeyValue("city", cityId).addKeyValue("error", e.getClass().getSimpleName()).log("surge_round_failed");
            }
        }
    }

    SurgeMap run(String cityId, long nowMs) {
        long minute = Sightings.minute(nowMs);
        List<String> free = jdbc.sql("SELECT driver_id::text FROM drivers WHERE city_id = :city AND current_status = 'AVAILABLE'")
                .param("city", cityId).query(String.class).list();
        Map<String, String> seen = sightings.latest(Who.DRIVERS, cityId, minute, DRIVER_MINUTES);
        List<String> driverCells = free.stream().map(seen::get).filter(Objects::nonNull).toList();
        boolean known = driverCells.size() * 100L >= free.size() * (long) properties.surge().minDriversSeenPercent();

        Map<String, Integer> percents = Map.of();
        if (known) {
            SurgeMap last = Surge.parse(redis.opsForValue().get(Surge.key(cityId)), json);
            percents = calculator.calculate(count(sightings.latest(Who.RIDERS, cityId, minute, RIDER_MINUTES).values()),
                    count(driverCells), Surge.usable(last, nowMs) ? last.percents() : Map.of());
        } else {
            log.atWarn().addKeyValue("city", cityId).addKeyValue("free_drivers", free.size())
                    .addKeyValue("seen", driverCells.size()).log("surge_supply_unknown");
        }
        SurgeMap result = new SurgeMap(nowMs, known, percents);
        redis.opsForValue().set(Surge.key(cityId), json.writeValueAsString(result), Sightings.KEPT);
        return result;
    }

    private static Map<String, Integer> count(Collection<String> cells) {
        Map<String, Integer> counts = new HashMap<>();
        cells.forEach(cell -> counts.merge(cell, 1, Integer::sum));
        return counts;
    }
}
