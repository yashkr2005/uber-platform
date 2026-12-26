package com.uber.common.kafka;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Starts the Kafka listeners in the background, again and again until it works.
 *
 * <p>Left to Spring, they start with the app, and the app does not start without
 * them: when Kafka is down its name often cannot be resolved (a stopped
 * container, a Kubernetes service without ready pods), and that ends the start of
 * the whole program. A deploy during a Kafka outage would take down logins,
 * prices and trips, which do not need Kafka to answer. Hence
 * {@code spring.kafka.listener.auto-startup: false} and this class.
 *
 * <p>Only the first start needs help. A listener that ran once reconnects by itself.
 */
@Component
@ConditionalOnProperty(name = "uber.kafka.listeners-enabled", matchIfMissing = true)
class ListenerStarter {

    private static final Logger log = LoggerFactory.getLogger(ListenerStarter.class);

    private final KafkaListenerEndpointRegistry registry;
    private final ApplicationContext app;
    private final Set<String> started = new HashSet<>();
    private final Set<String> reported = new HashSet<>();
    private boolean closed;

    ListenerStarter(KafkaListenerEndpointRegistry registry, ApplicationContext app) {
        this.registry = registry;
        this.app = app;
    }

    @Scheduled(fixedDelay = 5, timeUnit = TimeUnit.SECONDS)
    synchronized void startMissing() {
        for (MessageListenerContainer listener : registry.getListenerContainers()) {
            String id = listener.getListenerId();
            if (closed || started.contains(id)) {
                continue;
            }
            try {
                listener.start();
                started.add(id);
                log.atInfo().addKeyValue("listener", id).log("kafka_listener_started");
            } catch (KafkaException | org.apache.kafka.common.KafkaException e) {
                listener.stop();   // it counts itself as running from the moment it tried
                if (reported.add(id)) {   // once, not every 5 s
                    log.atWarn().addKeyValue("listener", id).addKeyValue("error", rootCause(e).getClass().getSimpleName())
                            .log("kafka_listener_not_started_will_retry");
                }
            }
        }
    }

    /** A pod that stops ends its listeners first; none of them may be started again after that. */
    @EventListener
    synchronized void onClose(ContextClosedEvent event) {
        closed |= event.getApplicationContext() == app;
    }

    private static Throwable rootCause(Throwable e) {
        while (e.getCause() != null) {
            e = e.getCause();
        }
        return e;
    }
}
