package com.uber.safety;

import com.uber.common.id.UuidV7;
import com.uber.pricing.VehicleTier;
import com.uber.routing.GeoPoint;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import com.uber.trip.Trips;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.uber.support.Road.await;
import static org.assertj.core.api.Assertions.assertThat;

/** What a finished trip tells about itself: a question for a person, and never a consequence. */
class TripSignalsIT extends IntegrationTest {

    @Autowired
    Road road;
    @Autowired
    Trips trips;
    @Autowired
    TripSignals signals;
    @Autowired
    @AsAdmin
    JdbcTemplate jdbc;
    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Autowired
    KafkaTemplate<String, String> kafka;

    UUID rider;
    UUID driver;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        rider = road.rider();
        driver = road.driver(VehicleTier.MINI, Road.PICKUP);
        road.connect(rider);
    }

    /** From the pickup to here, in no time. */
    private UUID ride(GeoPoint end) {
        UUID trip = road.started(rider, driver);
        await("noted where it began", () -> redis.hasKey("trip:start:{" + trip + "}"));
        road.at(driver, end);
        trips.complete(trip, driver);
        await("published", () -> published(trip));
        awaitReaders(trip);
        return trip;
    }

    /** The reader goes through a partition in order: once a later event was read, those of the trip were too. */
    private void awaitReaders(UUID trip) {
        UUID marker = UuidV7.next();
        road.at(marker, Road.PICKUP);
        kafka.send(Trips.TOPIC, trip.toString(), """
                {"event_id":"%s","type":"TripStarted","trip_id":"%s","version":0,"status":"X","at_ms":%d,"city_id":"BLR","rider_id":"%s","driver_id":"%s"}"""
                .formatted(UuidV7.next(), marker, System.currentTimeMillis(), rider, marker)).join();
        await("read", () -> redis.hasKey("trip:start:{" + marker + "}"));
    }

    private boolean published(UUID trip) {
        return road.count("SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'TripCompleted' AND published_at IS NOT NULL", trip) == 1;
    }

    private List<Map<String, Object>> found() {
        return jdbc.queryForList("SELECT kind, status, urgent, trip_id, details::text AS details FROM safety_cases ORDER BY kind");
    }

    @Test
    void aTripThatNeverMovedIsAQuestionForAPerson() {
        UUID trip = ride(Road.PICKUP);
        assertThat(found()).singleElement().satisfies(c -> {
            assertThat(c).containsEntry("kind", "NO_MOVEMENT").containsEntry("status", "WAITING").containsEntry("urgent", false).containsEntry("trip_id", trip);
            assertThat(c.get("details").toString()).contains("\"moved_meters\": 0", "\"booked_meters\"");
        });
        assertThat(GATEWAY.events).as("the rider is not bothered with it").noneMatch(e -> e.hasRideCheckAlert());
        assertThat(road.status(driver)).as("and nobody is blocked").isEqualTo("AVAILABLE");
        assertThat(road.count("SELECT count(*) FROM payments WHERE trip_id = ?", trip)).as("paid like any other").isLessThanOrEqualTo(1);
    }

    @Test
    void aTripThatEndedSomewhereElse() {
        ride(Road.north(Road.PICKUP, 3_000));
        assertThat(found()).extracting(c -> c.get("kind")).as("3 km in a second is also too fast for a car").containsExactly("ENDED_ELSEWHERE", "TOO_FAST");
    }

    /** Not real for a car, but normal in a test: from start to end in no time. Everything else about this trip is as it should be. */
    @Test
    void anHonestTripOpensNothingElse() {
        ride(Road.north(Road.DROP, 900));
        assertThat(found()).extracting(c -> c.get("kind")).as("900 m before the destination is where many get out").containsExactly("TOO_FAST");
    }

    /** Without the place of the start nothing is claimed: Redis was away, or the events came late. */
    @Test
    void whatIsNotKnownIsNotClaimed() {
        UUID trip = road.started(rider, driver);
        await("noted", () -> redis.hasKey("trip:start:{" + trip + "}"));
        redis.delete("trip:start:{" + trip + "}");
        redis.delete("driver:loc:{BLR}:" + driver);
        trips.complete(trip, driver);
        await("published", () -> published(trip));
        awaitReaders(trip);
        assertThat(found()).isEmpty();
    }

    /** After an outage of Kafka the events come late, and the car has long been somewhere else. */
    @Test
    void whereTheCarIsNowSaysNothingAboutAnEventOfTenMinutesAgo() {
        UUID trip = ride(Road.north(Road.DROP, 900));
        jdbc.update("DELETE FROM safety_cases");
        redis.delete("trip:start:{" + trip + "}");
        road.at(driver, Road.PICKUP);   // on the way to the next rider, 5 km from where this one got out
        for (String type : new String[]{"TripStarted", "TripCompleted"}) {
            String late = """
                    {"event_id":"%s","type":"%s","trip_id":"%s","version":9,"status":"X","at_ms":%d,"city_id":"BLR","rider_id":"%s","driver_id":"%s"}"""
                    .formatted(UuidV7.next(), type, trip, System.currentTimeMillis() - 600_000, rider, driver);
            signals.read(late);
        }
        assertThat(redis.hasKey("trip:start:{" + trip + "}")).isFalse();
        redis.opsForValue().set("trip:start:{" + trip + "}", Road.PICKUP.lat() + " " + Road.PICKUP.lng());
        signals.read("""
                {"type":"TripCompleted","trip_id":"%s","at_ms":%d,"city_id":"BLR","driver_id":"%s"}"""
                .formatted(trip, System.currentTimeMillis() - 600_000, driver));
        assertThat(found()).as("no 'never moved', no 'ended elsewhere'").isEmpty();
    }

    /** The fourth trip of the same two people within a day, and then not one case more with every further trip. */
    @Test
    void theSameTwoPeopleAgainAndAgain() {
        for (int i = 1; i <= 2; i++) {
            road.ended(rider, driver, Instant.now().minus(Duration.ofHours(i)), "COMPLETED");
            road.ended(rider, driver, Instant.now().minus(Duration.ofHours(30 + i)), "COMPLETED");   // not within a day
            road.ended(rider, driver, Instant.now().minus(Duration.ofHours(3 + i)), "CANCELLED");
        }
        ride(Road.DROP);
        assertThat(pairs()).as("three trips").isZero();
        UUID fourth = ride(Road.DROP);
        assertThat(pairs()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT details->>'trips_in_24_h' FROM safety_cases WHERE kind = 'SAME_PAIR'", String.class)).isEqualTo("4");
        String event = jdbc.queryForObject("SELECT payload::text FROM outbox_events WHERE aggregate_id = ? AND event_type = 'TripCompleted'", String.class, fourth);
        signals.read(event);
        signals.read(event);
        ride(Road.DROP);
        assertThat(pairs()).as("known for today").isEqualTo(1);
    }

    private long pairs() {
        return road.count("SELECT count(*) FROM safety_cases WHERE kind = 'SAME_PAIR'");
    }
}
