package com.uber.auth.message;

import com.uber.auth.crypto.PiiCipher;
import com.uber.auth.message.MessageQueue.Ticket;
import com.uber.auth.user.Accounts;
import com.uber.auth.user.Accounts.Contact;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Delivers the messages of {@link MessageQueue}: one worker for SMS, one for e-mail, each
 * with its own place in the topic. When one channel is down, the other goes on.
 *
 * <p>Kafka may show a ticket twice (a pod stops, another takes over). Before sending, a
 * worker writes into the message in Redis that it is at it, afterwards that it is done, so
 * that nobody gets a code twice. The first note runs out: when the pod dies in between,
 * the next one sends it after all. Whoever noted "done" before sending would lose it.
 *
 * <p>Providers are tried in their order, all of them up to three times. There is no
 * dead-letter topic: by the time somebody looked at it, the code would be worthless.
 */
@Component
public class MessageWorkers {

    private static final Logger log = LoggerFactory.getLogger(MessageWorkers.class);
    /** Longer than all tries together can take. */
    private static final Duration AT_IT = Duration.ofSeconds(60);
    private static final int ROUNDS = 3;

    enum Channel {
        SMS, EMAIL;
        final String field = name().toLowerCase(Locale.ROOT);
    }

    enum Result {
        /** A provider has taken it. */
        DELIVERED,
        /** Every provider failed, three times. */
        FAILED,
        /** Too old, or taken back, before it could be sent. */
        LATE
    }

    /** ARGV: 1 channel, 2 how long "at it" counts, ms. The clock is Redis' own, the same for every pod. */
    private static final RedisScript<String> CLAIM = RedisScript.of("""
            local message = redis.call('HMGET', KEYS[1], 'sealed', ARGV[1])
            if not message[1] then
              return 'GONE'
            end
            if message[2] == 'done' then
              return 'DONE'
            end
            local now = tonumber(redis.call('TIME')[1]) * 1000
            if message[2] and now - tonumber(message[2]) < tonumber(ARGV[2]) then
              return 'BUSY'
            end
            redis.call('HSET', KEYS[1], ARGV[1], string.format('%d', now))
            return message[1]
            """, String.class);

    /** Only if the message still exists: a hash that is created here would never expire. */
    private static final RedisScript<Long> DONE = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 1 then
              redis.call('HSET', KEYS[1], ARGV[1], 'done')
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final PiiCipher cipher;
    private final JsonMapper json;
    private final Accounts accounts;
    private final Providers providers;
    private final MeterRegistry meters;
    private final Duration pause;

    @Autowired
    public MessageWorkers(StringRedisTemplate redis, PiiCipher cipher, JsonMapper json, Accounts accounts, Providers providers, MeterRegistry meters) {
        this(redis, cipher, json, accounts, providers, meters, Duration.ofSeconds(1));
    }

    MessageWorkers(StringRedisTemplate redis, PiiCipher cipher, JsonMapper json, Accounts accounts, Providers providers, MeterRegistry meters,
                   Duration pause) {
        this.redis = redis;
        this.cipher = cipher;
        this.json = json;
        this.accounts = accounts;
        this.providers = providers;
        this.meters = meters;
        this.pause = pause;
        for (Channel channel : Channel.values()) {   // all from the start: a graph shows 0, not a gap
            for (Result result : Result.values()) {
                count(channel, result);
            }
            delay(channel);
            of(channel).forEach(provider -> errors(channel, provider));
        }
    }

    // "earliest": a new group must not skip a code that is waiting; old ones are recognised by their time.
    // A batch may take long while Redis is away, hence the ten minutes; and its connection must not be closed meanwhile.
    @KafkaListener(id = "messages-sms", topics = MessageQueue.TOPIC, batch = "true", concurrency = "2",
            properties = {"auto.offset.reset=earliest", "max.poll.records=200", "max.poll.interval.ms=600000", "connections.max.idle.ms=660000"})
    void sms(List<String> tickets) {
        deliverAll(Channel.SMS, tickets);
    }

    @KafkaListener(id = "messages-email", topics = MessageQueue.TOPIC, batch = "true", concurrency = "2",
            properties = {"auto.offset.reset=earliest", "max.poll.records=200", "max.poll.interval.ms=600000", "connections.max.idle.ms=660000"})
    void email(List<String> tickets) {
        deliverAll(Channel.EMAIL, tickets);
    }

    /** All at the same time: they wait for providers, not for the CPU. Returns when each has been dealt with. */
    private void deliverAll(Channel channel, List<String> tickets) {
        try (ExecutorService together = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String ticket : tickets) {
                together.execute(() -> {
                    try {
                        deliver(channel, json.readValue(ticket, Ticket.class));
                    } catch (JacksonException | IllegalStateException e) {
                        // Not one of ours, or sealed with another key: no retry can help.
                        count(channel, Result.FAILED).increment();
                        log.atError().addKeyValue("channel", channel).addKeyValue("error", e.getClass().getSimpleName()).log("message_unreadable");
                    }
                });
            }
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new Stopped();   // so the batch does not count as done; the next pod gets it
        }
    }

    private static class Stopped extends RuntimeException {
        Stopped() {
            super("the app is stopping", null, false, false);
        }
    }

    void deliver(Channel channel, Ticket ticket) {
        if (ticket.leadsNowhere()) {
            return;   // not late: a pod has started
        }
        String claimed = claim(channel, ticket);
        if (claimed == null) {
            return;
        }
        Message message = json.readValue(cipher.decrypt(Base64.getDecoder().decode(claimed), ticket.id()), Message.class);
        for (int round = 1; round <= ROUNDS && System.currentTimeMillis() < ticket.expiresAt(); round++) {
            if (round > 1) {
                sleep(pause.multipliedBy(round - 1));
            }
            try {
                String to = address(channel, message);
                if (to == null || trySend(channel, to, message, ticket)) {
                    finish(channel, ticket);
                    return;
                }
            } catch (DataAccessException | TransactionException e) {   // the look-up of the account
                log.atWarn().addKeyValue("channel", channel).addKeyValue("error", e.getClass().getSimpleName()).log("message_waits_for_the_database");
            }
        }
        count(channel, Result.FAILED).increment();
        log.atError().addKeyValue("channel", channel).addKeyValue("kind", message.kind()).addKeyValue("message_id", ticket.id())
                .log("message_not_delivered");
        finish(channel, ticket);
    }

    /** @return the sealed message, or null when there is nothing to do */
    private String claim(Channel channel, Ticket ticket) {
        while (System.currentTimeMillis() < ticket.expiresAt()) {
            try {
                String answer = redis.execute(CLAIM, List.of(MessageQueue.key(ticket.id())), channel.field, String.valueOf(AT_IT.toMillis()));
                switch (answer) {
                    case "GONE" -> {   // taken back, or Redis has restarted, and then the code is gone too
                        count(channel, Result.LATE).increment();
                        return null;
                    }
                    case "DONE" -> {
                        return null;
                    }
                    case "BUSY" -> { }   // another pod is at it, or was when it died
                    default -> {
                        return answer;
                    }
                }
            } catch (DataAccessException e) {
                // Redis is away for a moment. The message is not lost: this place in the topic is only left behind when it is dealt with.
            }
            sleep(pause);
        }
        count(channel, Result.LATE).increment();
        return null;
    }

    private String address(Channel channel, Message message) {
        if (message.accountOf() == null) {
            return channel == Channel.SMS ? message.phone() : message.email();
        }
        return accounts.contactForReset(message.accountOf()).map(channel == Channel.SMS ? Contact::phone : Contact::email).orElse(null);
    }

    private boolean trySend(Channel channel, String to, Message message, Ticket ticket) {
        for (Provider provider : channel == Channel.SMS ? providers.smsTo(to) : providers.emailTo(to)) {
            try {
                long left = ticket.expiresAt() - System.currentTimeMillis();
                provider.send(to, message.kind().subject, message.text(Math.round(left / 60_000.0)));
                count(channel, Result.DELIVERED).increment();
                delay(channel).record(Duration.ofMillis(Math.max(0, System.currentTimeMillis() - ticket.sentAt())));
                log.atInfo().addKeyValue("channel", channel).addKeyValue("provider", provider.name()).addKeyValue("kind", message.kind())
                        .addKeyValue("message_id", ticket.id()).log("message_delivered");
                return true;
            } catch (Provider.Failed e) {
                errors(channel, provider).increment();
                log.atWarn().addKeyValue("channel", channel).addKeyValue("provider", provider.name()).addKeyValue("error", e.getMessage())
                        .addKeyValue("message_id", ticket.id()).log("message_provider_failed");
            }
        }
        return false;
    }

    private void finish(Channel channel, Ticket ticket) {
        try {
            redis.execute(DONE, List.of(MessageQueue.key(ticket.id())), channel.field);
        } catch (DataAccessException e) {
            // at worst the same code arrives twice
        }
    }

    private List<Provider> of(Channel channel) {
        return channel == Channel.SMS ? providers.sms() : providers.email();
    }

    private Counter count(Channel channel, Result result) {
        return Counter.builder("auth.messages").description("Codes and notices by channel and result")
                .tag("channel", channel.field).tag("result", result.name().toLowerCase(Locale.ROOT)).register(meters);
    }

    private Counter errors(Channel channel, Provider provider) {
        return Counter.builder("auth.message.provider.errors").description("Tries that a provider did not accept")
                .tag("channel", channel.field).tag("provider", provider.name()).register(meters);
    }

    /** From the request to the provider's "accepted". */
    private Timer delay(Channel channel) {
        return Timer.builder("auth.message.delay").tag("channel", channel.field)
                .serviceLevelObjectives(Duration.ofMillis(250), Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofSeconds(60))
                .register(meters);
    }

    private static void sleep(Duration time) {
        try {
            Thread.sleep(time);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Stopped();
        }
    }
}
