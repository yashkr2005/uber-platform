package com.uber.safety;

import com.uber.routing.GeoPoint;
import com.uber.routing.Routes;
import com.uber.safety.RideMonitor.Finding;
import com.uber.safety.RideMonitor.Fix;
import com.uber.safety.SafetyCases.Ride;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.ConsumerSeekAware;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;

/**
 * Follows the cars that have a passenger, by their positions in Kafka
 * ({@code driver.location}), with one {@link RideMonitor} for each ride.
 *
 * <p>Nearly all positions are of cars without a passenger. The key of a record is the
 * driver, so those are skipped without reading them.
 *
 * <p><b>Nothing is lost when a pod dies.</b> What a monitor remembers ("it stands there for
 * four minutes") is only in memory. A pod that takes over a partition reads the last ten
 * minutes again, and the monitors get the same positions with the same times. Whatever
 * they find a second time is the same case for {@link SafetyCases}.
 */
@Component
class RideWatch implements ConsumerSeekAware {

    private static final Logger log = LoggerFactory.getLogger(RideWatch.class);
    /** Longer than anything a monitor has to remember. */
    static final Duration LOOK_BACK = Duration.ofMinutes(10);

    private record Position(double lat, double lng, long seen_ms, Double speed_mps, Double accuracy_m, Double impact_g) {
        Fix fix() {
            return new Fix(seen_ms, new GeoPoint(lat, lng), speed_mps, accuracy_m, impact_g);
        }
    }

    private record Going(UUID driverId, UUID tripId, UUID riderId, String cityId, long startedMs, double dropLat, double dropLng) {
        Ride ride() {
            return new Ride(tripId, riderId, driverId);
        }
    }

    private record Watched(Going ride, RideMonitor monitor, int partition) {
    }

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final Routes routes;
    private final SafetyCases cases;
    private final SafetyProperties properties;
    private final Counter used;
    private final Counter unreadable;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    /** After a restart thousands of rides want their way at once. A rider who wants a price must not wait behind them. */
    private final Semaphore maps = new Semaphore(4);

    /** All rides that are going on, by driver; a copy from Postgres. */
    private volatile Map<String, Going> rides = Map.of();
    private volatile boolean loaded;
    /** Those whose positions come to this pod. */
    private final Map<String, Watched> watched = new ConcurrentHashMap<>();

    RideWatch(JdbcClient jdbc, StringRedisTemplate redis, JsonMapper json, Routes routes, SafetyCases cases, SafetyProperties properties, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.json = json;
        this.routes = routes;
        this.cases = cases;
        this.properties = properties;
        this.used = counter(meters, "used");
        this.unreadable = counter(meters, "unreadable");
        Gauge.builder("safety.rides.going", () -> rides.size()).description("Rides with a passenger, everywhere").register(meters);
        Gauge.builder("safety.rides.watched", watched, Map::size).description("Rides whose positions this pod follows").register(meters);
    }

    private static Counter counter(MeterRegistry meters, String result) {
        return Counter.builder("safety.positions").tag("result", result).description("Positions of cars with a passenger").register(meters);
    }

    /** Whoever starts a ride is watched within five seconds. */
    @Scheduled(fixedDelayString = "${uber.safety.look-every:5s}")
    void look() {
        look(System.currentTimeMillis());
    }

    synchronized void look(long nowMs) {
        try {
            Map<String, Going> now = new HashMap<>();
            jdbc.sql("""
                            SELECT a.driver_id, a.trip_id, a.rider_id, t.city_id, (extract(epoch FROM t.started_at) * 1000)::bigint AS started_ms, t.drop_lat, t.drop_lng
                            FROM active_trips a JOIN trips t ON t.trip_id = a.trip_id AND t.created_at = a.trip_created_at
                            WHERE a.driver_id IS NOT NULL AND t.status = 'IN_PROGRESS'""").query(Going.class).list()
                    .forEach(ride -> now.put(ride.driverId().toString(), ride));
            rides = now;
            loaded = true;
            watched.entrySet().removeIf(w -> !isOf(w.getValue(), now.get(w.getKey())));
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("rides_not_read");   // the rides from before stay watched
        }
        watched.values().forEach(w -> silence(w, nowMs));
    }

    /**
     * Nothing after an impact can also mean that we are behind: Kafka was away, or this pod has just
     * taken over and still reads the last ten minutes. The gateway knows whether the phone
     * has said something since. (Without that, a pothole before a deploy looked like a crash.)
     */
    private void silence(Watched w, long nowMs) {
        long lastMs;
        synchronized (w.monitor()) {
            if (!w.monitor().silent(nowMs)) {
                return;
            }
            lastMs = w.monitor().lastAtMs();
        }
        if (heardMs(w.ride()) > lastMs) {
            return;
        }
        Optional<Finding> found;
        synchronized (w.monitor()) {
            found = w.monitor().lastAtMs() == lastMs ? w.monitor().silence(nowMs) : Optional.empty();
        }
        found.ifPresent(finding -> report(w.ride(), finding));
    }

    private long heardMs(Going ride) {
        try {
            return SilentRides.seenMs(redis.opsForValue().get(SilentRides.lastKey(ride.cityId(), ride.driverId())));
        } catch (DataAccessException e) {
            return 0;   // nobody knows: one question too many is better than none after a crash
        }
    }

    private static boolean isOf(Watched watched, Going ride) {
        return ride != null && watched.ride().tripId().equals(ride.tripId());
    }

    @Override
    public void onPartitionsAssigned(Map<TopicPartition, Long> assignments, ConsumerSeekCallback callback) {
        callback.seekToTimestamp(assignments.keySet(), System.currentTimeMillis() - LOOK_BACK.toMillis());
    }

    /** Another pod watches them now; this one begins again if they come back. */
    @Override
    public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
        Set<Integer> gone = partitions.stream().map(TopicPartition::partition).collect(Collectors.toSet());
        watched.values().removeIf(w -> gone.contains(w.partition()));
    }

    /** Never throws: a position that cannot be used must not hold up those of the other cars. */
    @KafkaListener(id = "safety", topics = "driver.location", batch = "true")
    void read(List<ConsumerRecord<String, String>> records) {
        awaitRides();
        for (ConsumerRecord<String, String> record : records) {
            Going ride = record.key() == null ? null : rides.get(record.key());
            if (ride == null) {
                continue;
            }
            Fix fix = parse(record.value());
            if (fix == null) {
                unreadable.increment();
            } else if (fix.atMs() >= ride.startedMs()) {
                used.increment();
                Watched w = watched.compute(record.key(), (driver, old) -> old != null && isOf(old, ride) ? old : watch(ride, record.partition()));
                List<Finding> found;
                synchronized (w.monitor()) {
                    found = w.monitor().next(fix);
                }
                found.forEach(finding -> report(ride, finding));
            }
        }
    }

    /** Without the list of rides every position would be skipped, and the ten minutes read again for nothing. */
    private void awaitRides() {
        for (int i = 0; !loaded && i < 120; i++) {   // two minutes: Kafka takes the partitions away after five
            look();
            if (!loaded) {
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private Watched watch(Going ride, int partition) {
        GeoPoint drop = new GeoPoint(ride.dropLat(), ride.dropLng());
        return new Watched(ride, new RideMonitor(drop, properties.checks(), from -> CompletableFuture.supplyAsync(() -> {
            maps.acquireUninterruptibly();
            try {
                return routes.line(from, drop).map(Way::new);
            } finally {
                maps.release();
            }
        }, threads)), partition);
    }

    /** Again until it is saved: this is the one thing here that must not get lost. */
    private void report(Going ride, Finding finding) {
        Map<String, Object> details = finding.kind() == CaseKind.ROUTE_LEFT
                ? Map.of("since_ms", finding.sinceMs(), "longer_by_meters", finding.meters()) : Map.of("since_ms", finding.sinceMs());
        threads.execute(() -> {
            for (int i = 0; ; i++) {
                try {
                    cases.open(finding.kind(), ride.ride(), finding.at(), details);
                    return;
                } catch (DataAccessException | TransactionException e) {
                    if (i == 0) {
                        log.atError().addKeyValue("trip_id", ride.tripId()).addKeyValue("kind", finding.kind())
                                .addKeyValue("error", e.getClass().getSimpleName()).log("safety_case_not_saved_will_retry");
                    }
                    if (i == 120) {
                        return;   // ten minutes: whoever takes over reads the positions again
                    }
                }
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
    }

    private Fix parse(String record) {
        try {
            return json.readValue(record, Position.class).fix();
        } catch (RuntimeException e) {   // not JSON, or not a place on earth. Never the content into the log: it is a position
            return null;
        }
    }

    @PreDestroy
    void stop() {
        threads.shutdownNow();
    }
}
