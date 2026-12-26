package com.uber.routing;

import com.uber.common.resilience.CircuitBreakers;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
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
        @Valid @NotNull CircuitBreakers.Settings circuitBreaker) {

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
