package com.uber.driver;

import com.uber.common.background.RedisRounds;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Tells the location gateways which drivers are on duty.
 *
 * <pre>
 *   driver:online:{BLR}:&lt;driver id&gt; = vehicle tier while free, BUSY with a rider;
 *                                       gone 5 minutes after the last renewal
 * </pre>
 *
 * The gateway takes a position only while this key exists (internal/location in
 * location-gateway). A driver's token says no more than "this account is a
 * driver": it is also valid for somebody who has just signed up, was suspended a
 * minute ago or went home. None of them may appear on the map or get a ride.
 *
 * <p>PostgreSQL is the truth, the key a copy. Three things keep the copy right:
 * <ul>
 *   <li>{@link #sync} after every change. It writes the copy, then reads the
 *       truth again and repeats if that has changed meanwhile. So "online" and
 *       "suspended" at the same moment can arrive in any order, and the last
 *       state wins;</li>
 *   <li>{@link #renewAll} once a minute, and at once after Redis has lost its
 *       memory: rewrites the keys of everybody on duty, then reads the truth
 *       again and corrects whoever has changed meanwhile;</li>
 *   <li>the expiry: a key that could not be deleted is gone after 5 minutes.</li>
 * </ul>
 * The value is for the search for a driver (dispatch): it can skip everybody who
 * already has a rider without asking Postgres. The gateway only looks whether the
 * key exists.
 *
 * <p>The braces make the city the Redis Cluster hash tag, as in the gateway.
 */
@Component
public class DriverPresence {

    private static final Logger log = LoggerFactory.getLogger(DriverPresence.class);

    static final Duration TTL = Duration.ofMinutes(5);
    private static final String NOTE = "driver:presence:renewed";
    private static final int PAGE = 500;

    /**
     * Off duty: the key, the last position and the entry in the hexagon go, all in
     * one step. "driver:last" stays: going off and on again must not be a way
     * around the gateway's check for impossible moves.
     * KEYS: 1 driver:online, 2 driver:loc. ARGV: 1 prefix of the hexagon keys, 2 driver ID.
     */
    private static final RedisScript<Long> LEAVE = RedisScript.of("""
            local cell = redis.call('HGET', KEYS[2], 'h3')
            if cell then
              redis.call('ZREM', ARGV[1] .. cell, ARGV[2])
            end
            return redis.call('DEL', KEYS[1], KEYS[2])
            """, Long.class);

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final RedisRounds rounds;
    /** Starts at "now": a pod that has just started is not three minutes late. */
    private final AtomicLong lastRenewal = new AtomicLong(System.currentTimeMillis());

    public DriverPresence(JdbcClient jdbc, StringRedisTemplate redis, RedisRounds rounds, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.rounds = rounds;
        TimeGauge.builder("driver.presence.renewed", lastRenewal, TimeUnit.MILLISECONDS, AtomicLong::get)
                .description("When this pod last renewed the keys of all drivers on duty (Unix time)")
                .register(meters);
    }

    private record Duty(UUID driverId, String cityId, String vehicleTier, String currentStatus, long version) {
        boolean on() {
            return !currentStatus.equals("OFFLINE");
        }

        String value() {
            return currentStatus.equals("AVAILABLE") ? vehicleTier : "BUSY";
        }
    }

    /**
     * Makes the copy of one driver right. Never fails: the change itself is saved
     * already, and the next renewal, or the expiry, repairs what is missing.
     */
    public void sync(UUID driverId) {
        try {
            for (int i = 0; i < 5; i++) {
                Optional<Duty> before = read(driverId);
                if (before.isEmpty()) {
                    return;
                }
                write(before.get());
                if (read(driverId).filter(now -> now.version() == before.get().version()).isPresent()) {
                    return;
                }
            }
        } catch (DataAccessException e) {
            log.atWarn().addKeyValue("driver_id", driverId).addKeyValue("error", e.getClass().getSimpleName())
                    .log("driver_presence_not_written");
        }
    }

    @Scheduled(initialDelay = 5, fixedDelay = 2, timeUnit = TimeUnit.SECONDS)
    public void renewAll() {
        rounds.run(NOTE, Duration.ofMinutes(1), () -> {
            int renewed = renew();
            lastRenewal.set(System.currentTimeMillis());
            log.atDebug().addKeyValue("drivers", renewed).log("driver_presence_renewed");
            return true;
        });
    }

    int renew() {
        int renewed = 0;
        UUID after = new UUID(0, 0);
        for (List<Duty> page = onDuty(after, null); !page.isEmpty(); page = onDuty(after, null)) {
            List<Duty> drivers = page;
            redis.executePipelined((RedisCallback<Object>) connection -> {
                drivers.forEach(d -> connection.stringCommands().setEx(key(d).getBytes(StandardCharsets.UTF_8), TTL.toSeconds(),
                        d.value().getBytes(StandardCharsets.UTF_8)));
                return null;
            });
            // Whoever has changed since the page was read just got the old state back: on duty after going home, or
            // busy after the end of a ride, which would keep them out of every search until the next renewal.
            UUID last = drivers.getLast().driverId();
            Map<UUID, Long> now = onDuty(after, last).stream().collect(Collectors.toMap(Duty::driverId, Duty::version));
            drivers.stream().filter(d -> !Objects.equals(now.get(d.driverId()), d.version())).map(Duty::driverId).forEach(this::sync);
            renewed += drivers.size();
            after = last;
        }
        return renewed;
    }

    /** One page of the drivers on duty, in the order of their IDs (index idx_drivers_on_duty). */
    private List<Duty> onDuty(UUID after, UUID upTo) {
        return jdbc.sql("""
                        SELECT driver_id, city_id, vehicle_tier, current_status, version FROM drivers
                        WHERE current_status <> 'OFFLINE' AND driver_id > :after
                          AND (CAST(:upTo AS uuid) IS NULL OR driver_id <= :upTo)
                        ORDER BY driver_id LIMIT :page""")
                .param("after", after).param("upTo", upTo).param("page", PAGE).query(Duty.class).list();
    }

    private Optional<Duty> read(UUID driverId) {
        return jdbc.sql("SELECT driver_id, city_id, vehicle_tier, current_status, version FROM drivers WHERE driver_id = :id")
                .param("id", driverId).query(Duty.class).optional();
    }

    private void write(Duty d) {
        if (d.on()) {
            redis.opsForValue().set(key(d), d.value(), TTL);
        } else {
            redis.execute(LEAVE, List.of(key(d), "driver:loc:{" + d.cityId() + "}:" + d.driverId()),
                    "h3:drivers:{" + d.cityId() + "}:", d.driverId().toString());
        }
    }

    private static String key(Duty d) {
        return "driver:online:{" + d.cityId() + "}:" + d.driverId();
    }
}
