package com.uber.trip;

import com.uber.pricing.VehicleTier;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static com.uber.support.Road.await;
import static com.uber.support.Road.pause;
import static org.assertj.core.api.Assertions.assertThat;

/** The rider sees the car during the trip, and never after it. */
class LiveTrackingIT extends IntegrationTest {

    @Autowired
    Road road;
    @Autowired
    Trips trips;
    @Autowired
    LiveTracking tracking;
    @Autowired
    @AsAdmin
    JdbcTemplate jdbc;
    @Autowired
    @AsAdmin
    StringRedisTemplate redis;

    UUID rider;
    UUID driver;
    UUID trip;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        rider = road.rider();
        driver = road.driver(VehicleTier.MINI, Road.PICKUP);
        trip = road.book(rider).tripId();
        await("an offer", () -> !GATEWAY.offers.isEmpty());
        trips.accept(UUID.fromString(GATEWAY.offers.getFirst().getOfferId()), driver);
        await("on", () -> !GATEWAY.tracking.isEmpty());
        redis.opsForValue().set("trip:live:{" + driver + "}", trip + " " + rider);   // by the gateway
    }

    /** No gateway answers when the trip ends. The stop is not forgotten: otherwise a former passenger could follow the driver home. */
    @Test
    void theEndIsRepeatedUntilItIsConfirmed() {
        GATEWAY.tracking.clear();
        GATEWAY.trackingBroken = true;
        trips.cancel(trip, driver, CancelReason.OTHER);
        pause(300);
        assertThat(jdbc.queryForObject("SELECT driver_id FROM tracking_stops WHERE trip_id = ?", UUID.class, trip)).isEqualTo(driver);
        jdbc.update("UPDATE tracking_stops SET created_at = now() - interval '1 hour'");
        tracking.repeatStops();
        assertThat(road.count("SELECT count(*) FROM tracking_stops")).isEqualTo(1);
        GATEWAY.trackingBroken = false;
        await("confirmed", () -> road.count("SELECT count(*) FROM tracking_stops") == 0);   // by the job, within 5 s
        assertThat(GATEWAY.tracking).isNotEmpty().allMatch(t -> !t.getActive() && t.getTripId().equals(trip.toString()) && t.getDriverId().equals(driver.toString()));
    }

    /** After a restart of Redis nobody sees their car any more, until this job looks. */
    @Test
    void whatRedisHasForgottenIsSwitchedOnAgain() {
        GATEWAY.tracking.clear();
        tracking.startAllMissing();
        assertThat(GATEWAY.tracking).as("all is well: no calls").isEmpty();
        redis.delete("trip:live:{" + driver + "}");
        tracking.startAllMissing();
        assertThat(GATEWAY.tracking).hasSize(1).allMatch(t -> t.getActive() && t.getRiderId().equals(rider.toString()));
        redis.opsForValue().set("trip:live:{" + driver + "}", UUID.randomUUID() + " " + UUID.randomUUID());   // left from the last ride
        tracking.startAllMissing();
        assertThat(GATEWAY.tracking).hasSize(2);
        GATEWAY.trackingBroken = true;
        assertThat(tracking.startAllMissing()).as("no gateway answers: not done").isFalse();
    }

    /** Found with a real restart: for 40 seconds no driver of the city got a ride, because the repair ran once a minute. */
    @Test
    void afterARestartOfRedisDriversAndLivePositionsAreBackInSeconds() {
        await("the jobs have done their round", () -> redis.hasKey("trip:live:checked") && redis.hasKey("driver:presence:renewed"));
        GATEWAY.tracking.clear();
        // All but the filter of known users: other tests share this Redis, and it is only rebuilt when somebody is looked up.
        redis.delete(redis.keys("*").stream().filter(key -> !key.equals("bf:users")).toList());
        await("on duty again", () -> "BUSY".equals(redis.opsForValue().get("driver:online:{BLR}:" + driver)));
        await("live again", () -> GATEWAY.tracking.stream().anyMatch(t -> t.getActive() && t.getTripId().equals(trip.toString())));
    }
}
