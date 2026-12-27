package com.uber.driver;

import com.uber.pricing.VehicleTier;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** A phone with an empty battery ends the shift; a fault of ours does not send everybody home. */
class SilentDriversIT extends IntegrationTest {

    @Autowired
    Road road;
    @Autowired
    SilentDrivers silent;
    @Autowired
    @AsAdmin
    JdbcTemplate jdbc;
    @Autowired
    @AsAdmin
    StringRedisTemplate redis;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
    }

    private UUID driver(boolean sends, int minutesOnDuty) {
        UUID id = road.driver(VehicleTier.MINI, Road.PICKUP);
        if (!sends) {
            redis.delete("driver:last:{BLR}:" + id);
        }
        // The trigger sets updated_at with every UPDATE, so it has to look away. One string: one connection.
        jdbc.execute("BEGIN; SET LOCAL session_replication_role = replica; UPDATE drivers SET updated_at = now() - interval '" + minutesOnDuty
                + " minutes' WHERE driver_id = '" + id + "'; COMMIT");
        return id;
    }

    @Test
    void whoSendsNothingForAQuarterOfAnHourGoesHome() {
        UUID gone = driver(false, 16);
        UUID here = driver(true, 16);
        UUID justStarted = driver(false, 14);
        UUID onTrip = driver(false, 16);
        jdbc.execute("BEGIN; SET LOCAL session_replication_role = replica; UPDATE drivers SET current_status = 'ON_TRIP' WHERE driver_id = '" + onTrip + "'; COMMIT");

        assertThat(silent.sendHome()).isEqualTo(1);
        assertThat(road.status(gone)).isEqualTo("OFFLINE");
        assertThat(redis.hasKey("driver:online:{BLR}:" + gone)).as("the gateway hears it too").isFalse();
        assertThat(road.status(here)).isEqualTo("AVAILABLE");
        assertThat(road.status(justStarted)).isEqualTo("AVAILABLE");
        assertThat(road.status(onTrip)).as("a tunnel does not end a ride").isEqualTo("ON_TRIP");
        assertThat(silent.sendHome()).isZero();
    }

    @Test
    void whenManyAreSilentAtOnceTheFaultIsProbablyOurs() {
        List<UUID> drivers = new ArrayList<>();
        for (int i = 0; i < SilentDrivers.NORMAL + 1; i++) {
            drivers.add(driver(false, 16));
        }
        assertThat(silent.sendHome()).isZero();
        assertThat(drivers).allMatch(d -> road.status(d).equals("AVAILABLE"));
        for (int i = 0; i < 30; i++) {
            driver(true, 16);
        }
        assertThat(silent.sendHome()).as("11 of 41 is a normal evening").isEqualTo(11);
    }

    /** Redis has just started and knows of no position. */
    @Test
    void afterARestartOfRedisNobodyIsSentHome() {
        UUID gone = driver(false, 16);
        assertThat(silent.redisUptime()).isBetween(Duration.ofSeconds(1), SilentDrivers.SILENCE);
        jdbc.update("DELETE FROM leases WHERE name = 'silent-drivers'");
        silent.run();
        assertThat(road.status(gone)).isEqualTo("AVAILABLE");
    }
}
