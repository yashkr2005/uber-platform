package com.uber.common.kafka;

import com.uber.support.Certificates;
import com.uber.support.IntegrationTest;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.acl.AccessControlEntry;
import org.apache.kafka.common.acl.AclBinding;
import org.apache.kafka.common.acl.AclOperation;
import org.apache.kafka.common.acl.AclPermissionType;
import org.apache.kafka.common.resource.PatternType;
import org.apache.kafka.common.resource.ResourcePattern;
import org.apache.kafka.common.resource.ResourceType;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.listener.MessageListenerContainer;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Kafka is down while a new pod starts: the pod starts, and listens as soon as Kafka is there. */
class ListenerStarterIT extends IntegrationTest {

    private final ApplicationContext app = Mockito.mock(ApplicationContext.class);
    private final CountDownLatch received = new CountDownLatch(1);
    @Autowired
    private KafkaListenerEndpointRegistry listenersOfTheApp;
    @Autowired
    private KafkaProperties settings;

    /** Payments and news for the phones go through Kafka. When it is back, so are they: every connection tries once a second. */
    @Test
    void afterAnOutageNobodyWaitsLongForTheNextTry() {
        for (Map<String, Object> client : List.of(settings.buildConsumerProperties(), settings.buildProducerProperties())) {
            assertThat(Long.parseLong(client.get("reconnect.backoff.max.ms").toString())).isLessThanOrEqualTo(1_000);
        }
    }

    @Test
    void aListenerStartsOnceKafkaCanBeFound() throws Exception {
        DefaultKafkaConsumerFactory<String, String> kafka = kafkaAt("kafka-is-down.invalid:9092");
        ConcurrentMessageListenerContainer<String, String> listener = listener(kafka);
        ListenerStarter starter = starter(listener);

        starter.startMissing();
        starter.startMissing();
        assertThat(listener.isRunning()).as("no exception, and it does not pretend to run").isFalse();

        kafka.updateConfigs(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()));
        starter.startMissing();
        assertThat(listener.isRunning()).isTrue();
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(kafkaAs("location-gateway"),
                new StringSerializer(), new StringSerializer())) {
            for (int i = 0; i < 100 && !received.await(200, TimeUnit.MILLISECONDS); i++) {
                producer.send(new ProducerRecord<>("driver.location", "k", "{}"));
            }
        }
        assertThat(received.getCount()).as("it really reads").isZero();

        listener.stop();
        starter.startMissing();
        assertThat(listener.isRunning()).as("stopped later on purpose: not our business").isFalse();
    }

    /**
     * Kafka came back with an empty disk. For a moment nobody had any rights, and every listener ended for good.
     * Then they were told to try again by themselves. They did read again, but in between they never waited for
     * anything: two of them were enough to keep both CPUs of a small pod busy, and it answered nobody.
     */
    @Test
    void aListenerThatMayNotReadForAWhileReadsAgainAndRestsInBetween(
            @Autowired @Qualifier(DeadLetters.FACTORY) ConcurrentKafkaListenerContainerFactory<Object, Object> factory) throws Exception {
        String name = "it.rights." + UUID.randomUUID();
        List<AclBinding> rights = Stream.of(ResourceType.TOPIC, ResourceType.GROUP).map(kind -> new AclBinding(
                new ResourcePattern(kind, name, PatternType.LITERAL),
                new AccessControlEntry("User:core-platform", "*", AclOperation.READ, AclPermissionType.ALLOW))).toList();
        AtomicInteger read = new AtomicInteger();
        try (Admin admin = Admin.create(kafkaAs("kafka"));
             KafkaProducer<String, String> producer = new KafkaProducer<>(kafkaAs("kafka"), new StringSerializer(), new StringSerializer())) {
            admin.createTopics(List.of(new NewTopic(name, 2, (short) 1))).all().get();
            ConcurrentMessageListenerContainer<Object, Object> listener = factory.createContainer(name);
            listener.getContainerProperties().setGroupId(name);
            listener.setConcurrency(2);
            listener.setBeanName(name);
            listener.setupMessageListener((MessageListener<Object, Object>) record -> read.incrementAndGet());
            ListenerStarter starter = starter(listener);
            starter.startMissing();
            try {
                await("it has ended: it has no right to read this", () -> !listener.isRunning() && !listener.isChildRunning());
                admin.createAcls(rights).all().get();
                await("now it has", () -> {
                    starter.startMissing();
                    producer.send(new ProducerRecord<>(name, UUID.randomUUID().toString(), "{}"));
                    return read.get() > 0;
                });
                // The same while it reads. This is what a new disk looks like to a pod that has been running for days.
                admin.deleteAcls(rights.stream().map(AclBinding::toFilter).toList()).all().get();
                await("it has ended again", () -> !listener.isRunning() && !listener.isChildRunning());
                admin.createAcls(rights).all().get();
                starter.startMissing();
                assertThat(listener.getContainers()).as("both are there again").hasSize(2).allMatch(MessageListenerContainer::isRunning);
                int before = read.get();
                await("it reads again", () -> {
                    producer.send(new ProducerRecord<>(name, UUID.randomUUID().toString(), "{}"));
                    return read.get() > before;
                });
                long busy = computingTimeOf(name);
                Thread.sleep(3_000);
                assertThat(Duration.ofNanos(computingTimeOf(name) - busy)).as("they wait for the next record").isLessThan(Duration.ofSeconds(1));
            } finally {
                listener.stop();
                admin.deleteAcls(rights.stream().map(AclBinding::toFilter).toList()).all().get();
                admin.deleteTopics(List.of(name)).all().get();
            }
        }
        assertThat(listenersOfTheApp.getListenerContainers()).isNotEmpty()
                .allSatisfy(ours -> assertThat(ours.getContainerProperties().getAuthExceptionRetryInterval()).as(ours.getListenerId()).isNull());
    }

    /** On virtual threads, one consumer that runs in circles would take a CPU away from all requests. */
    @Test
    void everyConsumerOfTheAppHasARealThreadOfItsOwn() {
        assertThat(listenersOfTheApp.getListenerContainers()).isNotEmpty().allSatisfy(ours -> {
            int consumers = ((ConcurrentMessageListenerContainer<?, ?>) ours).getConcurrency();
            assertThat(threadsOf(ours.getListenerId())).as(ours.getListenerId()).hasSize(consumers);
        });
    }

    /** While a pod shuts down it still finishes requests for up to 30 s. It must not join the group again meanwhile. */
    @Test
    void aStoppingPodStartsNoListener() {
        ConcurrentMessageListenerContainer<String, String> before = listener(kafkaAt(KAFKA.getBootstrapServers()));
        ListenerStarter starter = starter(before);
        starter.onClose(new ContextClosedEvent(Mockito.mock(ApplicationContext.class)));   // another context, e.g. the management server's
        starter.startMissing();
        assertThat(before.isRunning()).as("only the end of the app itself counts").isTrue();
        before.stop();

        ConcurrentMessageListenerContainer<String, String> after = listener(kafkaAt(KAFKA.getBootstrapServers()));
        starter = starter(after);
        starter.onClose(new ContextClosedEvent(app));
        starter.startMissing();
        assertThat(after.isRunning()).isFalse();
    }

    /** One listener that Spring starts itself is enough, and the app needs Kafka to start again. */
    @Test
    void noListenerOfTheAppStartsWithoutUs() {
        assertThat(listenersOfTheApp.getListenerContainers()).isNotEmpty()
                .allSatisfy(listener -> assertThat(listener.isAutoStartup()).as(listener.getListenerId()).isFalse());
    }

    private static void await(String what, BooleanSupplier isSo) throws InterruptedException {
        for (Instant until = Instant.now().plusSeconds(40); !isSo.getAsBoolean(); Thread.sleep(200)) {
            assertThat(Instant.now()).as(what).isBefore(until);
        }
    }

    /** Only real threads are in this list. Spring names them after the listener. */
    private static List<Thread> threadsOf(String listener) {
        return Thread.getAllStackTraces().keySet().stream().filter(thread -> thread.getName().startsWith(listener + "-")).toList();
    }

    private static long computingTimeOf(String listener) {
        List<Thread> threads = threadsOf(listener);
        assertThat(threads).hasSize(2);
        return threads.stream().mapToLong(thread -> ManagementFactory.getThreadMXBean().getThreadCpuTime(thread.threadId())).sum();
    }

    private ListenerStarter starter(ConcurrentMessageListenerContainer<?, ?> listener) {
        KafkaListenerEndpointRegistry registry = Mockito.mock(KafkaListenerEndpointRegistry.class);
        Mockito.when(registry.getListenerContainers()).thenReturn(List.of(listener));
        return new ListenerStarter(registry, app);
    }

    private static DefaultKafkaConsumerFactory<String, String> kafkaAt(String servers) {
        Map<String, Object> settings = Certificates.kafkaAs("kafka", servers);
        settings.put("auto.offset.reset", "earliest");
        return new DefaultKafkaConsumerFactory<>(settings, new StringDeserializer(), new StringDeserializer());
    }

    private ConcurrentMessageListenerContainer<String, String> listener(DefaultKafkaConsumerFactory<String, String> kafka) {
        ContainerProperties properties = new ContainerProperties("driver.location");
        properties.setGroupId("it-" + UUID.randomUUID());
        properties.setMessageListener((MessageListener<String, String>) record -> received.countDown());
        ConcurrentMessageListenerContainer<String, String> listener = new ConcurrentMessageListenerContainer<>(kafka, properties);
        listener.setBeanName("test");
        return listener;
    }
}
