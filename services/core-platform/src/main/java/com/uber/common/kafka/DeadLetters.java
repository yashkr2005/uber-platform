package com.uber.common.kafka;

import com.uber.common.resilience.Outages;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.kafka.autoconfigure.ConcurrentKafkaListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.ContainerCustomizer;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer.HeaderNames.HeadersToAdd;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.micrometer.KafkaListenerObservation.DefaultKafkaListenerObservationConvention;
import org.springframework.kafka.support.micrometer.KafkaRecordReceiverContext;
import org.springframework.util.backoff.ExponentialBackOff;

import java.nio.charset.StandardCharsets;

/**
 * What happens to a record that a listener cannot process.
 *
 * <p>Without this, one bad record would be read again for ever and everything
 * behind it would wait. Instead it is tried again after 1, 2 and 4 seconds and then
 * moved to {@code <topic>.DLT}, the dead-letter topic, so that the queue goes on.
 * {@link NeverWorks} skips the waiting. After the cause is fixed, {@code make
 * dlt-replay} sends the records again.
 *
 * <p>An outage is different. While Postgres or Redis is away, no record works, and
 * moving them all would only make a second queue that somebody has to empty by hand.
 * So the listener waits until they are back, however long that takes.
 *
 * <p>Several readers share a topic, and its dead-letter topic too: a record that two of
 * them cannot read is there twice. When it is sent again, each copy is only for the reader
 * that failed ({@link #ONLY_FOR}). Otherwise both would read both, and a record that is
 * still broken would double with every replay.
 *
 * <p>For listeners with {@code containerFactory = DeadLetters.FACTORY}. Not for
 * positions of drivers: the next one comes within seconds.
 */
@Configuration
public class DeadLetters {

    private static final Logger log = LoggerFactory.getLogger(DeadLetters.class);
    public static final String FACTORY = "deadLetterListeners";
    static final String SUFFIX = ".DLT";
    /** Header with a consumer group: all others skip the record. */
    static final String ONLY_FOR = "only-for";

    /** Thrown by a listener for a record that no retry can help: unreadable, or without a trip. */
    public static class NeverWorks extends RuntimeException {
        public NeverWorks(String message) {
            super(message, null, false, false);
        }
    }

    @Bean(FACTORY)
    ConcurrentKafkaListenerContainerFactory<Object, Object> deadLetterListeners(
            ConcurrentKafkaListenerContainerFactoryConfigurer configurer, ConsumerFactory<Object, Object> consumers,
            KafkaTemplate<?, ?> kafka, ContainerCustomizer<Object, Object, ConcurrentMessageListenerContainer<Object, Object>> threads) {
        ConcurrentKafkaListenerContainerFactory<Object, Object> factory = new ConcurrentKafkaListenerContainerFactory<>();
        configurer.configure(factory, consumers);
        factory.setContainerCustomizer(threads);
        factory.setCommonErrorHandler(errorHandler(kafka));
        factory.getContainerProperties().setObservationEnabled(true);   // goes on in the trace that the record names
        factory.getContainerProperties().setObservationConvention(new DefaultKafkaListenerObservationConvention() {
            /** Several read the same topic, and a trace has to say which of them this is. */
            @Override
            public String getContextualName(KafkaRecordReceiverContext record) {
                return record.getGroupId() + " reads " + record.getSource();
            }
        });
        factory.setRecordInterceptor((record, consumer) -> {
            Header only = record.headers().lastHeader(ONLY_FOR);
            boolean ours = only == null || new String(only.value(), StandardCharsets.UTF_8).equals(consumer.groupMetadata().groupId());
            return ours ? record : null;   // null: done, without asking the listener
        });
        return factory;
    }

    private static DefaultErrorHandler errorHandler(KafkaTemplate<?, ?> kafka) {
        // The same partition number: a DLT has as many partitions as its topic.
        DeadLetterPublishingRecoverer toDlt = new DeadLetterPublishingRecoverer(kafka,
                (record, e) -> new org.apache.kafka.common.TopicPartition(record.topic() + SUFFIX, record.partition()));
        // By default the whole stack trace travels along, with messages that can hold SQL and user data.
        // What failed is enough: the rest is in the log, at the time given by the original timestamp.
        toDlt.excludeHeader(HeadersToAdd.EXCEPTION, HeadersToAdd.EX_CAUSE, HeadersToAdd.EX_MSG, HeadersToAdd.EX_STACKTRACE);
        toDlt.setAppendOriginalHeaders(false);

        ExponentialBackOff threeTimes = new ExponentialBackOff(1000, 2);
        threeTimes.setMaxAttempts(3);
        ExponentialBackOff untilItWorks = new ExponentialBackOff(1000, 2);
        untilItWorks.setMaxInterval(10_000);
        DefaultErrorHandler handler = new DefaultErrorHandler((record, e) -> {
            toDlt.accept(record, e);
            Throwable cause = e.getCause() == null ? e : e.getCause();
            log.atError().addKeyValue("topic", record.topic()).addKeyValue("partition", record.partition())
                    .addKeyValue("offset", record.offset()).addKeyValue("error", cause.getClass().getSimpleName())
                    .log("record_moved_to_dead_letter_topic");
        }, threeTimes);
        handler.setBackOffFunction((record, e) -> Outages.isOutage(e) ? untilItWorks : null);   // null: three times
        handler.addNotRetryableExceptions(NeverWorks.class);
        return handler;
    }
}
