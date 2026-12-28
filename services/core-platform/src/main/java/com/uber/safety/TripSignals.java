package com.uber.safety;

import com.uber.common.db.Sql;
import com.uber.common.kafka.DeadLetters;
import com.uber.common.kafka.DeadLetters.NeverWorks;
import com.uber.common.id.UuidV7;
import com.uber.routing.GeoPoint;
import com.uber.routing.Routes;
import com.uber.safety.SafetyCases.Ride;
import com.uber.safety.SafetyProperties.Signals;
import com.uber.trip.LastPositions;
import com.uber.trip.Trip;
import com.uber.trip.TripStatus;
import com.uber.trip.Trips;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Looks at every finished trip for signs that it was not a real one: two people who invent
 * rides to collect a bonus, a trip that was paid although the car never left.
 *
 * <p>Honest people do all of this too. A commuter gets the same driver four times a day, a
 * rider wants to get out earlier. So this opens a case for a person, with what was noticed, and
 * nobody loses anything because of it.
 *
 * <p>Where the car was when the ride began comes from its last position in Redis, noted when
 * the event arrives. Without it (Redis was away, or the event came late) those signs
 * are not looked for: better none than a wrong one.
 */
@Component
class TripSignals {

    private static final Duration LATE = Duration.ofMinutes(1);

    private final Trips trips;
    private final SafetyCases cases;
    private final Signals limits;
    private final LastPositions positions;
    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final JsonMapper json;

    TripSignals(Trips trips, SafetyCases cases, SafetyProperties properties, LastPositions positions, JdbcClient jdbc, StringRedisTemplate redis, JsonMapper json) {
        this.positions = positions;
        this.trips = trips;
        this.cases = cases;
        this.limits = properties.signals();
        this.jdbc = jdbc;
        this.redis = redis;
        this.json = json;
    }

    private record Event(String type, UUID trip_id, long at_ms, String city_id, UUID driver_id) {
        boolean valid() {
            return type != null && trip_id != null && (driver_id != null && city_id != null || !type.equals("TripStarted") && !type.equals("TripCompleted"));
        }
    }

    @KafkaListener(id = "trip-signals", topics = Trips.TOPIC, containerFactory = DeadLetters.FACTORY, properties = "auto.offset.reset=earliest")
    void read(String record) {
        Event event = parse(record);
        if (event.type().equals("TripStarted")) {
            position(event).ifPresent(at -> redis.opsForValue().set(key(event.trip_id()), at.lat() + " " + at.lng(), Duration.ofDays(1)));
        } else if (event.type().equals("TripCompleted")) {
            trips.find(event.trip_id()).filter(trip -> trip.status() == TripStatus.COMPLETED).ifPresent(trip -> look(trip, position(event)));
            redis.expire(key(event.trip_id()), LATE.multipliedBy(2));   // the event may come once more; a million rides a day would fill the memory
        }
    }

    private Event parse(String record) {
        try {
            Event event = record == null ? null : json.readValue(record, Event.class);
            if (event != null && event.valid()) {
                return event;
            }
        } catch (JacksonException e) {
            // the same as an incomplete one; the message of the exception would repeat the content
        }
        throw new NeverWorks("not a trip event");
    }

    private void look(Trip trip, Optional<GeoPoint> end) {
        Ride ride = Ride.of(trip);
        long together = together(trip);
        if (together >= limits.pairTrips() && !knownPair(trip)) {
            cases.open(CaseKind.SAME_PAIR, ride, null, Map.of("trips_in_24_h", together));
        }
        Optional<GeoPoint> start = Optional.ofNullable(redis.opsForValue().get(key(trip.tripId()))).map(TripSignals::point);
        if (start.isEmpty() || end.isEmpty()) {
            return;
        }
        long moved = Math.round(Routes.meters(start.get(), end.get()));
        long booked = Math.round(Routes.meters(trip.pickup(), trip.drop()));
        long missing = Math.round(Routes.meters(end.get(), trip.drop()));
        long seconds = Math.max(1, Duration.between(trip.startedAt(), trip.completedAt()).toSeconds());
        Map<String, Long> details = Map.of("moved_meters", moved, "booked_meters", booked, "missing_meters", missing, "seconds", seconds);
        if (moved < limits.standingMeters() && booked >= limits.minMeters()) {
            cases.open(CaseKind.NO_MOVEMENT, ride, end.get(), details);
        } else if (missing > limits.elsewhereMeters()) {
            cases.open(CaseKind.ENDED_ELSEWHERE, ride, end.get(), details);
        }
        if ((double) moved / seconds > limits.maxMps()) {
            cases.open(CaseKind.TOO_FAST, ride, end.get(), details);
        }
    }

    /** Counted from the trips themselves, not with a counter: an event that comes twice changes nothing. */
    private long together(Trip trip) {
        return jdbc.sql("""
                        SELECT count(*) FROM trips WHERE rider_id = :rider AND driver_id = :driver AND status = 'COMPLETED'
                          AND created_at > :since AND created_at <= :until""")
                .param("rider", trip.riderId()).param("driver", trip.driverId())
                .param("since", Sql.time(trip.createdAt().minus(Duration.ofDays(1)))).param("until", Sql.time(trip.createdAt()))
                .query(Long.class).single();
    }

    /** One case a day about two people, not one more with every trip. */
    private boolean knownPair(Trip trip) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM safety_cases WHERE rider_id = :rider AND driver_id = :driver AND kind = 'SAME_PAIR' AND case_id > :since)")
                .param("rider", trip.riderId()).param("driver", trip.driverId())
                .param("since", UuidV7.lowerBound(Instant.now().minus(Duration.ofDays(1)))).query(Boolean.class).single();
    }

    /** Where the driver is now, if the event is of now. */
    private Optional<GeoPoint> position(Event event) {
        if (event.at_ms() < System.currentTimeMillis() - LATE.toMillis()) {
            return Optional.empty();
        }
        return positions.of(event.city_id(), event.driver_id());
    }

    private static GeoPoint point(String saved) {
        String[] parts = saved.split(" ");
        return new GeoPoint(Double.parseDouble(parts[0]), Double.parseDouble(parts[1]));
    }

    private static String key(UUID tripId) {
        return "trip:start:{" + tripId + "}";
    }
}
