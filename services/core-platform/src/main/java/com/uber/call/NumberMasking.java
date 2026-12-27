package com.uber.call;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * A service that connects two phones through a number of its own, so that neither side
 * sees the number of the other. Providers of this cost money; {@link StandInNumbers}
 * takes their place until there is one.
 */
interface NumberMasking {

    /** @param number to be dialled by either of the two; whoever else dials it reaches nobody */
    record Line(String number, Instant until) {
    }

    /**
     * @param tripId asked again for the same trip, it is the same line, for longer
     * @throws RuntimeException if there is none now
     */
    Line connect(UUID tripId, String riderPhone, String driverPhone, Duration validFor);
}
