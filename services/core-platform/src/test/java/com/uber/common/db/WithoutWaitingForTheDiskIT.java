package com.uber.common.db;

import com.uber.common.background.Leases;
import com.uber.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Which changes may be lost in a crash of the database, and which never ({@link Sql#WITHOUT_WAITING_FOR_THE_DISK}). */
class WithoutWaitingForTheDiskIT extends IntegrationTest {

    @Autowired
    JdbcClient jdbc;
    @Autowired
    Leases leases;
    @Autowired
    PlatformTransactionManager transactions;

    private final String name = "it-disk-" + UUID.randomUUID().toString().substring(0, 8);

    private String waits() {
        return jdbc.sql("SELECT current_setting('synchronous_commit')").query(String.class).single();
    }

    /** PgBouncer hands the same connection to the next caller, who may be booking a ride. */
    @Test
    void itCountsForOneTransactionOnly() {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            assertThat(waits()).isEqualTo("on");
            assertThat(leases.hold(name, Duration.ofSeconds(1))).isTrue();
            assertThat(waits()).isEqualTo("off");
        });
        for (int i = 0; i < 30; i++) {
            assertThat(leases.hold(name, Duration.ofSeconds(1))).isTrue();
            assertThat(waits()).isEqualTo("on");
        }
    }

    /** So any test that books, pays or rates would fail if such a note were part of the same transaction. */
    @Test
    void nothingElseGetsThroughWithoutTheDisk() {
        var together = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> together.executeWithoutResult(tx -> {
            jdbc.sql("INSERT INTO key_fingerprints (name, fingerprint) VALUES (:name, repeat('0', 64))").param("name", name).update();
            leases.hold(name, Duration.ofSeconds(1));
        })).isInstanceOfAny(DataAccessException.class, TransactionException.class)
                .hasStackTraceContaining("INSERT of key_fingerprints does not wait for the disk");
        assertThat(jdbc.sql("SELECT count(*) FROM key_fingerprints WHERE name = :name").param("name", name).query(Integer.class).single()).isZero();
    }

    @Test
    void theGuardWatchesEveryTableButTheLeases() {
        assertThat(jdbc.sql("""
                SELECT c.relname FROM pg_class c
                WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p')
                  AND NOT EXISTS (SELECT 1 FROM pg_trigger t WHERE t.tgrelid = c.oid AND t.tgname = 'waits_for_the_disk' AND t.tgenabled <> 'D')""")
                .query(String.class).list()).containsExactlyInAnyOrder("leases", "flyway_schema_history");
    }
}
