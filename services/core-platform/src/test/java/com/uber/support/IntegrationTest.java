package com.uber.support;

import com.uber.auth.message.MessageQueue;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Base for integration tests: the whole service against the production topology,
 * in Docker, in the versions of infra/docker-compose.yml. Started once per test
 * run and shared by every test class (one Spring context, one set of containers):
 * <pre>
 *   app queries ──► PgBouncer (infra/pgbouncer.ini, transaction pooling) ──► PostgreSQL 16
 *   Flyway      ─────────────────────────────────────────────────────────► PostgreSQL 16
 *   app         ──► Redis (with its Bloom filter)
 *   app         ──► Kafka (the topics of the stack with 12 partitions, never created by accident)
 *   app         ──► Mailpit (a real mail server that keeps what it gets)
 *   app         ──► FakeTurnstile (stands in for Cloudflare)
 *   app         ──► FakeGateway (stands in for location-gateway, over real gRPC)
 *   app         ──► PaymentSimulator (the same file as the stack's, inside this JVM)
 *   app history ──► PgBouncer ──► a real copy of that PostgreSQL, fed by streaming replication
 * </pre>
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "management.server.port=0",
                // Spring Boot turns metric exports off in tests; MetricsIT reads this one.
                "management.prometheus.metrics.export.enabled=true",
                "management.tracing.export.enabled=true",   // the same for traces; they go to Spans
                "spring.jpa.properties.hibernate.generate_statistics=true",
                "uber.dispatch.offer-time=2s", "uber.dispatch.offer-grace=500ms", "uber.dispatch.retry=300ms",   // nobody waits 15 s here
                "uber.trips.cancellation.free-for=2s", "uber.trips.cancellation.driver-waits=2s",
                "uber.payments.provider.poll=100ms", "uber.payments.provider.timeout=500ms", "uber.payments.provider.answer-within=500ms",
                "uber.payments.provider.circuit-breaker.wait-in-open-state=1s",
                "uber.safety.ops-mail=it-safety@uber-platform.test",
                "uber.routing.osrm-url=http://127.0.0.1:1",   // nobody there: OsrmIT tests the real one
        })
@Import({IntegrationTest.TestEndpoints.class, Road.class, Spans.class})
public abstract class IntegrationTest {

    protected static final String DB = "uber_core";
    protected static final String USER = "uber_admin";
    protected static final String PASSWORD = "it-" + UUID.randomUUID();
    private static final Network NETWORK = Network.newNetwork();

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(StackImages.of("postgres"))
            .withDatabaseName(DB)
            .withUsername(USER)
            .withPassword(PASSWORD)
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres")   // host name used in infra/pgbouncer.ini
            .withEnv("REPLICATION_PASSWORD", PASSWORD + "-copy")
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/pg_hba.conf", 0644), "/etc/postgresql/pg_hba.conf")
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/postgres/replica-role.sql", 0644), "/replica-role.sql")
            .withCommand("postgres", "-c", "fsync=off", "-c", "wal_keep_size=256MB", "-c", "hba_file=/etc/postgresql/pg_hba.conf");

    /** A real copy of that database, started by the stack's own script. */
    protected static final GenericContainer<?> REPLICA = new GenericContainer<>(StackImages.of("postgres"))
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres-replica")   // also in infra/pgbouncer.ini
            .withEnv("PRIMARY_HOST", "postgres")
            .withEnv("REPLICATION_PASSWORD", PASSWORD + "-copy")
            .withEnv("SHARED_BUFFERS", "32MB")
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/pg_hba.conf", 0644), "/etc/postgresql/pg_hba.conf")
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/postgres/start-replica.sh", 0755), "/start-replica.sh")
            .withCreateContainerCmdModifier(cmd -> cmd.withUser("postgres").withEntrypoint("bash", "/start-replica.sh"))
            .waitingFor(Wait.forLogMessage(".*ready to accept read-only connections.*", 1));

    protected static final GenericContainer<?> PGBOUNCER = new GenericContainer<>(StackImages.of("edoburu/pgbouncer"))
            .dependsOn(POSTGRES)
            .withNetwork(NETWORK)
            .withEnv("DB_USER", USER)
            .withEnv("DB_PASSWORD", PASSWORD)
            .withEnv("AUTH_TYPE", "scram-sha-256")
            .withEnv("PGPASSWORD", PASSWORD)   // lets tests' psql log in to the admin console
            .withCopyFileToContainer(
                    MountableFile.forHostPath("../../infra/pgbouncer.ini", 0644),
                    "/etc/pgbouncer/pgbouncer.ini")
            .withExposedPorts(5432)
            .waitingFor(Wait.forListeningPort());

    protected static final GenericContainer<?> REDIS = new GenericContainer<>(StackImages.of("redis"))
            .withExposedPorts(6379)
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));

    /**
     * The stack's version, compiled to a native program: the same broker with a
     * quarter of the memory, up in a second.
     */
    protected static final KafkaContainer KAFKA = new KafkaContainer(StackImages.of("apache/kafka").replace("kafka:", "kafka-native:"))
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")
            .withStartupAttempts(3);   // once in many runs its start script is still being written: "text file busy"

    protected static final Mailpit MAILPIT = new Mailpit();
    protected static final FakeTurnstile TURNSTILE = FakeTurnstile.start();
    protected static final FakeGateway GATEWAY = FakeGateway.start();
    protected static final TestKeys KEYS = TestKeys.generate();
    protected static final String PAYMENT_API_KEY = "it-key-" + UUID.randomUUID();
    protected static final String PAYMENT_WEBHOOK_SECRET = "it-webhook-" + UUID.randomUUID();
    protected static final PaymentSimulator PROVIDER = PaymentSimulator.start(PAYMENT_API_KEY, PAYMENT_WEBHOOK_SECRET);

    static {
        // Started once for the whole run; Testcontainers removes them when the JVM exits.
        Startables.deepStart(POSTGRES, PGBOUNCER, REDIS, KAFKA, MAILPIT).join();
        startReplica();
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            admin.createTopics(Stream.of("driver.location", "trip.events", "trip.events.DLT", "safety.alerts", MessageQueue.TOPIC)
                    .map(topic -> new NewTopic(topic, 12, (short) 1)).toList()).all().toCompletionStage().toCompletableFuture().join();
        }
    }

    private static void startReplica() {
        try {
            var role = POSTGRES.execInContainer("psql", "-U", USER, "-d", DB, "-f", "/replica-role.sql");
            if (role.getExitCode() != 0) {
                throw new IllegalStateException(role.getStderr());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        REPLICA.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> pgBouncerUrl(DB));
        registry.add("spring.datasource.username", () -> USER);
        registry.add("spring.datasource.password", () -> PASSWORD);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", () -> USER);
        registry.add("spring.flyway.password", () -> PASSWORD);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("uber.pricing.quote.signing-key", KEYS::quoteKey);
        registry.add("uber.trips.pin-key", KEYS::pinKey);
        registry.add("uber.gateway.grpc-token", () -> FakeGateway.TOKEN);
        registry.add("uber.gateway.address", GATEWAY::address);
        registry.add("uber.auth.jwt-private-key", KEYS::signingKeyPkcs8);
        registry.add("uber.auth.phone-pepper", KEYS::phonePepper);
        registry.add("uber.auth.pii-key", KEYS::piiKey);
        registry.add("uber.auth.captcha.secret-key", () -> FakeTurnstile.SECRET);
        registry.add("uber.auth.captcha.verify-url", TURNSTILE::verifyUrl);
        registry.add("uber.auth.dev-integrations-allowed", () -> "true");   // the dev SMS outbox, mail without TLS
        registry.add("uber.messages.email[0].name", () -> "mailpit");
        registry.add("uber.messages.email[0].host", MAILPIT::getHost);
        registry.add("uber.messages.email[0].port", MAILPIT::smtpPort);
        registry.add("uber.messages.email[0].tls", () -> "false");
        registry.add("uber.messages.email[0].login", () -> "false");
        registry.add("uber.payments.provider.url", () -> "http://127.0.0.1:" + PROVIDER.port());
        registry.add("uber.payments.provider.api-key", () -> PAYMENT_API_KEY);
        registry.add("uber.payments.provider.webhook-secret", () -> PAYMENT_WEBHOOK_SECRET);
        registry.add("uber.replica.url", () -> pgBouncerUrl("uber_core_replica"));
        registry.add("uber.redis.circuit-breaker.wait-in-open-state", () -> "2s");   // shorter, for the outage test
    }

    @Autowired
    private StringRedisTemplate redisOfTheApp;
    @Autowired
    private CircuitBreaker breakerOfRedis;
    @Autowired
    private DataSource poolOfTheApp;
    @Value("${local.server.port}")
    private int portOfTheApp;

    /** The provider sends its messages here. The app's port is known only now. */
    @BeforeEach
    void theProviderKnowsUs() {
        PROVIDER.webhookUrl = "http://127.0.0.1:" + portOfTheApp + "/api/v1/webhooks/payments";
    }

    /** A test that froze Redis leaves an open circuit breaker behind. It closes by itself, after a pause and a few good calls. */
    @BeforeEach
    protected void awaitRedis() {
        Road.await("Redis, and a closed circuit breaker", () -> {
            try {
                redisOfTheApp.hasKey("any");
            } catch (DataAccessException e) {
                return false;
            }
            return breakerOfRedis.getState() == CircuitBreaker.State.CLOSED;
        });
    }

    /**
     * A connection that nobody gives back is gone until the restart, and after 20 of them so is the service. One look
     * at a driver's history cost one, and no test noticed: they looked less than 20 times. So every test is asked.
     */
    @AfterEach
    protected void everyConnectionIsBack() throws SQLException {
        HikariPoolMXBean pool = poolOfTheApp.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        Road.await("every database connection to be back in the pool", () -> pool.getActiveConnections() == 0);
    }

    protected static String pgBouncerUrl(String database) {
        return "jdbc:postgresql://%s:%d/%s".formatted(PGBOUNCER.getHost(), PGBOUNCER.getMappedPort(5432), database);
    }

    /** Test-only endpoints, open without a token (they exist only in tests). */
    @TestConfiguration
    public static class TestEndpoints {

        @Bean
        @Order(0)
        SecurityFilterChain testEndpointsAreOpen(HttpSecurity http) throws Exception {
            return http.securityMatcher("/__it/**")
                    .authorizeHttpRequests(requests -> requests.anyRequest().permitAll())
                    .build();
        }

        @Bean
        ThreadProbeController threadProbeController() {
            return new ThreadProbeController();
        }

        @Bean
        FailureProbeController failureProbeController() {
            return new FailureProbeController();
        }
    }

    /**
     * Reports whether the request was served on a virtual thread. @TestComponent
     * keeps component scanning (which also sees test classes under com.uber) from
     * registering it a second time next to the @Bean above.
     */
    @TestComponent
    @RestController
    public static class ThreadProbeController {
        @GetMapping("/__it/thread")
        String thread() {
            return Thread.currentThread().isVirtual() ? "virtual" : "platform";
        }
    }

    /** Fails on purpose, to check what a client sees when something breaks. */
    @TestComponent
    @RestController
    public static class FailureProbeController {
        public static final String BUG_DETAIL = "leaky-detail: SELECT * FROM users failed on db-primary.internal:5432";

        /** A bug: an exception nobody handles, with a message that must not leak. */
        @GetMapping("/__it/fail/bug")
        String bug() {
            throw new IllegalStateException(BUG_DETAIL);
        }

        /** What a database outage looks like when a query starts (Hikari found no connection in 2 s). */
        @GetMapping("/__it/fail/database")
        String database() {
            throw new CannotCreateTransactionException("Could not open JPA EntityManager for transaction");
        }

        /** Spring Security's exceptions must keep their 401/403, not become 500. */
        @GetMapping("/__it/fail/denied")
        String denied() {
            throw new AccessDeniedException("not yours");
        }
    }
}
