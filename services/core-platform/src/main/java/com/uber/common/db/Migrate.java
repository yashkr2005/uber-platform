package com.uber.common.db;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;

/**
 * Brings the database up to date and ends: a step of its own before a new version is
 * started, from the same image.
 *
 * <p>Needs SPRING_FLYWAY_URL, _USER and _PASSWORD of the owner of the tables, and none of
 * the app's secrets. Starts nothing but Flyway. (No @Configuration on this class, or the
 * app itself would find and use it.)
 */
@ImportAutoConfiguration(FlywayAutoConfiguration.class)
public final class Migrate {

    public static void main(String[] args) {
        new SpringApplicationBuilder(Migrate.class).web(WebApplicationType.NONE).run(args).close();
    }
}
