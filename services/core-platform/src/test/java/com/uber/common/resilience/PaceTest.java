package com.uber.common.resilience;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class PaceTest {

    private static final long QUICK = Duration.ofMillis(20).toNanos();
    private static final long SLOW = Duration.ofMillis(900).toNanos();

    private final Pace pace = new Pace(50, Duration.ofMillis(300));

    /** One round: as many jobs as are allowed, all with the same result. */
    private void round(long nanos) {
        for (int jobs = pace.allowed(); jobs > 0; jobs--) {
            pace.worked(nanos);
        }
    }

    @Test
    void startsWithAFewAndDoublesWhileAllGoesWell() {
        assertThat(pace.allowed()).isEqualTo(4);
        round(QUICK);
        assertThat(pace.allowed()).isEqualTo(8);
        round(QUICK);
        round(QUICK);
        round(QUICK);
        round(QUICK);
        assertThat(pace.allowed()).as("never more than the most").isEqualTo(50);
    }

    @Test
    void slowJobsAddOnlyOnePerRound() {
        round(SLOW);
        round(SLOW);
        assertThat(pace.allowed()).isBetween(5, 6);
    }

    @Test
    void aFailureHalvesItButAFewAlwaysTry() {
        for (int i = 0; i < 6; i++) {
            round(QUICK);
        }
        pace.failed();
        assertThat(pace.allowed()).isEqualTo(25);
        for (int i = 0; i < 100; i++) {
            pace.failed();
        }
        assertThat(pace.allowed()).isEqualTo(4);
        assertThat(new Pace(1, Duration.ofMillis(300)).allowed()).as("never more than the most").isEqualTo(1);
    }

    /**
     * What happened after a restart: 200 riders wait, and more than 20 jobs at once are too
     * much for a program that has just started. Then all of that round fail.
     */
    @Test
    void whoeverHasWaitedIsServedSoon() {
        int waiting = 200, rounds = 0;
        while (waiting > 0 && rounds < 100) {
            int jobs = Math.min(waiting, pace.allowed());
            for (int i = 0; i < jobs; i++) {
                if (jobs <= 20) {
                    pace.worked(QUICK);
                } else {
                    pace.failed();
                }
            }
            waiting -= jobs <= 20 ? jobs : 0;
            rounds++;
        }
        assertThat(rounds).as("with 50 at once it would never end").isLessThan(30);
    }
}
