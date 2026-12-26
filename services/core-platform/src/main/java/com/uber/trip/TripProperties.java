package com.uber.trip;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMax;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Settings under {@code uber.trips} (application.yml).
 *
 * @param pinKey     at least 32 random bytes in base64; whoever has it can calculate every ride PIN
 * @param searchTime how long a driver is searched before the trip ends with NO_DRIVER_FOUND
 */
@ConfigurationProperties("uber.trips")
@Validated
public record TripProperties(@NotBlank String pinKey, @NotNull @DurationMin(seconds = 1) @DurationMax(minutes = 15) Duration searchTime) {

    /** Without the key: settings end up in logs. */
    @Override
    public String toString() {
        return "TripProperties[searchTime=" + searchTime + "]";
    }
}
