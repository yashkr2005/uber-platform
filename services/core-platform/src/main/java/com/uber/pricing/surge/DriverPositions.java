package com.uber.pricing.surge;

import com.uber.pricing.surge.Sightings.Who;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.ConsumerSeekAware;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Reads the drivers' positions from Kafka ({@code driver.location}, written by
 * location-gateway) and notes in which hexagon each driver is.
 *
 * <p>Only the last two minutes matter for a price. So after a start, or when
 * Kafka gives this pod other partitions, reading begins two minutes ago instead
 * of where the last pod stopped: after a long outage nobody works through hours
 * of old positions first.
 *
 * <p>Whole batches: 2,000 positions are one or two calls to Redis, not 2,000.
 * Nothing here is worth a retry. What Redis did not take is replaced by the
 * driver's next position within seconds.
 */
@Component
public class DriverPositions implements ConsumerSeekAware {

    private static final Logger log = LoggerFactory.getLogger(DriverPositions.class);
    static final Duration WINDOW = Duration.ofMinutes(2);
    private static final Duration FUTURE = Duration.ofMinutes(1);   // clocks differ a little
    private static final Pattern CITY = Pattern.compile("[A-Z][A-Z0-9_]{1,31}");
    private static final Pattern CELL = Pattern.compile("[0-9a-f]{15}");

    private final Sightings sightings;
    private final JsonMapper json;
    private final Counter stored;
    private final Counter old;
    private final Counter unreadable;
    private final Counter notStored;

    public DriverPositions(Sightings sightings, JsonMapper json, MeterRegistry meters) {
        this.sightings = sightings;
        this.json = json;
        this.stored = counter(meters, "stored");
        this.old = counter(meters, "old");
        this.unreadable = counter(meters, "unreadable");
        this.notStored = counter(meters, "not_stored");
    }

    private static Counter counter(MeterRegistry meters, String result) {
        return Counter.builder("surge.positions").tag("result", result)
                .description("Driver positions read from Kafka for surge pricing").register(meters);
    }

    /** The fields surge needs; the record has more (docs/DESIGN.md: Positions for other services). */
    private record Position(String driver_id, String city_id, String h3, long seen_ms) {
        boolean valid() {
            return driver_id != null && driver_id.length() == 36 && city_id != null && CITY.matcher(city_id).matches()
                    && h3 != null && CELL.matcher(h3).matches();
        }
    }

    private record Bucket(String cityId, long minute) {
    }

    @Override
    public void onPartitionsAssigned(Map<TopicPartition, Long> assignments, ConsumerSeekCallback callback) {
        callback.seekToTimestamp(assignments.keySet(), System.currentTimeMillis() - WINDOW.toMillis());
    }

    @KafkaListener(id = "surge", topics = "driver.location", batch = "true")
    void read(List<String> records) {
        long now = System.currentTimeMillis();
        Map<Bucket, Map<String, String>> cells = new HashMap<>();
        int bad = 0;
        int late = 0;
        for (String record : records) {
            Position p = parse(record);
            if (p == null) {
                bad++;
            } else if (p.seen_ms() < now - WINDOW.toMillis() || p.seen_ms() > now + FUTURE.toMillis()) {
                late++;
            } else {
                // In order per driver, so the last one wins.
                cells.computeIfAbsent(new Bucket(p.city_id(), Sightings.minute(p.seen_ms())), b -> new HashMap<>())
                        .put(p.driver_id(), p.h3());
            }
        }
        unreadable.increment(bad);
        old.increment(late);
        if (bad > 0) {
            log.atWarn().addKeyValue("records", bad).log("surge_positions_unreadable");   // never the content: a position
        }
        int good = records.size() - bad - late;
        try {
            cells.forEach((bucket, drivers) -> sightings.add(Who.DRIVERS, bucket.cityId(), bucket.minute(), drivers));
            stored.increment(good);
        } catch (DataAccessException e) {
            notStored.increment(good);
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).addKeyValue("positions", good).log("surge_positions_not_stored");
        }
    }

    private Position parse(String record) {
        try {
            Position p = record == null ? null : json.readValue(record, Position.class);
            return p != null && p.valid() ? p : null;
        } catch (JacksonException e) {
            return null;
        }
    }
}
