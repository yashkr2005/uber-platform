package com.uber.common.db;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.concurrent.TimeUnit;

/**
 * Tells how old the newest backup of the database is, and the newest one that was restored to
 * see whether it works. The backups themselves are made by infra/postgres/backup.sh, which
 * notes each in the table {@code backups}.
 *
 * <p>Without any backup the age counts from the day the table was made. "None at all" is the
 * worst case, and must not look like "no data".
 */
@Component
public class BackupAge {

    private static final Logger log = LoggerFactory.getLogger(BackupAge.class);

    private final JdbcClient jdbc;
    private volatile Newest newest;

    public BackupAge(JdbcClient jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        gauge("taken", "Since the newest backup was taken", meters);
        gauge("restored", "Since a backup was last restored to prove that it works", meters);
    }

    record Newest(OffsetDateTime taken, OffsetDateTime restored) {
    }

    private void gauge(String what, String description, MeterRegistry meters) {
        Gauge.builder("backup.age", () -> {
            Newest n = newest;
            return n == null ? Double.NaN : Duration.between((what.equals("taken") ? n.taken() : n.restored()).toInstant(), Instant.now()).toSeconds();
        }).tag("what", what).baseUnit("seconds").description(description).register(meters);
    }

    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.MINUTES)
    public void measure() {
        try {
            newest = jdbc.sql("""
                            SELECT coalesce(max(b.finished_at), v.since) AS taken, coalesce(max(b.restored_at), v.since) AS restored
                            FROM (SELECT min(installed_on)::timestamptz AS since FROM flyway_schema_history WHERE version = '9') v
                            LEFT JOIN backups b ON true GROUP BY v.since""")
                    .query(Newest.class).single();
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("backup_age_not_measured");
        }
    }
}
