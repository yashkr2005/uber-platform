package com.uber.common.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Keeps monthly {@code trips} partitions created 3 months ahead.
 *
 * <p>{@code trips} has no DEFAULT partition on purpose (see V2), so a trip in a
 * month without a partition is rejected. This job calls
 * {@code ensure_monthly_partitions('trips')}, which creates only the missing
 * months. The function takes an advisory lock and is idempotent, so every pod
 * may run it: no leader election is needed.
 */
@Component
public class TripPartitionMaintenance {

    private static final Logger log = LoggerFactory.getLogger(TripPartitionMaintenance.class);

    private final JdbcTemplate jdbc;

    public TripPartitionMaintenance(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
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
        Integer created = jdbc.queryForObject("SELECT ensure_monthly_partitions('trips')", Integer.class);
        log.atInfo().addKeyValue("partitions_created", created).log("trip_partitions_ensured");
        return created == null ? 0 : created;
    }
}
