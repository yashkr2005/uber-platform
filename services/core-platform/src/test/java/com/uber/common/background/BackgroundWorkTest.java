package com.uber.common.background;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class BackgroundWorkTest {

    private final ApplicationContextRunner app = new ApplicationContextRunner().withUserConfiguration(BackgroundWork.class, Jobs.class);

    static class Stuck {
        final CountDownLatch started = new CountDownLatch(1);

        @Scheduled(fixedDelay = 1)
        void run() throws InterruptedException {
            started.countDown();
            Thread.sleep(2_000);
        }
    }

    static class Quick {
        final AtomicInteger runs = new AtomicInteger();

        @Scheduled(fixedDelay = 5)
        void run() {
            runs.incrementAndGet();
        }
    }

    @Configuration
    static class Jobs {
        @Bean
        Stuck stuck() {
            return new Stuck();
        }

        @Bean
        Quick quick() {
            return new Quick();
        }
    }

    /** Kafka does not answer, so the outbox waits: drivers are searched all the same. */
    @Test
    void aStuckJobHoldsUpNobodyElse() {
        app.run(context -> {
            assertThat(context.getBean(Stuck.class).started.await(5, TimeUnit.SECONDS)).isTrue();
            int before = context.getBean(Quick.class).runs.get();
            Thread.sleep(500);
            assertThat(context.getBean(Quick.class).runs.get() - before).isGreaterThan(10);
        });
    }

    @Test
    void aCommandThatEndsAtOnceTakesNoWork() {
        app.withPropertyValues("uber.background-work=false").run(context -> {
            Thread.sleep(200);
            assertThat(context.getBean(Quick.class).runs.get()).isZero();
        });
    }
}
