package com.uber.pricing;

import com.uber.routing.Route;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * What one kind of car costs in one city, in the smallest unit of the currency
 * (paise). Whole numbers all the way: floating point would make the same trip
 * cost 1 paisa more or less depending on the order of the additions.
 */
public record Fare(
        @Min(0) @Max(1_000_000) long base,
        @Min(0) @Max(1_000_000) long perKm,
        @Min(0) @Max(1_000_000) long perMinute,
        @Min(1) @Max(1_000_000) long minimum) {

    /**
     * (base + distance + time) x surge, at least the minimum, to the nearest multiple of {@code rounding}.
     *
     * @param surgePercent 100 = normal price, 140 = 1.4x
     */
    long amount(Route route, int surgePercent, long rounding) {
        // In 1/60,000 paise, so that meters and seconds need no division before the end.
        long exact = base * 60_000 + perKm * route.distanceMeters() * 60 + perMinute * route.durationSeconds() * 1_000;
        long surged = roundedDivision(exact * surgePercent, 60_000L * 100);
        return roundedDivision(Math.max(surged, minimum), rounding) * rounding;
    }

    private static long roundedDivision(long value, long divisor) {
        return (value + divisor / 2) / divisor;
    }
}
