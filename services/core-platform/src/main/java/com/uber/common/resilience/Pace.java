package com.uber.common.resilience;

import java.time.Duration;

/**
 * How many jobs may run at the same time, learned from how the last ones went.
 *
 * <p>After an outage or a start, everything that has waited is due at once. Fifty jobs
 * together were too much for a program that had just started: all of them timed out, the
 * circuit breaker opened, and when it closed five seconds later the same fifty came
 * again. Riders waited two minutes for a search that takes 40 ms, although nothing was
 * broken any more.
 *
 * <p>So it begins with a few. Each job that is done quickly makes room for one more, so
 * the number doubles from round to round; slow ones only add one per round, and a failure
 * halves it. TCP finds out in the same way how much a line can carry.
 */
public final class Pace {

    private static final int LEAST = 4;   // so many always try, or nobody would notice that it works again

    private final int most;
    private final long quick;
    private double now;

    /** @param quick a job that takes no longer than this shows that there is room for more */
    public Pace(int most, Duration quick) {
        this.most = most;
        this.quick = quick.toNanos();
        this.now = Math.min(LEAST, most);
    }

    public synchronized int allowed() {
        return (int) now;
    }

    public synchronized void worked(long nanos) {
        now = Math.min(most, now + (nanos <= quick ? 1 : 1 / now));
    }

    public synchronized void failed() {
        now = Math.max(Math.min(LEAST, most), now / 2);
    }
}
