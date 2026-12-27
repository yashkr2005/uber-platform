package com.uber.safety;

import com.uber.grpc.dispatch.v1.RideCheckReason;

/** What somebody has to look at. */
public enum CaseKind {

    /** Rider or driver has asked for help. */
    HELP(true, null),
    /** A hard impact, and then nothing moved. */
    POSSIBLE_CRASH(true, RideCheckReason.RIDE_CHECK_REASON_POSSIBLE_CRASH),
    /** The car gets further away from the destination. */
    ROUTE_LEFT(true, RideCheckReason.RIDE_CHECK_REASON_ROUTE_DEVIATION),
    /** The car does not move, and it is not at the destination. */
    LONG_STOP(true, RideCheckReason.RIDE_CHECK_REASON_LONG_STOP),
    /** The driver's phone says nothing any more during a ride. */
    NO_SIGNAL(true, RideCheckReason.RIDE_CHECK_REASON_DRIVER_SILENT),

    // Not urgent. Each is a question for a person, never a verdict: all of them happen to honest people too.

    /** The same rider and driver again and again. */
    SAME_PAIR(false, null),
    /** Paid, but the car never left. */
    NO_MOVEMENT(false, null),
    /** Ended far away from the destination. */
    ENDED_ELSEWHERE(false, null),
    /** Faster than a car can drive. */
    TOO_FAST(false, null);

    /** Somebody may be in danger. */
    final boolean urgent;
    /** What the rider is asked about; null: they are not asked. */
    final RideCheckReason question;

    CaseKind(boolean urgent, RideCheckReason question) {
        this.urgent = urgent;
        this.question = question;
    }
}
