package com.uber.auth.message;

import com.uber.auth.crypto.PiiCipher;
import com.uber.auth.message.Message.Kind;
import com.uber.auth.message.MessageQueue.Ticket;
import com.uber.auth.message.MessageWorkers.Channel;
import com.uber.auth.user.Accounts;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The way of one message: providers that fail, tickets that come twice or late, a Kafka that is away. */
class MessagesIT extends IntegrationTest {

    private static final String PHONE = "+919800000001";
    private static final String MAILBOX = "asha@example.com";

    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Autowired
    PiiCipher cipher;
    @Autowired
    JsonMapper json;
    @Autowired
    Accounts accounts;
    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    ConsumerFactory<String, String> consumers;
    @Autowired
    MessageQueue queue;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final List<String> sent = new CopyOnWriteArrayList<>();
    private final Message message = Message.code(Kind.SIGN_UP, "123456", PHONE, MAILBOX);

    @BeforeEach
    void nothingSent() {
        sent.clear();
    }

    /** Fails while the condition holds, else notes what it got. */
    private Provider provider(String name, Predicate<String> fails) {
        return new Provider() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public void send(String to, String subject, String text) throws Failed {
                if (fails.test(to)) {
                    sent.add(name + " refused");
                    throw new Failed("HTTP 500");
                }
                sent.add(name + " " + to + " " + text.substring(0, 6));
            }
        };
    }

    private MessageWorkers workers(Provider... sms) {
        return new MessageWorkers(redis, cipher, json, accounts, new Providers(List.of(sms), List.of(provider("mail", to -> false))), meters,
                Duration.ofMillis(10));
    }

    private Ticket ticket(Message message, Duration life) {
        UUID id = UUID.randomUUID();
        redis.opsForHash().put(MessageQueue.key(id), "sealed", Base64.getEncoder().encodeToString(cipher.encrypt(json.writeValueAsString(message), id)));
        redis.expire(MessageQueue.key(id), Duration.ofMinutes(1));
        long now = System.currentTimeMillis();
        return new Ticket(id, now, now + life.toMillis());
    }

    private double count(String channel, String result) {
        return meters.counter("auth.messages", "channel", channel, "result", result).count();
    }

    @Test
    void whenAProviderFailsTheNextOneIsTried() {
        MessageWorkers workers = workers(provider("first", to -> true), provider("second", to -> false));
        Ticket ticket = ticket(message, Duration.ofMinutes(1));
        workers.deliver(Channel.SMS, ticket);
        assertThat(sent).containsExactly("first refused", "second " + PHONE + " 123456");
        assertThat(count("sms", "delivered")).isEqualTo(1);
        assertThat(meters.counter("auth.message.provider.errors", "channel", "sms", "provider", "first").count()).isEqualTo(1);

        workers.deliver(Channel.EMAIL, ticket);
        assertThat(sent).as("the other channel is a matter of its own").last().isEqualTo("mail " + MAILBOX + " 123456");
    }

    @Test
    void whenAllFailItIsTriedThreeTimesAndThenCounted() {
        Ticket ticket = ticket(message, Duration.ofMinutes(1));
        MessageWorkers workers = workers(provider("first", to -> true), provider("second", to -> true));
        workers.deliver(Channel.SMS, ticket);
        assertThat(sent).hasSize(6);
        assertThat(count("sms", "failed")).isEqualTo(1);
        workers.deliver(Channel.SMS, ticket);   // the same ticket again
        assertThat(sent).as("given up is given up").hasSize(6);
    }

    /** Kafka may give one ticket to two pods while they share their work out again. */
    @Test
    void aTicketThatComesTwentyTimesIsSentOnce() throws Exception {
        Ticket ticket = ticket(message, Duration.ofMinutes(1));
        MessageWorkers workers = workers(provider("sms", to -> false));
        try (ExecutorService pods = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 20; i++) {
                pods.execute(() -> workers.deliver(Channel.SMS, ticket));
            }
        }
        assertThat(sent).containsExactly("sms " + PHONE + " 123456");
        assertThat(count("sms", "late")).as("the others saw at once that it was done").isZero();
    }

    /** It noted "at it" and never came back. Whoever noted "done" before sending would lose the code here. */
    @Test
    void whatADeadPodHadBegunIsSentByAnother() {
        MessageWorkers workers = workers(provider("sms", to -> false));
        Ticket justNow = ticket(message, Duration.ofMillis(300));
        redis.opsForHash().put(MessageQueue.key(justNow.id()), "sms", String.valueOf(System.currentTimeMillis()));
        workers.deliver(Channel.SMS, justNow);
        assertThat(sent).as("perhaps the other one is still at it").isEmpty();

        Ticket longAgo = ticket(message, Duration.ofMinutes(1));
        redis.opsForHash().put(MessageQueue.key(longAgo.id()), "sms", String.valueOf(System.currentTimeMillis() - 65_000));
        workers.deliver(Channel.SMS, longAgo);
        assertThat(sent).containsExactly("sms " + PHONE + " 123456");
    }

    /** It opens the connection, so that the first person who asks for a code does not wait for that. */
    @Test
    void theFirstTicketOfAPodIsForNobodyAndNotLate() {
        workers(provider("sms", to -> false)).deliver(Channel.SMS, Ticket.forNobody());
        assertThat(sent).isEmpty();
        assertThat(count("sms", "late")).isZero();

        long before = ticketsInKafka();
        queue.connectEarly();
        Road.await("the ticket", () -> ticketsInKafka() > before);
    }

    private long ticketsInKafka() {
        try (Consumer<String, String> reader = readerOf(consumers)) {
            return reader.endOffsets(IntStream.range(0, 12).mapToObj(p -> new TopicPartition(MessageQueue.TOPIC, p)).toList())
                    .values().stream().mapToLong(Long::longValue).sum();
        }
    }

    @Test
    void whatIsLateOrTakenBackIsNotSent() {
        MessageWorkers workers = workers(provider("sms", to -> false));
        workers.deliver(Channel.SMS, ticket(message, Duration.ofMillis(-1)));
        workers.deliver(Channel.SMS, new Ticket(UUID.randomUUID(), System.currentTimeMillis(), System.currentTimeMillis() + 60_000));
        assertThat(sent).isEmpty();
        assertThat(count("sms", "late")).isEqualTo(2);
    }

    @Test
    void aTicketNobodyCanReadDoesNotStopTheQueue() {
        MessageWorkers workers = workers(provider("sms", to -> false));
        Ticket good = ticket(message, Duration.ofMinutes(1));
        Ticket otherKey = ticket(message, Duration.ofMinutes(1));
        redis.opsForHash().put(MessageQueue.key(otherKey.id()), "sealed", Base64.getEncoder().encodeToString(new byte[60]));
        workers.sms(List.of("not json", json.writeValueAsString(otherKey), json.writeValueAsString(good)));
        assertThat(sent).containsExactly("sms " + PHONE + " 123456");
        assertThat(count("sms", "failed")).isEqualTo(2);
    }

    @Test
    void aMailServerThatRefusesForAMomentGetsItAgain() {
        String mailbox = "it-" + UUID.randomUUID() + "@example.com";
        MAILPIT.refuse(100);
        try {
            Ticket ticket = ticket(Message.code(Kind.SIGN_UP, "654321", null, mailbox), Duration.ofMinutes(1));
            kafka.send(MessageQueue.TOPIC, "k", json.writeValueAsString(ticket));
            Road.await("the worker to try", () -> redis.opsForHash().hasKey(MessageQueue.key(ticket.id()), "email"));
            Road.pause(300);
        } finally {
            MAILPIT.refuse(0);
        }
        assertThat(MAILPIT.codeFor(mailbox)).isEqualTo("654321");
        assertThat(MAILPIT.mailsTo(mailbox)).isEqualTo(1);
    }

    /** The person is told "try again" within Envoy's patience, and what Kafka may still take leads nowhere. */
    @Test
    void withoutKafkaTheAnswerComesQuicklyAndNothingIsLeftBehind() {
        redis.delete(redis.keys("msg:*"));
        var nobodyThere = new DefaultKafkaProducerFactory<String, String>(Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:1",
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class, ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
        MessageQueue queue = new MessageQueue(redis, cipher, json, meters, nobodyThere);
        try {
            long started = System.nanoTime();
            assertThatThrownBy(() -> queue.send(message, Duration.ofMinutes(1))).isInstanceOf(MessageQueue.Unavailable.class);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
            assertThat(redis.keys("msg:*")).isEmpty();
            queue.notice(Message.notice(Kind.PASSWORD_CHANGED, PHONE, null));   // the password is changed either way
            assertThat(meters.counter("auth.notices.lost").count()).isEqualTo(1);
        } finally {
            queue.close();
        }
    }
}
