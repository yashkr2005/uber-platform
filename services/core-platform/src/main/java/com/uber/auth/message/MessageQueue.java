package com.uber.auth.message;

import com.uber.auth.crypto.PiiCipher;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Hands a message over to {@link MessageWorkers}, so that nobody waits for a slow
 * SMS or mail service.
 *
 * <p>Kafka gets a random ID and two times, nothing else: everybody who can read a topic
 * would otherwise read codes, phone numbers and addresses, and a topic keeps them for
 * a while. The message itself waits in Redis ({@code msg:{<id>}}), encrypted, and
 * disappears when it is no longer of use.
 */
@Component
public class MessageQueue {

    private static final Logger log = LoggerFactory.getLogger(MessageQueue.class);
    public static final String TOPIC = "auth.otp.dispatch";
    private static final Duration NOTICES_WAIT = Duration.ofMinutes(5);   // as long as the topic keeps them

    private static final RedisScript<Long> KEEP = RedisScript.of("""
            redis.call('HSET', KEYS[1], 'sealed', ARGV[1])
            return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            """, Long.class);

    /** What Kafka carries. */
    record Ticket(UUID id, long sentAt, long expiresAt) {

        /** Leads to no message: see connectEarly. */
        static Ticket forNobody() {
            return new Ticket(UUID.randomUUID(), System.currentTimeMillis(), 0);
        }

        boolean leadsNowhere() {
            return expiresAt == 0;
        }
    }

    /** Not sent, and it will not be sent later either. */
    public static class Unavailable extends RuntimeException {
        Unavailable(Throwable cause) {
            super("message queue unavailable", cause);
        }
    }

    private final StringRedisTemplate redis;
    private final PiiCipher cipher;
    private final JsonMapper json;
    private final MeterRegistry meters;
    private final KafkaTemplate<String, String> kafka;

    public MessageQueue(StringRedisTemplate redis, PiiCipher cipher, JsonMapper json, MeterRegistry meters, ProducerFactory<String, String> producers) {
        this.redis = redis;
        this.cipher = cipher;
        this.json = json;
        this.meters = meters;
        // Somebody is waiting for the answer, and Envoy gives up after 2.5 s. The usual limits (10 s) are for the outbox.
        this.kafka = new KafkaTemplate<>(producers, Map.of(ProducerConfig.MAX_BLOCK_MS_CONFIG, 600, ProducerConfig.LINGER_MS_CONFIG, 0,
                ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 600, ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 600));
        meters.counter("auth.notices.lost");
    }

    static String key(UUID id) {
        return "msg:{" + id + "}";
    }

    /**
     * The first ticket opens an encrypted connection to the broker that keeps the topic, asks
     * for a number for this producer and loads classes. That can take longer than the limit,
     * so a ticket for nobody goes first. Asking about the topic is not enough: it uses
     * another connection.
     */
    @EventListener(ApplicationReadyEvent.class)
    void connectEarly() {
        Thread.startVirtualThread(() -> {
            for (int i = 0; i < 5; i++) {
                try {
                    hand(Ticket.forNobody());
                    return;
                } catch (Unavailable e) {
                    // slow or away: the next request finds out
                }
            }
        });
    }

    /**
     * Returns when Kafka has the message.
     *
     * @param life after that it is of no use any more, and dropped
     * @throws Unavailable without a trace: the message in Redis is deleted, so that a ticket Kafka took after all leads nowhere
     */
    public void send(Message message, Duration life) {
        UUID id = UUID.randomUUID();
        long now = System.currentTimeMillis();
        redis.execute(KEEP, List.of(key(id)), Base64.getEncoder().encodeToString(cipher.encrypt(json.writeValueAsString(message), id)),
                String.valueOf(life.toMillis()));
        try {
            hand(new Ticket(id, now, now + life.toMillis()));
        } catch (Unavailable e) {
            redis.delete(key(id));
            throw e;
        }
    }

    private void hand(Ticket ticket) {
        try {
            kafka.send(TOPIC, ticket.id().toString(), json.writeValueAsString(ticket)).get(700, TimeUnit.MILLISECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException | KafkaException | org.apache.kafka.common.KafkaException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new Unavailable(e);
        }
    }

    /** What the person should know has already happened: if it cannot be sent, that is noted, and nothing is undone. */
    public void notice(Message message) {
        if (message.phone() == null && message.email() == null) {
            return;
        }
        try {
            send(message, NOTICES_WAIT);
        } catch (Unavailable | DataAccessException e) {
            meters.counter("auth.notices.lost").increment();
            log.atWarn().addKeyValue("kind", message.kind()).addKeyValue("error", e.getClass().getSimpleName()).log("notice_not_sent");
        }
    }

    @PreDestroy
    public void close() {
        kafka.destroy();
    }
}
