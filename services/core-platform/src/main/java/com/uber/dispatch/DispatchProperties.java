package com.uber.dispatch;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMax;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.util.List;

/** Settings under {@code uber.dispatch} (application.yml). */
@ConfigurationProperties("uber.dispatch")
@Validated
public record DispatchProperties(
        /* How long a driver sees an offer. */
        @NotNull @DurationMin(seconds = 1) @DurationMax(minutes = 1) Duration offerTime,
        /* So much longer an answer is still taken: a tap in the last second needs time to get here. */
        @NotNull @DurationMax(seconds = 10) Duration offerGrace,
        /* Rings of hexagons around the pickup, near ones first; the next only if the last had too few drivers. */
        @NotEmpty List<@Min(0) @Max(10) Integer> rings,
        /* So many drivers, the nearest, are compared by driving time. */
        @Min(1) @Max(50) int candidates,
        /* Nobody there: look again after this time. */
        @NotNull @DurationMin(millis = 100) Duration retry,
        /* Trips worked on at the same time, per pod. */
        @Min(1) @Max(500) int parallel) {

    public DispatchProperties {
        rings = rings == null ? null : rings.stream().sorted().distinct().toList();
    }

    Duration offerValid() {
        return offerTime.plus(offerGrace);
    }
}
