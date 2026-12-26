package com.uber.routing;

import com.uber.common.resilience.CircuitBreakers;
import com.uber.common.web.ApiException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Distance and time between two points, always within about 200 ms: 150 for the
 * map service, at most 50 for a look into the cache (see RouteCache).
 *
 * <p>OSRM knows the roads. When it does not answer (down, slow, too many calls at
 * once), the answer is an estimate from the straight line, marked as such: a
 * rider still gets a price, and a broken map service never holds up a booking.
 *
 * <p>"There is no way" is different: a point in a lake or outside the city gets a
 * clear 422, never an estimate of a trip nobody can drive.
 */
@Service
public class Routes {

    /** What happened to one lookup; the "result" of the metric {@code route.lookups}. */
    enum Result {
        /** OSRM knows the way. */
        ROAD,
        /** OSRM is sure that there is none. */
        NO_ROUTE,
        /** Estimated: no answer in time. */
        TIMEOUT,
        /** Estimated: connection refused, or nonsense for an answer. */
        ERROR,
        /** Estimated without asking: most recent calls failed. */
        CIRCUIT_OPEN,
        /** Estimated without asking: enough calls are waiting already. */
        BUSY
    }

    private final RoutingProperties.Area area;
    private final String city;
    private final RouteCache cache;
    private final OsrmClient osrm;
    private final CircuitBreaker breaker;
    private final Semaphore slots;
    private final Map<Result, Timer> timers = new EnumMap<>(Result.class);

    public Routes(RoutingProperties properties, JsonMapper json, StringRedisTemplate redis, MeterRegistry meters) {
        this.area = properties.area();
        this.city = properties.city();
        this.cache = new RouteCache(properties.cache(), redis, meters);
        this.osrm = new OsrmClient(properties, json);
        this.breaker = CircuitBreakers.create("osrm", properties.circuitBreaker(),
                e -> e instanceof OsrmClient.Unavailable, meters);
        this.slots = new Semaphore(properties.maxConcurrent());
        for (Result result : Result.values()) {   // all of them from the start: a graph shows 0, not a gap
            timers.put(result, Timer.builder("route.lookups")
                    .description("Route lookups by result; all but road and no_route are estimates")
                    .tag("result", result.name().toLowerCase(Locale.ROOT))
                    .serviceLevelObjectives(Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
                            Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500))
                    .register(meters));
        }
    }

    /**
     * Asks once before the pod gets requests, so the first riders after a deploy
     * don't get estimates only because a new JVM is slow. Not counted by the
     * breaker or the metric; without OSRM the pod starts all the same.
     */
    @EventListener(ApplicationStartedEvent.class)
    void warmUp() {
        for (int i = 0; i < 3; i++) {
            try {
                osrm.route(area.middle(), area.middle());
                return;
            } catch (OsrmClient.Unavailable e) {
                // estimates until it answers
            }
        }
    }

    /**
     * The city a trip starting here belongs to. It comes from the place, not from
     * the rider's account or request: fares and surge are those of the place.
     *
     * @throws ApiException 422 OUTSIDE_SERVICE_AREA
     */
    public String cityAt(GeoPoint pickup) {
        requireServed(pickup);
        return city;
    }

    private void requireServed(GeoPoint point) {
        if (!area.contains(point)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "OUTSIDE_SERVICE_AREA", "Rides are not offered there yet");
        }
    }

    /**
     * @throws ApiException 422 OUTSIDE_SERVICE_AREA or NO_ROUTE when nobody can drive this trip
     */
    public Route between(GeoPoint exactFrom, GeoPoint exactTo) {
        requireServed(exactFrom);
        requireServed(exactTo);
        GeoPoint from = exactFrom.rounded();
        GeoPoint to = exactTo.rounded();
        Lookup lookup = cache.get(from, to, () -> {
            long started = System.nanoTime();
            Lookup asked = ask(from, to);
            timers.get(asked.result()).record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
            return asked;
        });
        return switch (lookup.result()) {
            case ROAD -> lookup.route();
            case NO_ROUTE -> throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "NO_ROUTE",
                    "There is no way to drive between these points; choose points closer to a road");
            case TIMEOUT, ERROR, CIRCUIT_OPEN, BUSY -> StraightLine.estimate(from, to);
        };
    }

    record Lookup(Result result, Route route) {
        /** OSRM's own answer, not an estimate: worth remembering. */
        boolean sure() {
            return result == Result.ROAD || result == Result.NO_ROUTE;
        }
    }

    private Lookup ask(GeoPoint from, GeoPoint to) {
        if (!slots.tryAcquire()) {
            return new Lookup(Result.BUSY, null);
        }
        try {
            if (!breaker.tryAcquirePermission()) {
                return new Lookup(Result.CIRCUIT_OPEN, null);
            }
            long started = System.nanoTime();
            try {
                Optional<Route> route = osrm.route(from, to);
                breaker.onSuccess(System.nanoTime() - started, TimeUnit.NANOSECONDS);
                return route.map(r -> new Lookup(Result.ROAD, r)).orElseGet(() -> new Lookup(Result.NO_ROUTE, null));
            } catch (RuntimeException e) {
                breaker.onError(System.nanoTime() - started, TimeUnit.NANOSECONDS, e);
                if (e instanceof OsrmClient.Unavailable unavailable) {
                    return new Lookup(unavailable.timedOut ? Result.TIMEOUT : Result.ERROR, null);
                }
                throw e;   // a bug of ours: 500 and a stack trace, not a silent estimate
            }
        } finally {
            slots.release();
        }
    }
}
