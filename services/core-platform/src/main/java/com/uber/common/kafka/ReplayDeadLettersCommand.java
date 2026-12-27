package com.uber.common.kafka;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * Sends the records of a dead-letter topic back to where they came from, then ends
 * the program: {@code make dlt-replay TOPIC=trip.events}. To be used once the reason
 * they failed is fixed.
 *
 * <p>Takes what is in the topic when it starts, not what arrives meanwhile: a record
 * that fails again comes back here, and the command must not run in circles. The
 * place it has reached is stored in Kafka, so the next run continues there and
 * nothing is sent back twice, except when the command is killed in the middle. That
 * does no harm: consumers ignore events they have seen.
 */
@Component
@ConditionalOnProperty("uber.replay-dead-letters")
class ReplayDeadLettersCommand implements ApplicationRunner {

    private static final String GROUP = "dlt-replay";

    private final String topic;
    private final ConsumerFactory<String, String> consumers;
    private final KafkaTemplate<String, String> kafka;
    private final ApplicationContext context;

    ReplayDeadLettersCommand(@Value("${uber.replay-dead-letters}") String topic,
                             ConsumerFactory<String, String> consumers, KafkaTemplate<String, String> kafka, ApplicationContext context) {
        this.topic = topic;
        this.consumers = consumers;
        this.kafka = kafka;
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) {
        int exit = 0;
        try {
            System.out.println("Sent " + replay(consumers, kafka, topic) + " record(s) back to " + topic);
        } catch (Exception e) {
            System.out.println("Not finished: " + e.getClass().getSimpleName() + ". Run it again; it continues where it stopped.");
            exit = 1;
        }
        int code = exit;
        System.exit(SpringApplication.exit(context, () -> code));
    }

    static int replay(ConsumerFactory<String, String> consumers, KafkaTemplate<String, String> kafka, String topic) throws Exception {
        int sent = 0;
        // By default a consumer that closes also stores how far it has read, sent or not: after an error the rest would be lost.
        Properties onlyWhatIsSent = new Properties();
        onlyWhatIsSent.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        try (Consumer<String, String> dlt = consumers.createConsumer(GROUP, null, null, onlyWhatIsSent)) {
            List<PartitionInfo> infos = dlt.partitionsFor(topic + DeadLetters.SUFFIX);
            List<TopicPartition> partitions = infos.stream().map(p -> new TopicPartition(p.topic(), p.partition())).toList();
            dlt.assign(partitions);
            Map<TopicPartition, Long> ends = dlt.endOffsets(partitions);
            // Not left to auto.offset.reset: "latest" would skip everything on the first run.
            Map<TopicPartition, OffsetAndMetadata> done = dlt.committed(new HashSet<>(partitions));
            Map<TopicPartition, Long> begins = dlt.beginningOffsets(partitions);
            for (TopicPartition p : partitions) {
                OffsetAndMetadata last = done.get(p);
                dlt.seek(p, last == null ? begins.get(p) : Math.max(last.offset(), begins.get(p)));
            }
            while (partitions.stream().anyMatch(p -> dlt.position(p) < ends.get(p))) {
                ConsumerRecords<String, String> records = dlt.poll(Duration.ofSeconds(1));
                Map<TopicPartition, OffsetAndMetadata> reached = new HashMap<>();
                try {
                    for (ConsumerRecord<String, String> record : records) {
                        TopicPartition from = new TopicPartition(record.topic(), record.partition());
                        if (record.offset() >= ends.get(from)) {
                            continue;
                        }
                        kafka.send(back(record, topic)).get(15, TimeUnit.SECONDS);   // one after the other: the order stays
                        reached.put(from, new OffsetAndMetadata(record.offset() + 1));
                        sent++;
                    }
                } finally {
                    if (!reached.isEmpty()) {
                        dlt.commitSync(reached);
                    }
                }
            }
        }
        return sent;
    }

    /** As it was, without the notes about the failure, and only for the reader that failed. */
    private static ProducerRecord<String, String> back(ConsumerRecord<String, String> record, String topic) {
        ProducerRecord<String, String> back = new ProducerRecord<>(topic, record.key(), record.value());
        record.headers().forEach(h -> {
            if (!h.key().startsWith("kafka_dlt-") && !h.key().equals(DeadLetters.ONLY_FOR)) {
                back.headers().add(h);
            }
        });
        Header reader = record.headers().lastHeader(KafkaHeaders.DLT_ORIGINAL_CONSUMER_GROUP);
        if (reader != null) {
            back.headers().add(DeadLetters.ONLY_FOR, reader.value());
        }
        return back;
    }
}
