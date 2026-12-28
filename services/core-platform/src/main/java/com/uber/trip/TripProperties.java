package com.uber.trip;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMax;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.util.List;

/**
 * Settings under {@code uber.trips} (application.yml).
 *
 * @param pinKey       at least 32 random bytes in base64; whoever has it can calculate every ride PIN
 * @param pinOtherKeys accepted too, while the key is being changed (docs/KEYS.md)
 * @param searchTime   how long a driver is searched before the trip ends with NO_DRIVER_FOUND
 * @param cancellation when a cancelled trip costs the rider something, see {@link CancellationFees}
 */
@ConfigurationProperties("uber.trips")
@Validated
public record TripProperties(@NotBlank String pinKey, @NotNull List<String> pinOtherKeys, @NotNull @DurationMin(seconds = 1) @DurationMax(minutes = 15) Duration searchTime,
                             @Valid @NotNull Cancellation cancellation) {

    /**
     * @param freeFor     so long after a driver has accepted, the rider can cancel for free
     * @param lateAfter   the driver is so much later than promised: free again
     * @param driverWaits so long a driver waits at the pickup before a rider who is not there owes the fee
     * @param nearMeters  so near to the pickup a driver has to be for that
     */
    public record Cancellation(@NotNull Duration freeFor, @NotNull Duration lateAfter, @NotNull Duration driverWaits, @Min(20) @Max(5_000) int nearMeters) {
    }

    /** Without the key: settings end up in logs. */
    @Override
    public String toString() {
        return "TripProperties[searchTime=" + searchTime + "]";
    }
}
