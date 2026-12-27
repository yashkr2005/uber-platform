package com.uber.safety;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Settings under {@code uber.safety}.
 *
 * @param answerWithin      so long a rider has to say that all is well; then somebody of ours looks
 * @param answerWithinCrash the same after a possible crash
 * @param pause             after a case was closed, the same question is not asked again for so long
 * @param silentAfter       no position during a ride for so long
 * @param opsMail           gets a mail when somebody has to look; empty: nobody does, the alert in Prometheus remains
 */
@Validated
@ConfigurationProperties("uber.safety")
public record SafetyProperties(
        @Valid @NotNull Checks checks,
        @NotNull Duration answerWithin,
        @NotNull Duration answerWithinCrash,
        @NotNull Duration pause,
        @NotNull Duration silentAfter,
        @NotNull String opsMail,
        @Valid @NotNull Signals signals) {

    /**
     * When a ride is not as it should be; see {@link RideMonitor}.
     *
     * @param stopMeters        within so many metres the car counts as standing
     * @param arrivedMeters     so near the destination it may stand as long as it likes
     * @param offRouteMeters    so far from the line is "somewhere else"; less would be a parallel street or bad GPS
     * @param offRouteFor       ... for so long, before the map is asked
     * @param detourMeters      the way may get longer by so much ...
     * @param detourPercent     ... or by this share of what was left, whichever is more
     * @param impactG           an impact the phone has felt, in multiples of gravity
     * @param drivingMps        so fast is driving; a phone that falls down at a red light is no crash
     * @param stillAfterImpact  the car stands for so long after an impact
     * @param silentAfterImpact or says nothing for so long
     */
    public record Checks(@Positive int stopMeters, @NotNull Duration longStop, @Positive int arrivedMeters,
                         @Positive int offRouteMeters, @NotNull Duration offRouteFor, @Positive int detourMeters, @Min(0) @Max(100) int detourPercent,
                         @Positive double impactG, @Positive double drivingMps, @NotNull Duration stillAfterImpact, @NotNull Duration silentAfterImpact) {
    }

    /**
     * What makes a finished trip worth a look; see {@link TripSignals}.
     *
     * @param pairTrips      so many trips of the same two people within a day
     * @param standingMeters start and end are closer together than this ...
     * @param minMeters      ... although the trip was at least so long
     * @param elsewhereMeters the trip ended so far from its destination
     * @param maxMps         faster than this, in a straight line
     */
    public record Signals(@Min(2) int pairTrips, @Positive int standingMeters, @Positive int minMeters, @Positive int elsewhereMeters,
                          @Positive double maxMps) {
    }
}
