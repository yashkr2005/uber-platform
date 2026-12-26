package com.uber.routing;

import com.uber.common.resilience.CircuitBreakers;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.hibernate.validator.constraints.time.DurationMax;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.time.Duration;

/** Settings under {@code uber.routing} (application.yml). */
@ConfigurationProperties("uber.routing")
@Validated
public record RoutingProperties(
        @NotNull URI osrmUrl,
        /* For the whole call: connecting, waiting and reading the answer. */
        @NotNull @DurationMin(millis = 10) @DurationMax(seconds = 1) Duration timeout,
        /* Calls to OSRM at the same time; more are answered with an estimate. */
        @Positive int maxConcurrent,
        /* A point farther than this from any road has no route. */
        @Positive int snapMeters,
        @Valid @NotNull Area area,
        /* The city of this map; its fares are under uber.pricing.cities. */
        @NotNull @Pattern(regexp = "[A-Z][A-Z0-9_]{1,31}") String city,
        @Valid @NotNull Cache cache,
        @Valid @NotNull CircuitBreakers.Settings circuitBreaker) {

    /** How long an answer of OSRM is used again: in this pod's memory, then in Redis for all pods. */
    public record Cache(@NotNull @DurationMin(millis = 1) Duration memory, @Positive int memoryEntries,
                        @NotNull @DurationMin(seconds = 1) Duration redis,
                        /* A slow Redis must not hold up a route that OSRM knows in 5 ms. */
                        @NotNull @DurationMin(millis = 1) Duration redisWait) {
    }

    /** Where rides are offered: the box the map was cut to (infra/osrm/setup-osrm.sh). */
    public record Area(double west, double south, double east, double north) {

        public Area {
            if (!(west < east && south < north)) {
                throw new IllegalArgumentException("uber.routing.area: west must be below east, south below north");
            }
        }

        GeoPoint middle() {
            return new GeoPoint((south + north) / 2, (west + east) / 2);
        }

        boolean contains(GeoPoint p) {
            return p.lng() >= west && p.lng() <= east && p.lat() >= south && p.lat() <= north;
        }
    }
}
