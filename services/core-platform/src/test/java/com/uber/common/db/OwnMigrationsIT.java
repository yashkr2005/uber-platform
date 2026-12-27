package com.uber.common.db;

import com.uber.auth.AuthProperties;
import com.uber.support.IntegrationTest;
import com.uber.support.OwnDatabase;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.exception.FlywayValidateException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** In production the schema is changed by a program of its own ({@link Migrate}), and the app only looks. */
class OwnMigrationsIT extends IntegrationTest {

    @Autowired
    AuthProperties auth;

    private static void start(DataSource login, Migrations.Mode mode) {
        new Migrations().migrationStrategy(mode).migrate(Flyway.configure().dataSource(login).locations("classpath:db/migration").load());
    }

    @Test
    void theAppStartsOnlyOnTheSchemaItWasBuiltFor() {
        try (OwnDatabase database = ownDatabase("it_migrations")) {
            DataSource app = database.as(APP, APP_PASSWORD);
            assertThatThrownBy(() -> start(app, Migrations.Mode.CHECK)).as("an empty database").isInstanceOf(FlywayValidateException.class);

            database.migrate("--spring.flyway.target=7");   // the version before: its login did not exist yet
            assertThatThrownBy(() -> start(database.asOwner(), Migrations.Mode.CHECK)).as("an old schema").isInstanceOf(FlywayValidateException.class);

            database.migrate();
            assertThatCode(() -> start(app, Migrations.Mode.CHECK)).doesNotThrowAnyException();
            database.migrate();   // a second time changes nothing

            JdbcClient jdbc = JdbcClient.create(app);
            assertThat(jdbc.sql("SELECT count(*) FROM flyway_schema_history WHERE success").query(Integer.class).single()).isGreaterThanOrEqualTo(9);
            jdbc.sql("SELECT ensure_trip_partitions()").query(Integer.class).single();   // the one thing about tables it may do
            for (String no : new String[]{"DROP TABLE users", "ALTER TABLE ledger_entries DISABLE TRIGGER ALL", "UPDATE ledger_entries SET entry_id = entry_id", "DELETE FROM users",
                    "DELETE FROM admin_audit_log", "TRUNCATE trips", "CREATE TABLE mine (x int)", "DELETE FROM flyway_schema_history", "UPDATE key_fingerprints SET fingerprint = repeat('0', 64)",
                    "SELECT pg_read_file('/etc/passwd')", "COPY users TO PROGRAM 'cat'"}) {
                assertThatThrownBy(() -> jdbc.sql(no).update()).as(no).isInstanceOf(DataAccessException.class).hasMessageMatching("(?s).*(permission denied|must be owner).*");
            }
        }
    }

    /** A schema newer than the app is what every pod sees while a new version is rolled out. */
    @Test
    void aNewerSchemaIsNoReasonToStop() {
        try (OwnDatabase database = ownDatabase("it_newer")) {
            database.migrate();
            JdbcClient.create(database.asOwner()).sql("""
                    INSERT INTO flyway_schema_history (installed_rank, version, description, type, script, checksum, installed_by, execution_time, success)
                    VALUES (99, '99', 'of the next version', 'SQL', 'V99__of_the_next_version.sql', 1, 'x', 1, true)""").update();
            assertThatCode(() -> start(database.as(APP, APP_PASSWORD), Migrations.Mode.CHECK)).doesNotThrowAnyException();
        }
    }
}
