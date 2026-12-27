package com.uber.common.db;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Who changes the schema. {@code uber.migrations} is
 * <ul>
 *   <li>{@code check} in production: the app only looks whether the schema is the one it was
 *       built for, with its own login, and does not start on an older one. The change itself
 *       was made before, by {@link Migrate}, with a login that no running app has;</li>
 *   <li>{@code run} on a laptop and in tests: the app brings the schema up to date first.</li>
 * </ul>
 */
@Configuration
class Migrations {

    enum Mode { CHECK, RUN }

    @Bean
    FlywayMigrationStrategy migrationStrategy(@Value("${uber.migrations}") Mode mode) {
        // A newer schema than ours is fine: the next version is being rolled out, and every migration only adds.
        return flyway -> {
            if (mode == Mode.RUN) {
                flyway.migrate();
            } else {
                flyway.validate();
            }
        };
    }
}
