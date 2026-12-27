package com.uber.safety;

import com.uber.common.background.Leases;
import com.uber.safety.SafetyCases.Ride;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Finds rides whose driver's phone says nothing any more. Whoever wants to drive somewhere
 * without being seen only has to switch it off, and all other checks need positions.
 *
 * <p>Asks Redis, where the gateway writes every position itself, not Kafka: when Kafka is
 * away, all phones would seem to be silent. And as in the search for drivers who have gone
 * home without saying so: when many are silent at once, or Redis has just been started, the
 * fault is ours, and nobody is frightened by a question.
 */
@Component
class SilentRides {

    private static final Logger log = LoggerFactory.getLogger(SilentRides.class);
    private static final int PAGE = 500;
    static final int NORMAL = 10;
    private static final int MOST_PERCENT = 30;

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final Leases leases;
    private final SafetyCases cases;
    private final SafetyProperties properties;

    SilentRides(JdbcClient jdbc, StringRedisTemplate redis, Leases leases, SafetyCases cases, SafetyProperties properties) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.leases = leases;
        this.cases = cases;
        this.properties = properties;
    }

    private record Going(UUID tripId, UUID riderId, UUID driverId, String cityId) {
    }

    @Scheduled(initialDelay = 30, fixedDelay = 30, timeUnit = TimeUnit.SECONDS)
    void run() {
        try {
            if (leases.hold("silent-rides", Duration.ofSeconds(90)) && redisUptime().compareTo(properties.silentAfter()) > 0) {
                look();
            }
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("silent_rides_not_checked");
        }
    }

    private Duration redisUptime() {
        Properties server = redis.execute((RedisCallback<Properties>) c -> c.serverCommands().info("server"));
        return Duration.ofSeconds(server == null ? 0 : Long.parseLong(server.getProperty("uptime_in_seconds", "0")));
    }

    /** @return how many questions were asked */
    int look() {
        long oldest = System.currentTimeMillis() - properties.silentAfter().toMillis();
        long all = 0;
        List<Going> silent = new ArrayList<>();
        UUID after = new UUID(0, 0);
        for (List<Going> page = page(after); !page.isEmpty(); page = page(after)) {
            after = page.getLast().riderId();
            all += page.size();
            List<String> last = redis.opsForValue().multiGet(page.stream().map(r -> lastKey(r.cityId(), r.driverId())).toList());
            for (int i = 0; i < page.size(); i++) {
                if (seenMs(last.get(i)) < oldest) {
                    silent.add(page.get(i));
                }
            }
        }
        if (silent.size() > NORMAL && silent.size() * 100L > all * MOST_PERCENT) {
            log.atError().addKeyValue("silent", silent.size()).addKeyValue("rides", all).log("too_many_silent_rides_nobody_asked");
            return 0;
        }
        int asked = 0;
        for (Going ride : silent) {
            if (cases.open(CaseKind.NO_SIGNAL, new Ride(ride.tripId(), ride.riderId(), ride.driverId()), null, Map.of())) {
                asked++;
            }
        }
        return asked;
    }

    /** Where the gateway writes each position, before it goes to Kafka. */
    static String lastKey(String cityId, UUID driverId) {
        return "driver:last:{" + cityId + "}:" + driverId;
    }

    /** {@code "<lat> <lng> <cell> <spare metres> <unix ms>"}, gone after 15 minutes. One that cannot be read must not end the round for all others. */
    static long seenMs(String last) {
        try {
            return last == null ? 0 : Long.parseLong(last.substring(last.lastIndexOf(' ') + 1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private List<Going> page(UUID after) {
        return jdbc.sql("""
                        SELECT a.trip_id, a.rider_id, a.driver_id, t.city_id
                        FROM active_trips a JOIN trips t ON t.trip_id = a.trip_id AND t.created_at = a.trip_created_at
                        WHERE a.rider_id > :after AND a.driver_id IS NOT NULL AND t.status = 'IN_PROGRESS'
                          AND t.started_at < now() - :silence * interval '1 millisecond'
                        ORDER BY a.rider_id LIMIT :page""")
                .param("after", after).param("silence", properties.silentAfter().toMillis()).param("page", PAGE).query(Going.class).list();
    }
}
