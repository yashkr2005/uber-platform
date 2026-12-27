package com.uber.common.db;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.concurrent.TimeUnit;

/**
 * Keeps monthly {@code trips} partitions created 3 months ahead.
 *
 * <p>{@code trips} has no DEFAULT partition on purpose (see V2), so a trip in a
 * month without a partition is rejected. This job calls
 * {@code ensure_trip_partitions()}, which creates only the missing months. (The
 * app's login may not create tables; that function may, and nothing else: V8.)
 * The function takes an advisory lock and is idempotent, so every pod may run it:
 * no leader election is needed.
 */
@Component
public class TripPartitionMaintenance {

    private static final Logger log = LoggerFactory.getLogger(TripPartitionMaintenance.class);

    private final JdbcTemplate jdbc;
    /** The first month that has no partition. From then on nobody could book. */
    private volatile Instant end;

    public TripPartitionMaintenance(JdbcTemplate jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        Gauge.builder("trips.partitions.left", () -> end == null ? Double.NaN : Duration.between(Instant.now(), end).toSeconds())
                .baseUnit("seconds").description("Until the first month without a partition for its trips").register(meters);
    }

    /** Also on startup, so a deployment after a long outage catches up at once. */
    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        try {
            ensureTripPartitions();
        } catch (RuntimeException e) {
            // Do not stop the pod: 3 months of runway remain and the daily run retries.
            log.atError().setCause(e).log("trip_partitions_ensure_failed");
        }
    }

    /** Daily at 00:05 UTC. Returns how many partitions were created. */
    @Scheduled(cron = "0 5 0 * * *", zone = "UTC")
    public int ensureTripPartitions() {
        Integer created = jdbc.queryForObject("SELECT ensure_trip_partitions()", Integer.class);
        log.atInfo().addKeyValue("partitions_created", created).log("trip_partitions_ensured");
        measure();
        return created == null ? 0 : created;
    }

    /** What there is, whoever has created it: the alert has to work also when the job above does not. */
    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.HOURS)
    public void measure() {
        try {
            end = jdbc.queryForObject("""
                    SELECT min(month) AT TIME ZONE 'UTC'
                    FROM generate_series(date_trunc('month', now() AT TIME ZONE 'UTC'), now() AT TIME ZONE 'UTC' + interval '25 months', interval '1 month') month
                    WHERE to_regclass(to_char(month, '"trips_"YYYY_MM')) IS NULL""", OffsetDateTime.class).toInstant();
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("trip_partitions_not_measured");
        }
    }
}
