package com.uber.common.kafka;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ContainerCustomizer;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;

/**
 * Every Kafka consumer has a real thread of its own.
 *
 * <p>With {@code spring.threads.virtual.enabled} they would run on virtual threads, like the requests. All
 * virtual threads together share as many real ones as there are CPUs, and give one back only when they
 * wait. Kafka's client has faults in which it never waits (see {@link ListenerStarter}): two consumers
 * were enough to stop every request of a pod with two CPUs. On a thread of its own the same fault costs
 * computing time, and Linux shares that out fairly. There are fewer than twenty of them.
 */
@Configuration
class ListenerThreads {

    @Bean
    ContainerCustomizer<Object, Object, ConcurrentMessageListenerContainer<Object, Object>> aThreadForEachConsumer() {
        return listener -> listener.getContainerProperties().setListenerTaskExecutor(null);   // null: Spring makes them, named after the listener
    }
}
