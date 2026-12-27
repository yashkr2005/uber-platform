package com.uber.common.outbox;

import com.uber.common.background.Leases;
import com.uber.common.db.Sql;
import com.uber.common.id.UuidV7;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Sends the events of the outbox to Kafka: every one at least once, and the events
 * of one trip in the order in which they happened.
 *
 * <p><b>Order.</b> Each batch holds only the first waiting event of every trip. The
 * next one is not even read before the first has arrived. Two relays side by side
 * would break this, so one pod works at a time (a lease), not all of them with
 * SKIP LOCKED.
 *
 * <p><b>At least once.</b> A pod that dies after sending and before noting it leaves
 * the event waiting, and the next pod sends it again. Consumers have to ignore an
 * event they have seen: {@code version} in the event grows with every change of a
 * trip.
 *
 * <p><b>No transaction is open while Kafka is asked.</b> Otherwise a slow Kafka
 * would hold database connections and row locks, and with them the bookings.
 *
 * <p>An event is never given up. Kafka being away, too few copies, a missing topic:
 * all of that passes, and a paid trip nobody hears about is worse than an old event.
 * The wait grows to 30 s, and the alert OutboxStuck calls somebody.
 */
@Component
class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    static final String LEASE = "outbox-relay";
    private static final Duration LEASE_TIME = Duration.ofSeconds(15);   // longer than one batch can take; after a crash, all events wait so long
    static final int BATCH = 500;
    private static final Duration KEPT = Duration.ofDays(7);

    private final JdbcClient jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final Leases leases;
    private final Counter published;
    private final Counter failed;
    private volatile double oldestWaitingSeconds;
    private boolean reported;

    OutboxRelay(JdbcClient jdbc, KafkaTemplate<String, String> kafka, Leases leases, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.leases = leases;
        this.published = Counter.builder("outbox.events").tag("result", "published")
                .description("Events of the outbox sent to Kafka").register(meters);
        this.failed = Counter.builder("outbox.events").tag("result", "failed")
                .description("Events of the outbox sent to Kafka").register(meters);
        Gauge.builder("outbox.oldest.waiting", () -> oldestWaitingSeconds).baseUnit("seconds")
                .description("Age of the oldest event that is not in Kafka yet").register(meters);
    }

    record Event(UUID eventId, UUID aggregateId, String eventType, String topic, String payload, String traceParent) {
    }

    @Scheduled(fixedDelay = 200)
    void run() {
        try {
            // An end after 50 batches, so that a pod with a long backlog can be stopped.
            for (int i = 0; i < 50 && leases.hold(LEASE, LEASE_TIME); i++) {
                List<Event> batch = next();
                // Stops after a failure too: the next try is 200 ms later, not at once and for ever.
                if (batch.isEmpty() || !publish(batch)) {
                    break;
                }
            }
            reported = false;
        } catch (DataAccessException | TransactionException e) {
            if (!reported) {   // once per outage, not five times a second
                reported = true;
                log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("outbox_not_readable");
            }
        }
    }

    /** The first waiting event of each trip, if it is due. */
    List<Event> next() {
        return jdbc.sql("""
                        SELECT event_id, aggregate_id, event_type, topic, payload::text AS payload,
                               headers->>'traceparent' AS trace_parent FROM outbox_events e
                        WHERE status = 'PENDING' AND next_attempt_at <= now() AND NOT EXISTS (
                            SELECT 1 FROM outbox_events p
                            WHERE p.status = 'PENDING' AND p.aggregate_id = e.aggregate_id AND p.seq < e.seq)
                        ORDER BY seq LIMIT :batch""")
                .param("batch", BATCH).query(Event.class).list();
    }

    /** @return false when an event did not arrive */
    boolean publish(List<Event> batch) {
        List<CompletableFuture<SendResult<String, String>>> sent = new ArrayList<>(batch.size());
        List<UUID> arrived = new ArrayList<>();
        List<UUID> lost = new ArrayList<>();
        String error = null;
        for (Event event : batch) {
            try {
                ProducerRecord<String, String> record = new ProducerRecord<>(event.topic(), event.aggregateId().toString(), event.payload());
                if (event.traceParent() != null) {
                    record.headers().add("traceparent", event.traceParent().getBytes(StandardCharsets.US_ASCII));
                }
                sent.add(kafka.send(record));
            } catch (KafkaException | org.apache.kafka.common.KafkaException e) {
                // Kafka did not say where to send it, and asking took two seconds. The rest comes with the next
                // batch, without this one: a topic that does not exist must not stop the events of all others.
                error = nameOf(e);
                lost.add(event.eventId());
                break;
            }
        }
        for (int i = 0; i < sent.size(); i++) {
            try {
                sent.get(i).get(15, TimeUnit.SECONDS);   // the producer itself gives up after 10 s
                arrived.add(batch.get(i).eventId());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();   // the app stops: whatever is not noted is sent again
                return false;
            } catch (ExecutionException | java.util.concurrent.TimeoutException e) {
                error = nameOf(e);
                lost.add(batch.get(i).eventId());
            }
        }
        // Neither note waits for the disk: an event whose note is lost is sent again, and whoever reads it knows that.
        if (!arrived.isEmpty()) {
            jdbc.sql("""
                            UPDATE outbox_events SET status = 'PUBLISHED', published_at = now(), last_error = NULL
                            WHERE event_id = ANY(CAST(:ids AS uuid[])) AND status = 'PENDING' AND\s""" + Sql.WITHOUT_WAITING_FOR_THE_DISK)
                    .param("ids", Sql.array(arrived)).update();
            published.increment(arrived.size());
        }
        if (!lost.isEmpty()) {
            jdbc.sql("""
                            UPDATE outbox_events SET retry_count = retry_count + 1, last_error = :error,
                                next_attempt_at = now() + least(30, power(2, least(retry_count, 5))) * interval '1 second'
                            WHERE event_id = ANY(CAST(:ids AS uuid[])) AND status = 'PENDING' AND\s""" + Sql.WITHOUT_WAITING_FOR_THE_DISK)
                    .param("ids", Sql.array(lost)).param("error", error).update();
            failed.increment(lost.size());
        }
        if (error != null) {
            log.atWarn().addKeyValue("error", error).addKeyValue("published", arrived.size())
                    .addKeyValue("not_published", batch.size() - arrived.size()).log("outbox_events_not_published_will_retry");
        }
        return error == null;
    }

    /** On every pod, and by age, not by number: 5,000 fresh events are a busy evening, one old event is a problem. */
    @Scheduled(fixedDelay = 10, timeUnit = TimeUnit.SECONDS)
    void measure() {
        try {
            oldestWaitingSeconds = jdbc.sql("""
                            SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0)::float8
                            FROM outbox_events WHERE status = 'PENDING'""").query(Double.class).single();
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("outbox_not_measured");
        }
    }

    /** Published events are kept for a week, to look something up. Small steps: one big DELETE would hold up everybody. */
    @Scheduled(initialDelay = 5, fixedDelay = 60, timeUnit = TimeUnit.MINUTES)
    void deleteOld() {
        try {
            int deleted;
            do {
                deleted = jdbc.sql("""
                                DELETE FROM outbox_events WHERE event_id IN (
                                    SELECT event_id FROM outbox_events WHERE event_id < :before AND status = 'PUBLISHED'
                                    ORDER BY event_id LIMIT 5000 FOR UPDATE SKIP LOCKED)""")
                        .param("before", UuidV7.lowerBound(Instant.now().minus(KEPT))).update();
            } while (deleted > 0);
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("outbox_not_cleaned");
        }
    }

    @PreDestroy
    void letOthersTakeOver() {
        try {
            leases.release(LEASE);
        } catch (DataAccessException | TransactionException e) {
            log.atInfo().log("outbox_lease_not_released");   // it runs out by itself
        }
    }

    /** The kind of error only: messages can hold server names. */
    private static String nameOf(Throwable e) {
        while (e.getCause() != null) {
            e = e.getCause();
        }
        return e.getClass().getSimpleName();
    }
}
