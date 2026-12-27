package com.uber.common.resilience;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * Do the rides that are going on get what they need? If not, hardly any new one may begin.
 *
 * <p>Two places can tell: a request of somebody on a ride had to wait for its turn (RequestLimit),
 * or a trip was looked at later than it should have been (Dispatcher). The second one matters as
 * much: a booking is answered in milliseconds, and the search for a driver is work that
 * comes afterwards. In a load test with twice as many bookings as the computer could handle, all were
 * accepted that found a place, half of the riders waited longer than 24 s for the first driver to
 * be asked, and one ride in five got to its end.
 *
 * <p>It holds for a second after the last sign. Then a few more may begin, and if that was too
 * much, it shows at once.
 */
@Component
public class Rush {

    private final long lasts;
    private final LongSupplier clock;
    private volatile long until;

    @Autowired
    public Rush() {
        this(Duration.ofSeconds(1), System::nanoTime);
    }

    public Rush(Duration lasts, LongSupplier clock) {
        this.lasts = lasts.toNanos();
        this.clock = clock;
        this.until = clock.getAsLong();
    }

    /** Somebody on a ride had to wait. */
    public void felt() {
        until = clock.getAsLong() + lasts;
    }

    public boolean isOn() {
        return until - clock.getAsLong() > 0;
    }
}
