package com.uber.trip;

import java.util.Map;
import java.util.Set;

import static com.uber.trip.Party.DRIVER;
import static com.uber.trip.Party.RIDER;
import static com.uber.trip.Party.SYSTEM;

/** The states of a trip, as in the column trips.status, and who may lead it from one to the next. */
public enum TripStatus {
    /** Looking for a driver. */
    REQUESTED,
    /** A driver has accepted and is on the way. */
    DRIVER_ASSIGNED,
    /** The driver waits at the pickup. */
    DRIVER_ARRIVED,
    /** The rider's PIN was right; the ride has started. */
    IN_PROGRESS,
    COMPLETED,
    CANCELLED;

    /**
     * Every legal step. What is not here is refused: a rider cannot complete a trip,
     * nobody can start one before the driver has arrived, and an ended trip never
     * changes again. A ride that has started is only cancelled by us (support),
     * because the rider sits in the car. We can also complete it, when the phone of a
     * driver who has done the ride is broken.
     */
    private static final Map<TripStatus, Map<TripStatus, Set<Party>>> STEPS = Map.of(
            REQUESTED, Map.of(
                    DRIVER_ASSIGNED, Set.of(DRIVER),
                    CANCELLED, Set.of(RIDER, SYSTEM)),
            DRIVER_ASSIGNED, Map.of(
                    DRIVER_ARRIVED, Set.of(DRIVER),
                    CANCELLED, Set.of(RIDER, DRIVER, SYSTEM)),
            DRIVER_ARRIVED, Map.of(
                    IN_PROGRESS, Set.of(DRIVER),
                    CANCELLED, Set.of(RIDER, DRIVER, SYSTEM)),
            IN_PROGRESS, Map.of(
                    COMPLETED, Set.of(DRIVER, SYSTEM),
                    CANCELLED, Set.of(SYSTEM)));

    public boolean allows(TripStatus next, Party who) {
        return STEPS.getOrDefault(this, Map.of()).getOrDefault(next, Set.of()).contains(who);
    }

    public boolean ended() {
        return this == COMPLETED || this == CANCELLED;
    }
}
