package com.uber.trip;

import com.uber.pricing.PricingProperties;
import com.uber.pricing.VehicleTier;
import com.uber.routing.GeoPoint;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class CancellationFeesTest {

    private static final Instant ACCEPTED = Instant.parse("2026-12-27T10:00:00Z");
    private static final int ETA = 240;

    private final CancellationFees fees = new CancellationFees(
            new PricingProperties(null, null, Map.of("BLR", new PricingProperties.City("INR", 100, 3_000, Map.of()))),
            new TripProperties("key", List.of(), Duration.ofMinutes(3),
                    new TripProperties.Cancellation(Duration.ofMinutes(3), Duration.ofMinutes(5), Duration.ofMinutes(5), 300)));

    private static Trip trip(Instant assignedAt, Instant arrivedAt) {
        return new Trip(UUID.randomUUID(), ACCEPTED.minusSeconds(20), UUID.randomUUID(), UUID.randomUUID(), "BLR", VehicleTier.MINI,
                arrivedAt == null ? TripStatus.DRIVER_ASSIGNED : TripStatus.DRIVER_ARRIVED, 0, 0, 0, 0, "INR", 24_500, null, BigDecimal.ONE,
                assignedAt, arrivedAt, null, null, null, null, null, 1);
    }

    private long rider(Trip trip, int secondsAfterAccepted) {
        return fees.fee(trip, Party.RIDER, CancelReason.CHANGED_MIND, ETA, trip.arrivedAt(), ACCEPTED.plusSeconds(secondsAfterAccepted));
    }

    @Test
    void theRiderPaysAfterThreeMinutesUnlessTheDriverIsLate() {
        assertThat(fees.fee(trip(null, null), Party.RIDER, CancelReason.WAITED_TOO_LONG, null, null, ACCEPTED.plusSeconds(500))).as("no driver yet").isZero();
        Trip onTheWay = trip(ACCEPTED, null);
        assertThat(rider(onTheWay, 180)).isZero();
        assertThat(rider(onTheWay, 181)).isEqualTo(3_000);
        assertThat(rider(onTheWay, ETA + 300)).as("late, but not yet by five minutes").isEqualTo(3_000);
        assertThat(rider(onTheWay, ETA + 301)).as("nobody pays for a driver who does not come").isZero();
        assertThat(rider(trip(ACCEPTED, ACCEPTED.plusSeconds(600)), 700)).as("came late, but is there").isEqualTo(3_000);
        assertThat(fees.fee(trip(ACCEPTED, ACCEPTED.plusSeconds(200)), Party.RIDER, CancelReason.WAITED_TOO_LONG, ETA, null, ACCEPTED.plusSeconds(700)))
                .as("says to be there, and is not: still late").isZero();
        assertThat(fees.freeUntil(onTheWay)).isEqualTo(ACCEPTED.plusSeconds(180));
    }

    @Test
    void theDriverGetsItOnlyForWaiting() {
        Trip arrived = trip(ACCEPTED, ACCEPTED.plusSeconds(200));
        assertThat(fees.fee(arrived, Party.DRIVER, CancelReason.RIDER_NOT_THERE, ETA, arrived.arrivedAt(), ACCEPTED.plusSeconds(499))).isZero();
        assertThat(fees.fee(arrived, Party.DRIVER, CancelReason.RIDER_NOT_THERE, ETA, arrived.arrivedAt(), ACCEPTED.plusSeconds(500))).isEqualTo(3_000);
        for (CancelReason reason : CancelReason.values()) {
            if (reason != CancelReason.RIDER_NOT_THERE) {
                assertThat(fees.fee(arrived, Party.DRIVER, reason, ETA, arrived.arrivedAt(), ACCEPTED.plusSeconds(5_000))).as(reason.name()).isZero();
            }
            assertThat(fees.fee(arrived, Party.SYSTEM, reason, ETA, arrived.arrivedAt(), ACCEPTED.plusSeconds(5_000))).as("by us: " + reason).isZero();
        }
        assertThat(fees.fee(arrived, Party.DRIVER, CancelReason.RIDER_NOT_THERE, ETA, null, ACCEPTED.plusSeconds(5_000)))
                .as("nobody there, says a driver who was never there either").isZero();
    }

    @Test
    void nearIsAcrossTheCrossingAndNotInTheNextStreet() {
        GeoPoint pickup = new GeoPoint(12.9716, 77.5946);
        assertThat(fees.isNear(pickup, pickup)).isTrue();
        assertThat(fees.isNear(new GeoPoint(12.9716 + 290 / 111_195.0, 77.5946), pickup)).isTrue();
        assertThat(fees.isNear(new GeoPoint(12.9716 + 310 / 111_195.0, 77.5946), pickup)).isFalse();
    }
}
