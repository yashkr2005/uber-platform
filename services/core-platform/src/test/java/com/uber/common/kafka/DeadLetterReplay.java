package com.uber.common.kafka;

import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;

/** Lets tests in other packages run what {@code make dlt-replay} runs. */
public final class DeadLetterReplay {

    private DeadLetterReplay() {
    }

    public static int replay(ConsumerFactory<String, String> consumers, KafkaTemplate<String, String> kafka, String topic) throws Exception {
        return ReplayDeadLettersCommand.replay(consumers, kafka, topic);
    }
}
