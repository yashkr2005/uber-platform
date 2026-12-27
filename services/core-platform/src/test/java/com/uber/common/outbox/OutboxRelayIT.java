package com.uber.common.outbox;

import com.uber.common.background.Leases;
import com.uber.common.id.UuidV7;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static com.uber.support.Road.await;
import static com.uber.support.Road.pause;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** From the table to Kafka: nothing is lost and nothing overtakes, whatever breaks on the way. */
class OutboxRelayIT extends IntegrationTest {

    private static final String TOPIC = "trip.events";
    /** Nobody shows these to a phone: TripPushes ignores types it does not know, and late events. */
    private static final String TYPE = "Test";

    @Autowired
    Road road;
    @Autowired
    Outbox outbox;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    @AsAdmin
    JdbcTemplate sql;
    /** With the app's own connections, so that it takes part in its transactions. */
    @Autowired
    JdbcTemplate app;
    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    ConsumerFactory<String, String> consumers;
    @Autowired
    PlatformTransactionManager transactions;
    @Autowired
    JsonMapper json;

    TransactionTemplate transaction;
    Leases ours;
    Consumer<String, String> reader;

    /** The app's own relay has to wait: this test holds the lease. */
    @BeforeEach
    void setUp() {
        transaction = new TransactionTemplate(transactions);
        ours = new Leases(jdbc);
        takeLease(ours);
        road.clear(GATEWAY);   // the search for a driver in another test would go on, and write events
        reader = readerOf(consumers);
        List<TopicPartition> partitions = IntStream.range(0, 12).mapToObj(p -> new TopicPartition(TOPIC, p)).toList();
        reader.assign(partitions);
        reader.seekToEnd(partitions);
        partitions.forEach(reader::position);   // seeks now, not at the first poll
    }

    @AfterEach
    void tearDown() {
        reader.close();
        sql.update("DELETE FROM outbox_events");
        sql.update("DELETE FROM leases WHERE name = ?", OutboxRelay.LEASE);
    }

    private void takeLease(Leases by) {
        await("the lease", () -> {
            sql.update("DELETE FROM leases WHERE name = ?", OutboxRelay.LEASE);
            return by.hold(OutboxRelay.LEASE, Duration.ofMinutes(5));
        });
    }

    private OutboxRelay relay(Leases leases) {
        return new OutboxRelay(jdbc, kafka, leases, new SimpleMeterRegistry());
    }

    private void add(UUID trip, int n) {
        add(TOPIC, trip, n);
    }

    private void add(String topic, UUID trip, int n) {
        transaction.executeWithoutResult(s -> outbox.add(topic, "TRIP", trip, TYPE, payload(trip, n)));
    }

    /** Complete, or TripPushes would move it to the dead letters, where other tests would find it. */
    private static Map<String, Object> payload(UUID trip, int version) {
        return Map.of("trip_id", trip, "version", version, "at_ms", 1, "rider_id", trip);
    }

    private long waiting() {
        return sql.queryForObject("SELECT count(*) FROM outbox_events WHERE status = 'PENDING'", Long.class);
    }

    /** The versions in Kafka, in the order in which a consumer gets them. */
    private List<Integer> versions(List<ConsumerRecord<String, String>> records, UUID trip) {
        return records.stream().filter(r -> r.key().equals(trip.toString())).map(r -> json.readTree(r.value()).path("version").asInt()).toList();
    }

    private List<ConsumerRecord<String, String>> read(int atLeast) {
        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        await(atLeast + " records", () -> {
            reader.poll(Duration.ofMillis(200)).forEach(records::add);
            return records.size() >= atLeast;
        });
        reader.poll(Duration.ofMillis(300)).forEach(records::add);
        return records;
    }

    @Test
    void eventsOfATripArriveInTheirOrderAndOnce() throws Exception {
        List<UUID> trips = IntStream.range(0, 40).mapToObj(i -> UuidV7.next()).toList();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (UUID trip : trips) {
                pool.execute(() -> IntStream.range(0, 10).forEach(n -> add(trip, n)));
            }
        }
        relay(ours).run();
        assertThat(waiting()).isZero();
        List<ConsumerRecord<String, String>> records = read(400);
        assertThat(records).hasSize(400);
        for (UUID trip : trips) {
            assertThat(versions(records, trip)).containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8, 9);
        }
        JsonNode event = json.readTree(records.getFirst().value());
        assertThat(event.path("type").asString()).isEqualTo(TYPE);
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox_events WHERE event_id = ?::uuid AND published_at IS NOT NULL", Long.class,
                event.path("event_id").asString())).isEqualTo(1);
    }

    /** Roadmap: the relay is killed again and again under load; every committed event arrives, in order per trip. */
    @Test
    void aRelayThatIsKilledAgainAndAgainLosesNothing() throws Exception {
        List<UUID> trips = IntStream.range(0, 30).mapToObj(i -> UuidV7.next()).toList();
        int each = 25;
        List<Future<?>> writers = new ArrayList<>();
        int kills = 0;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (UUID trip : trips) {
                writers.add(pool.submit(() -> {
                    for (int n = 0; n < each; n++) {
                        add(trip, n);
                        pause(ThreadLocalRandom.current().nextInt(150));
                    }
                }));
            }
            Leases last = ours;
            while (kills < 60 || writers.stream().anyMatch(w -> !w.isDone())) {
                Leases pod = new Leases(jdbc);
                last.release(OutboxRelay.LEASE);      // the lease of the dead one has run out
                takeLease(pod);
                last = pod;
                OutboxRelay relay = relay(pod);
                AtomicBoolean dead = new AtomicBoolean();
                Thread running = Thread.ofPlatform().start(() -> {
                    while (!dead.get()) {
                        relay.run();
                    }
                });
                pause(ThreadLocalRandom.current().nextInt(5, 60));
                dead.set(true);
                running.interrupt();                  // while it reads, sends, waits for Kafka or notes the result
                running.join();
                kills++;
            }
            ours = last;
        }
        await("everything sent", () -> {
            relay(ours).run();
            return waiting() == 0;
        });
        List<ConsumerRecord<String, String>> records = read(trips.size() * each);
        for (UUID trip : trips) {
            List<Integer> versions = versions(records, trip);
            assertThat(new LinkedHashSet<>(versions)).as("each one, in order, some of them twice").containsExactlyElementsOf(IntStream.range(0, each).boxed().toList());
            assertThat(versions).as("a repeated one comes before the next").isSorted();
        }
    }

    /** created_at is the start of a transaction, and the one that started first may be the one that waited. */
    @Test
    void whatHappenedFirstComesFirstAndNotWhatStartedFirst() throws Exception {
        UUID trip = UuidV7.next();
        CountDownLatch earlyHasStarted = new CountDownLatch(1);
        CountDownLatch lateHasTheLock = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            pool.submit(() -> transaction.executeWithoutResult(s -> {
                app.queryForObject("SELECT now()::text", String.class);
                earlyHasStarted.countDown();
                await("the other one", () -> lateHasTheLock.getCount() == 0);
                app.queryForList("SELECT pg_advisory_xact_lock(1)");   // waits
                outbox.add(TOPIC, "TRIP", trip, TYPE, payload(trip, 2));
            }));
            earlyHasStarted.await(5, TimeUnit.SECONDS);
            transaction.executeWithoutResult(s -> {
                app.queryForList("SELECT pg_advisory_xact_lock(1)");
                lateHasTheLock.countDown();
                pause(200);
                outbox.add(TOPIC, "TRIP", trip, TYPE, payload(trip, 1));
            });
        }
        assertThat(sql.queryForList("SELECT payload->>'version' FROM outbox_events ORDER BY created_at", String.class)).as("the trap").containsExactly("2", "1");
        relay(ours).run();
        assertThat(versions(read(2), trip)).containsExactly(1, 2);
    }

    /** Kafka hangs: nothing is lost, nobody holds a transaction open, and it goes on by itself. */
    @Test
    void anOutageOfKafkaIsWaitedOut() throws Exception {
        UUID trip = UuidV7.next();
        add(trip, 0);
        relay(ours).run();
        KAFKA.getDockerClient().pauseContainerCmd(KAFKA.getContainerId()).exec();
        try {
            add(trip, 1);
            add(trip, 2);
            OutboxRelay relay = relay(ours);
            Thread running = Thread.ofPlatform().start(relay::run);
            pause(1000);
            assertThat(sql.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE state = 'idle in transaction' AND query ILIKE '%outbox%'", Long.class)).isZero();
            running.join();
            assertThat(waiting()).isEqualTo(2);
            Map<String, Object> first = sql.queryForMap("SELECT retry_count, last_error, next_attempt_at > now() AS later FROM outbox_events WHERE status = 'PENDING' ORDER BY seq LIMIT 1");
            assertThat(first).containsEntry("retry_count", 1).containsEntry("later", true);
            assertThat((String) first.get("last_error")).as("the kind of error, no addresses").matches("[A-Za-z]+");
            relay.measure();
        } finally {
            KAFKA.getDockerClient().unpauseContainerCmd(KAFKA.getContainerId()).exec();
        }
        await("sent", () -> {
            relay(ours).run();
            return waiting() == 0;
        });
        assertThat(new LinkedHashSet<>(versions(read(3), trip))).containsExactly(0, 1, 2);
    }

    @Test
    void anEventWithoutATopicHoldsUpOnlyItsOwnTrip() {
        UUID broken = UuidV7.next();
        UUID good = UuidV7.next();
        add("no.such.topic", broken, 0);
        add(good, 0);
        add(good, 1);
        OutboxRelay relay = relay(ours);
        relay.run();
        relay.run();
        assertThat(versions(read(2), good)).containsExactly(0, 1);
        assertThat(sql.queryForMap("SELECT status, retry_count FROM outbox_events WHERE aggregate_id = ?", broken))
                .containsEntry("status", "PENDING").containsEntry("retry_count", 1);
    }

    @Test
    void onePodSendsAtATime() {
        UUID trip = UuidV7.next();
        add(trip, 0);
        relay(new Leases(jdbc)).run();
        assertThat(waiting()).as("the second pod").isEqualTo(1);
        OutboxRelay first = relay(ours);
        first.run();
        assertThat(waiting()).isZero();
        add(trip, 1);
        first.letOthersTakeOver();
        relay(new Leases(jdbc)).run();   // or the app's own relay, which has been waiting all the time
        await("sent by another one", () -> waiting() == 0);
        assertThat(versions(read(2), trip)).containsExactly(0, 1);
    }

    @Test
    void sentEventsAreKeptForAWeekAndWaitingOnesForEver() {
        UUID trip = UuidV7.next();
        add(trip, 0);
        for (String status : new String[]{"PUBLISHED", "PENDING"}) {
            for (int days : new int[]{6, 8, 30}) {
                sql.update("""
                        INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, event_type, topic, payload, status, published_at)
                        VALUES (?, 'TRIP', ?, ?, ?, '{}', ?, CASE WHEN ? = 'PUBLISHED' THEN now() END)""",
                        UuidV7.lowerBound(Instant.now().minus(Duration.ofDays(days)).plus(Duration.ofHours(status.length()))), UuidV7.next(), TYPE + days, TOPIC, status, status);
            }
        }
        relay(ours).deleteOld();
        assertThat(sql.queryForList("SELECT event_type || ' ' || status FROM outbox_events", String.class))
                .containsExactlyInAnyOrder("Test PENDING", "Test6 PUBLISHED", "Test6 PENDING", "Test8 PENDING", "Test30 PENDING");
    }

    /** The same file as `make events-resend`: what a Kafka without its disk has forgotten comes again, in order, before anything newer. */
    @Test
    void whatKafkaHasLostIsSentAgain() throws Exception {
        UUID trip = UuidV7.next();
        for (int n = 0; n < 5; n++) {
            add(trip, n);
        }
        relay(ours).run();
        sql.update("UPDATE outbox_events SET created_at = now() - interval '1 hour' WHERE payload->>'version' IN ('0', '1')");
        add(trip, 5);
        String again = Files.readString(Path.of("../../infra/postgres/events-resend.sql"));
        String since = Instant.now().minus(Duration.ofMinutes(5)).toString();
        assertThat(sql.<Integer>execute((ConnectionCallback<Integer>) c -> {
            try (PreparedStatement setting = c.prepareStatement("SELECT set_config('events.since', ?, false)"); Statement resend = c.createStatement()) {
                setting.setString(1, since);
                setting.execute();
                return resend.executeUpdate(again);
            }
        })).as("not the two from an hour ago, and not the one that waits anyway").isEqualTo(3);
        relay(ours).run();
        assertThat(waiting()).isZero();
        assertThat(versions(read(9), trip)).containsExactly(0, 1, 2, 3, 4, 2, 3, 4, 5);
    }

    /** Without this rule, "saved together or not at all" would be a wish. */
    @Test
    void anEventNeedsTheTransactionOfItsChange() {
        assertThatThrownBy(() -> outbox.add(TOPIC, "TRIP", UuidV7.next(), TYPE, Map.of())).isInstanceOf(IllegalTransactionStateException.class);
        UUID trip = UuidV7.next();
        transaction.executeWithoutResult(s -> {
            outbox.add(TOPIC, "TRIP", trip, TYPE, payload(trip, 1));
            s.setRollbackOnly();
        });
        assertThat(waiting()).isZero();
    }
}
