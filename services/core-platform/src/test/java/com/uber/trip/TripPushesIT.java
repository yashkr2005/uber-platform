package com.uber.trip;

import com.uber.common.id.UuidV7;
import com.uber.common.kafka.DeadLetterReplay;
import com.uber.gateway.GatewayClient;
import com.uber.pricing.VehicleTier;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static com.uber.support.Road.await;
import static com.uber.support.Road.pause;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** From Kafka to the phone, and what happens to a record that nobody can process. */
@ExtendWith(OutputCaptureExtension.class)
class TripPushesIT extends IntegrationTest {

    private static final List<TopicPartition> DLT = IntStream.range(0, 12).mapToObj(p -> new TopicPartition(Trips.TOPIC + ".DLT", p)).toList();

    @Autowired
    Road road;
    @Autowired
    Trips trips;
    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    ConsumerFactory<String, String> consumers;
    @Autowired
    KafkaListenerEndpointRegistry listeners;

    Consumer<String, String> deadLetters;
    UUID rider = UUID.randomUUID();
    UUID trip = UuidV7.next();

    @BeforeEach
    void setUp() throws Exception {
        road.clear(GATEWAY);
        road.connect(rider);
        await("the listener", () -> listeners.getListenerContainer("trip-push").getAssignedPartitions() != null
                && listeners.getListenerContainer("trip-push").getAssignedPartitions().size() == 12);
        forgetDeadLetters();
        deadLetters = consumers.createConsumer("it-" + UUID.randomUUID(), null);
        deadLetters.assign(DLT);
        deadLetters.seekToEnd(DLT);
        DLT.forEach(deadLetters::position);
    }

    @AfterEach
    void tearDown() {
        deadLetters.close();
    }

    /** Those of other tests: a replay that notes them all as sent, and sends nothing. */
    private void forgetDeadLetters() throws Exception {
        DeadLetterReplay.replay(consumers, new KafkaTemplate<>(kafka.getProducerFactory()) {
            @Override
            public CompletableFuture<SendResult<String, String>> send(ProducerRecord<String, String> record) {
                return CompletableFuture.completedFuture(null);
            }
        }, Trips.TOPIC);
    }

    private String event(String type, int version, long at, UUID driver) {
        return """
                {"event_id":"%s","type":"%s","trip_id":"%s","version":%d,"status":"X","at_ms":%d,"city_id":"BLR","rider_id":"%s","driver_id":"%s"}"""
                .formatted(UuidV7.next(), type, trip, version, at, rider, driver);
    }

    private void send(String value) throws Exception {
        kafka.send(Trips.TOPIC, trip.toString(), value).get(10, TimeUnit.SECONDS);
    }

    private List<ConsumerRecord<String, String>> dead(long millis) {
        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end) {
            deadLetters.poll(Duration.ofMillis(100)).forEach(records::add);
        }
        return records;
    }

    @Test
    void whatWasShownOrIsOldIsNotShownAgain() throws Exception {
        long now = System.currentTimeMillis();
        String arrived = event("DriverArrived", 2, now, rider);
        send(arrived);
        send(arrived);                                             // Kafka brings it twice
        send(event("DriverArrived", 1, now, rider));               // something older after it
        send(event("SomethingNew", 3, now, rider));                // a type this version does not know
        send(event("TripStarted", 4, now - 130_000, rider));       // the queue was stuck for two minutes
        String last = event("TripStarted", 5, now, rider);
        send(last);
        await("the last one", () -> GATEWAY.events.stream().anyMatch(e -> last.contains(e.getEventId())));
        assertThat(GATEWAY.events).hasSize(2);
        assertThat(GATEWAY.events.getFirst().getDriverArrived().getArrivedAt()).isEqualTo(GatewayClient.time(now));
        assertThat(arrived).contains(GATEWAY.events.getFirst().getEventId());
        assertThat(dead(300)).isEmpty();
    }

    /** Broken for ever: aside at once, and the trips behind it do not wait. Repaired, it is sent again. */
    @Test
    void aRecordThatCannotBeReadIsPutAside(CapturedOutput log) throws Exception {
        String broken = "{\"rider_name\":\"Secret Person\", oops";
        send(broken);
        send("{\"event_id\":null}");
        long started = System.nanoTime();
        send(event("DriverArrived", 1, System.currentTimeMillis(), rider));
        await("the one behind it", () -> GATEWAY.events.size() == 1);
        assertThat((System.nanoTime() - started) / 1_000_000).as("no retries").isLessThan(1500);

        List<ConsumerRecord<String, String>> dead = dead(700);
        assertThat(dead).extracting(r -> reader(r) + " " + r.value()).as("three readers, and none can read them").containsExactlyInAnyOrder(
                "trip-push " + broken, "trip-push {\"event_id\":null}", "payments " + broken, "payments {\"event_id\":null}",
                "trip-signals " + broken, "trip-signals {\"event_id\":null}");
        ConsumerRecord<String, String> first = dead.getFirst();
        assertThat(first.key()).isEqualTo(trip.toString());
        assertThat(first.headers().lastHeader("kafka_dlt-original-offset")).as("where it came from").isNotNull();
        first.headers().forEach(h -> assertThat(h.key()).doesNotContain("exception"));
        assertThat(log).contains("record_moved_to_dead_letter_topic").doesNotContain("Secret Person");

        assertThat(DeadLetterReplay.replay(consumers, kafka, Trips.TOPIC)).isEqualTo(6);
        assertThat(dead(1500)).as("still broken: back again, not twice as many, and the command did not run in circles").hasSize(6);
        assertThat(DeadLetterReplay.replay(consumers, kafka, Trips.TOPIC)).as("goes on where it stopped").isEqualTo(6);
        assertThat(dead(1500)).extracting(TripPushesIT::reader).containsExactlyInAnyOrder("trip-push", "trip-push", "payments", "payments",
                "trip-signals", "trip-signals");
    }

    private static String reader(ConsumerRecord<String, String> dead) {
        return new String(dead.headers().lastHeader("kafka_dlt-original-consumer-group").value(), StandardCharsets.UTF_8);
    }

    /** What only the payments could not read is not shown to the rider a second time. */
    @Test
    void aReplayReachesOnlyTheReaderThatHadFailed() throws Exception {
        String forPayments = event("DriverArrived", 1, System.currentTimeMillis(), rider);
        String forUs = event("DriverArrived", 1, System.currentTimeMillis(), rider);
        int partition = 5;
        for (String[] record : new String[][]{{"payments", forPayments}, {"trip-push", forUs}}) {
            ProducerRecord<String, String> dead = new ProducerRecord<>(Trips.TOPIC + ".DLT", partition, trip.toString(), record[1]);
            dead.headers().add("kafka_dlt-original-consumer-group", record[0].getBytes(StandardCharsets.UTF_8));
            kafka.send(dead).get(10, TimeUnit.SECONDS);
        }
        assertThat(DeadLetterReplay.replay(consumers, kafka, Trips.TOPIC)).isEqualTo(2);
        await("ours", () -> !GATEWAY.events.isEmpty());
        pause(300);
        assertThat(GATEWAY.events).extracting(e -> forUs.contains(e.getEventId())).containsExactly(true);
    }

    /** Kafka goes away after the first record. The next run sends the rest and nothing twice. */
    @Test
    void aReplayThatBreaksOffLosesNothing() throws Exception {
        String[] broken = {"{one", "{two", "{three"};
        for (String record : broken) {
            kafka.send("trip.events.DLT", 3, "k", record).get(10, TimeUnit.SECONDS);
        }
        List<String> sentBack = new ArrayList<>();
        KafkaTemplate<String, String> weak = new KafkaTemplate<>(kafka.getProducerFactory()) {
            @Override
            public CompletableFuture<SendResult<String, String>> send(ProducerRecord<String, String> record) {
                if (sentBack.size() == 1) {
                    return CompletableFuture.failedFuture(new IllegalStateException("Kafka is away"));
                }
                sentBack.add(record.value());
                return CompletableFuture.completedFuture(null);
            }
        };
        assertThatThrownBy(() -> DeadLetterReplay.replay(consumers, weak, Trips.TOPIC)).isInstanceOf(ExecutionException.class);
        assertThat(sentBack).containsExactly("{one");
        KafkaTemplate<String, String> good = new KafkaTemplate<>(kafka.getProducerFactory()) {
            @Override
            public CompletableFuture<SendResult<String, String>> send(ProducerRecord<String, String> record) {
                sentBack.add(record.value());
                return CompletableFuture.completedFuture(null);
            }
        };
        assertThat(DeadLetterReplay.replay(consumers, good, Trips.TOPIC)).isEqualTo(2);
        assertThat(sentBack).containsExactly(broken);
        assertThat(DeadLetterReplay.replay(consumers, good, Trips.TOPIC)).isZero();
    }

    /** An unknown driver: a mistake of ours, perhaps for a moment only. 1 + 2 + 4 seconds, then aside. */
    @Test
    void aMistakeIsTriedThreeMoreTimes() throws Exception {
        trip = road.book(road.rider()).tripId();
        long started = System.nanoTime();
        send(event("DriverAssigned", 1, System.currentTimeMillis(), UUID.randomUUID()));
        List<ConsumerRecord<String, String>> dead = new ArrayList<>();
        await("aside", () -> dead.addAll(dead(200)));
        assertThat((System.nanoTime() - started) / 1_000_000).isBetween(7000L, 12_000L);
        assertThat(dead).hasSize(1);
    }

    /** Redis is away for longer than all retries: the record waits, and nothing has to be repaired by hand. */
    @Test
    void anOutageIsWaitedOut() throws Exception {
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            send(event("DriverArrived", 1, System.currentTimeMillis(), rider));
            assertThat(dead(9000)).isEmpty();
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        await("shown", () -> !GATEWAY.events.isEmpty());
        assertThat(dead(300)).isEmpty();
    }

    /** One slow moment of the gateway must not cost a rider the news. */
    @Test
    void aPushThatFailsIsTriedOnceMore() throws Exception {
        GATEWAY.failEvents.set(1);
        send(event("DriverArrived", 1, System.currentTimeMillis(), rider));
        await("shown", () -> GATEWAY.events.size() == 1);
        GATEWAY.failEvents.set(2);
        send(event("TripStarted", 2, System.currentTimeMillis(), rider));
        send(event("TripCompleted", 3, System.currentTimeMillis(), rider).replace("}", ",\"fare\":0,\"currency\":\"INR\"}"));   // 0: nothing to pay for a trip that does not exist
        await("the next one", () -> GATEWAY.events.size() == 2);
        assertThat(GATEWAY.events.getLast().hasTripCompleted()).as("a gateway that is gone does not stop the queue").isTrue();
        pause(200);
        assertThat(GATEWAY.events).hasSize(2);
    }

    /** The driver is told what the rider did, and the other way round; nobody hears of their own taps. */
    @Test
    void theOtherSideIsTold() {
        UUID who = road.rider();
        UUID driver = road.driver(VehicleTier.MINI, Road.PICKUP);
        road.connect(who);
        UUID id = road.book(who).tripId();
        await("an offer", () -> !GATEWAY.offers.isEmpty());
        trips.accept(UUID.fromString(GATEWAY.offers.getFirst().getOfferId()), driver);
        trips.cancel(id, who, CancelReason.WAITED_TOO_LONG);
        await("told", () -> GATEWAY.events.stream().anyMatch(e -> e.hasTripCancelled()));
        pause(300);
        assertThat(GATEWAY.events.stream().filter(e -> e.hasTripCancelled()).map(e -> e.getTargetUserId())).containsExactly(driver.toString());
        assertThat(GATEWAY.events).noneMatch(e -> e.hasDriverAssigned() && e.getTargetUserId().equals(driver.toString()));
    }
}
