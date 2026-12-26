package com.uber.trip;

import java.util.Set;

import static com.uber.trip.Party.DRIVER;
import static com.uber.trip.Party.RIDER;
import static com.uber.trip.Party.SYSTEM;

/**
 * Why a trip was cancelled, and who can say so. A list and no free text: a reason
 * travels through Kafka to other services, and people write names and phone numbers
 * into text fields.
 */
public enum CancelReason {
    CHANGED_MIND(RIDER),
    WAITED_TOO_LONG(RIDER),
    WRONG_ADDRESS(RIDER),
    DRIVER_ASKED(RIDER),
    RIDER_NOT_THERE(DRIVER),
    RIDER_ASKED(DRIVER),
    VEHICLE_PROBLEM(DRIVER),
    TOO_FAR(DRIVER),
    OTHER(RIDER, DRIVER),
    NO_DRIVER_FOUND(SYSTEM),
    ENDED_BY_SUPPORT(SYSTEM);

    private final Set<Party> usedBy;

    CancelReason(Party... usedBy) {
        this.usedBy = Set.of(usedBy);
    }

    public boolean isFor(Party who) {
        return usedBy.contains(who);
    }
}
