package com.uber.common.background;

import com.uber.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class ScheduledJobsIT extends IntegrationTest {

    @Autowired
    ScheduledAnnotationBeanPostProcessor jobs;
    @Autowired
    ThreadPoolTaskScheduler scheduler;
    @Autowired
    Leases leases;

    /** Whoever adds more jobs than there are threads is reminded here. */
    @Test
    void everyJobHasAThread() {
        assertThat(jobs.getScheduledTasks()).hasSizeBetween(10, scheduler.getPoolSize());
    }

    /** With Spring's own scheduler for virtual threads, this one stopped all the others. */
    @Test
    void aJobThatHangsStopsNoOther() throws Exception {
        CountDownLatch end = new CountDownLatch(1);
        CountDownLatch others = new CountDownLatch(3);
        var hanging = scheduler.scheduleWithFixedDelay(() -> {
            try {
                end.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, Duration.ofMillis(10));
        var other = scheduler.scheduleWithFixedDelay(others::countDown, Duration.ofMillis(10));
        try {
            assertThat(others.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            end.countDown();
            hanging.cancel(false);
            other.cancel(false);
        }
    }

    @Test
    void aLeaseHasOneOwnerUntilItRunsOut() throws Exception {
        String name = "it-" + UUID.randomUUID();
        assertThat(leases.hold(name, "a", Duration.ofMillis(700))).isTrue();
        assertThat(leases.hold(name, "b", Duration.ofMillis(700))).isFalse();
        Thread.sleep(400);
        assertThat(leases.hold(name, "a", Duration.ofMillis(700))).as("extended").isTrue();
        Thread.sleep(400);
        assertThat(leases.hold(name, "b", Duration.ofMillis(700))).as("so it is not over yet").isFalse();
        Thread.sleep(400);
        assertThat(leases.hold(name, "b", Duration.ofMinutes(1))).as("a is dead").isTrue();
        assertThat(leases.hold(name, "a", Duration.ofMinutes(1))).as("and does not get it back").isFalse();
        leases.release(name);   // of the app, which does not own it
        assertThat(leases.hold(name, "a", Duration.ofMinutes(1))).isFalse();
    }
}
