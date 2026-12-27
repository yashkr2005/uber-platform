package com.uber.common.db;

import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/** What the alerts BackupTooOld and BackupNotProven look at. */
class BackupAgeIT extends IntegrationTest {

    private static final double HOUR = 3600;

    @Autowired
    BackupAge age;
    @Autowired
    MeterRegistry meters;
    @Autowired
    @AsAdmin
    JdbcTemplate owner;

    @AfterEach
    void forget() {
        owner.update("DELETE FROM backups");
        owner.update("UPDATE flyway_schema_history SET installed_on = now() WHERE version = '9'");
    }

    private double seconds(String what) {
        age.measure();
        return meters.get("backup.age").tag("what", what).gauge().value();
    }

    /** "No backup at all" is the worst case and must not look like "no data". */
    @Test
    void withoutAnyBackupTheAgeGrowsFromTheFirstDay() {
        owner.update("UPDATE flyway_schema_history SET installed_on = now() - interval '30 hours' WHERE version = '9'");
        assertThat(seconds("taken")).isBetween(29.9 * HOUR, 30.1 * HOUR);
        assertThat(seconds("restored")).isBetween(29.9 * HOUR, 30.1 * HOUR);
    }

    @Test
    void theNewestCountsAndOneThatWasNeverRestoredIsNotProven() {
        owner.update("""
                INSERT INTO backups (name, finished_at, size_bytes, restored_at)
                VALUES ('20261225T031502Z', now() - interval '50 hours', 1, now() - interval '49 hours'),
                       ('20261226T031502Z', now() - interval '26 hours', 1, now() - interval '25 hours'),
                       ('20261227T031502Z', now() - interval '2 hours', 1, null)""");
        assertThat(seconds("taken")).isBetween(1.9 * HOUR, 2.1 * HOUR);
        assertThat(seconds("restored")).isBetween(24.9 * HOUR, 25.1 * HOUR);
    }
}
