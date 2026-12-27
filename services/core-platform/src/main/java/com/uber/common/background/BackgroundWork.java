package com.uber.common.background;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Runs every @Scheduled job of the app: reading Kafka, publishing events, looking
 * for drivers, calculating surge.
 *
 * <p>With {@code uber.background-work: false} none of them runs. That is for the
 * commands that start the app, do one thing and end ({@code make admin-create}): a
 * program that lives for five seconds must not take work it cannot finish.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "uber.background-work", matchIfMissing = true)
class BackgroundWork {

    /**
     * Each job has a thread. Spring's own scheduler for virtual threads runs all
     * jobs with a fixed delay on a single one: while the outbox waits ten seconds
     * for a Kafka that does not answer, nobody would look for drivers.
     */
    @Bean
    ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(32);   // more than there are jobs; ScheduledJobsIT counts them
        scheduler.setThreadNamePrefix("job-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(15);
        return scheduler;
    }
}
