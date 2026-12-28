package com.uber.trip;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

class TripStatusTest {

    /** Written out by hand, not derived from the code: all other of the 108 combinations must be refused. */
    private static final Set<String> LEGAL = Set.of(
            "REQUESTED > DRIVER_ASSIGNED by DRIVER",
            "REQUESTED > CANCELLED by RIDER",
            "REQUESTED > CANCELLED by SYSTEM",
            "DRIVER_ASSIGNED > DRIVER_ARRIVED by DRIVER",
            "DRIVER_ASSIGNED > CANCELLED by RIDER",
            "DRIVER_ASSIGNED > CANCELLED by DRIVER",
            "DRIVER_ASSIGNED > CANCELLED by SYSTEM",
            "DRIVER_ARRIVED > IN_PROGRESS by DRIVER",
            "DRIVER_ARRIVED > CANCELLED by RIDER",
            "DRIVER_ARRIVED > CANCELLED by DRIVER",
            "DRIVER_ARRIVED > CANCELLED by SYSTEM",
            "IN_PROGRESS > COMPLETED by DRIVER",
            "IN_PROGRESS > COMPLETED by SYSTEM",
            "IN_PROGRESS > CANCELLED by SYSTEM");

    @Test
    void onlyTheStepsOfTheTableArePossible() {
        Set<String> allowed = new TreeSet<>();
        int tried = 0;
        for (TripStatus from : TripStatus.values()) {
            for (TripStatus to : TripStatus.values()) {
                for (Party who : Party.values()) {
                    tried++;
                    if (from.allows(to, who)) {
                        allowed.add(from + " > " + to + " by " + who);
                    }
                }
            }
        }
        assertThat(tried).isEqualTo(108);
        assertThat(allowed).containsExactlyInAnyOrderElementsOf(LEGAL);
    }

    @Test
    void everyReasonBelongsToSomebody() {
        for (CancelReason reason : CancelReason.values()) {
            assertThat(reason.name()).as("fits into trips.cancellation_reason").hasSizeLessThanOrEqualTo(64);
            assertThat(reason.isFor(Party.SYSTEM)).as("a person cannot claim to be us: " + reason)
                    .isNotEqualTo(reason.isFor(Party.RIDER) || reason.isFor(Party.DRIVER));
        }
    }
}
