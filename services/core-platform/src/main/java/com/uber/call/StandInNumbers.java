package com.uber.call;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

/**
 * Local development only: connects nobody. The numbers begin with +91 0, which no phone in
 * India has, so that nobody is called by mistake.
 */
final class StandInNumbers implements NumberMasking {

    @Override
    public Line connect(UUID tripId, String riderPhone, String driverPhone, Duration validFor) {
        return new Line(String.format(Locale.ROOT, "+910%09d", Math.floorMod(tripId.getLeastSignificantBits(), 1_000_000_000L)), Instant.now().plus(validFor));
    }
}
