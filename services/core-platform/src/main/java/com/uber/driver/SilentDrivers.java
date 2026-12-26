package com.uber.driver;

import com.uber.common.background.Leases;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisServerCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Ends the shift of drivers whose phone has sent no position for 15 minutes: an empty
 * battery, an app that was closed. They would count as free for ever, and too many
 * drivers whose place is unknown switch surge off (SurgeRounds).
 *
 * <p>A phone that comes back sends a position, the gateway answers NOT_ONLINE, and the
 * app goes online again by itself.
 *
 * <p>"No position" can also mean that we lost it. So nobody is sent home while Redis
 * has not been up for those 15 minutes, or when so many drivers are silent at once
 * that the fault is probably ours.
 */
@Component
class SilentDrivers {

    private static final Logger log = LoggerFactory.getLogger(SilentDrivers.class);
    /** As long as location-gateway keeps {@code driver:last}. */
    static final Duration SILENCE = Duration.ofMinutes(15);
    private static final int PAGE = 500;
    static final int NORMAL = 10;
    private static final int MOST_PERCENT = 30;

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final DriverPresence presence;
    private final Leases leases;
    private final Counter sentHome;

    SilentDrivers(JdbcClient jdbc, StringRedisTemplate redis, DriverPresence presence, Leases leases, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.presence = presence;
        this.leases = leases;
        this.sentHome = Counter.builder("driver.silent.offline")
                .description("Drivers taken off duty because their phone sent nothing for 15 minutes").register(meters);
    }

    private record OnDuty(UUID driverId, String cityId, long version) {
    }

    @Scheduled(initialDelay = 60, fixedDelay = 60, timeUnit = TimeUnit.SECONDS)
    void run() {
        try {
            if (leases.hold("silent-drivers", Duration.ofSeconds(90)) && redisUptime().compareTo(SILENCE) > 0) {
                sendHome();
            }
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("silent_drivers_not_checked");
        }
    }

    Duration redisUptime() {
        Properties server = redis.execute((RedisCallback<Properties>) c -> {
            RedisServerCommands commands = c.serverCommands();
            return commands.info("server");
        });
        return Duration.ofSeconds(server == null ? 0 : Long.parseLong(server.getProperty("uptime_in_seconds", "0")));
    }

    /** @return how many */
    int sendHome() {
        long free = 0;
        List<OnDuty> silent = new ArrayList<>();
        UUID after = new UUID(0, 0);
        for (List<OnDuty> page = page(after); !page.isEmpty(); page = page(after)) {
            after = page.getLast().driverId();
            free += page.size();
            List<String> last = redis.opsForValue().multiGet(page.stream().map(d -> "driver:last:{" + d.cityId() + "}:" + d.driverId()).toList());
            for (int i = 0; i < page.size(); i++) {
                if (last.get(i) == null) {
                    silent.add(page.get(i));
                }
            }
        }
        if (silent.size() > NORMAL && silent.size() * 100L > free * MOST_PERCENT) {
            log.atWarn().addKeyValue("silent", silent.size()).addKeyValue("free", free).log("too_many_silent_drivers_nobody_sent_home");
            return 0;
        }
        int done = 0;
        for (OnDuty driver : silent) {
            // The version: whoever has tapped anything since is not silent.
            done += jdbc.sql("""
                            UPDATE drivers SET current_status = 'OFFLINE', version = version + 1
                            WHERE driver_id = :id AND version = :version AND current_status = 'AVAILABLE'""")
                    .param("id", driver.driverId()).param("version", driver.version()).update();
            presence.sync(driver.driverId());
        }
        if (done > 0) {
            sentHome.increment(done);
            log.atInfo().addKeyValue("drivers", done).log("silent_drivers_sent_home");
        }
        return done;
    }

    /** Free, and nothing has changed about them for 15 minutes: who has just gone online has had no time to send anything. */
    private List<OnDuty> page(UUID after) {
        return jdbc.sql("""
                        SELECT driver_id, city_id, version FROM drivers
                        WHERE current_status = 'AVAILABLE' AND updated_at < now() - :silence * interval '1 second' AND driver_id > :after
                        ORDER BY driver_id LIMIT :page""")
                .param("silence", SILENCE.toSeconds()).param("after", after).param("page", PAGE).query(OnDuty.class).list();
    }
}
