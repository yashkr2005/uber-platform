package com.uber.support;

import com.uber.auth.message.MessageQueue;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SslOptions;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.common.acl.AccessControlEntry;
import org.apache.kafka.common.acl.AclBinding;
import org.apache.kafka.common.acl.AclOperation;
import org.apache.kafka.common.acl.AclPermissionType;
import org.apache.kafka.common.resource.PatternType;
import org.apache.kafka.common.resource.ResourcePattern;
import org.apache.kafka.common.resource.ResourceType;
import org.apache.kafka.common.security.ssl.DefaultSslEngineFactory;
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
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.ConsumerFactory;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Base for integration tests: the whole service against the production topology,
 * in Docker, in the versions of infra/docker-compose.yml. Started once per test
 * run and shared by every test class (one Spring context, one set of containers).
 * Encrypted, with the certificates, logins and rights of the stack, read from its own files:
 * what the app may not do in production, it cannot do here either ({@link AsAdmin}).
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
                // The tests call the app like a browser would, not through Envoy. The real thing: EncryptedConnectionsIT.
                "server.ssl.enabled=false",
                "uber.migrations=run",
                "spring.flyway.locations=classpath:db/migration,classpath:db/guard",   // and a trigger: afterMigrate.sql
                "uber.log-queue=0",   // tests read what was logged; LogQueueTest has the queue
                // Spring Boot turns metric exports off in tests; MetricsIT reads this one.
                "management.prometheus.metrics.export.enabled=true",
                "management.tracing.export.enabled=true",   // the same for traces; they go to Spans
                "spring.jpa.properties.hibernate.generate_statistics=true",
                "uber.dispatch.offer-time=2s", "uber.dispatch.offer-grace=500ms", "uber.dispatch.retry=300ms",   // nobody waits 15 s here
                "uber.trips.cancellation.free-for=2s", "uber.trips.cancellation.driver-waits=2s",
                "uber.payments.provider.poll=100ms", "uber.payments.provider.timeout=500ms", "uber.payments.provider.answer-within=500ms",
                "uber.payments.provider.circuit-breaker.wait-in-open-state=1s",
                "uber.payments.look-for-missed-trips=2h",   // tests have ended trips without a payment; PaymentsIT looks itself
                "uber.safety.ops-mail=it-safety@uber-platform.test",
                "uber.routing.osrm-url=http://127.0.0.1:1",   // nobody there: OsrmIT tests the real one
        })
@Import({IntegrationTest.TestEndpoints.class, Road.class, Spans.class})
public abstract class IntegrationTest {

    protected static final String DB = "uber_core";
    /** Owns the tables. The app logs in as uber_app. */
    protected static final String USER = "uber_admin";
    protected static final String PASSWORD = "it-" + UUID.randomUUID();
    protected static final String APP = "uber_app";
    protected static final String APP_PASSWORD = PASSWORD + "-app";
    private static final Network NETWORK = Network.newNetwork();
    private static final AtomicLong REFUSED = new AtomicLong();

    protected static final PostgreSQLContainer POSTGRES = Certificates.give("postgres", new PostgreSQLContainer(StackImages.of("postgres"))
            .withDatabaseName(DB)
            .withUsername(USER)
            .withPassword(PASSWORD)
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres")   // host name used in infra/pgbouncer.ini
            .withEnv("REPLICATION_PASSWORD", PASSWORD + "-copy")
            .withEnv("APP_DB_PASSWORD", APP_PASSWORD)
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/pg_hba.conf", 0644), "/etc/postgresql/pg_hba.conf")
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/postgres/replica-role.sql", 0644), "/replica-role.sql")
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/postgres/app-role.sql", 0644), "/app-role.sql")
            .withCommand("postgres", "-c", "fsync=off", "-c", "wal_keep_size=256MB", "-c", "hba_file=/etc/postgresql/pg_hba.conf",
                    "-c", "ssl=on", "-c", "ssl_cert_file=/tls/tls.crt", "-c", "ssl_key_file=/tls/tls.key", "-c", "ssl_min_protocol_version=TLSv1.3"));

    /** A real copy of that database, started by the stack's own script. */
    protected static final GenericContainer<?> REPLICA = Certificates.give("postgres-replica", new GenericContainer<>(StackImages.of("postgres"))
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres-replica")   // also in infra/pgbouncer.ini
            .withEnv("PRIMARY_HOST", "postgres")
            .withEnv("REPLICATION_PASSWORD", PASSWORD + "-copy")
            .withEnv("SHARED_BUFFERS", "32MB")
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/pg_hba.conf", 0644), "/etc/postgresql/pg_hba.conf")
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/postgres/start-replica.sh", 0755), "/start-replica.sh")
            .withCreateContainerCmdModifier(cmd -> cmd.withUser("postgres"))
            .waitingFor(Wait.forLogMessage(".*ready to accept read-only connections.*", 1)), "bash", "/start-replica.sh");

    protected static final GenericContainer<?> PGBOUNCER = Certificates.give("pgbouncer", new GenericContainer<>(StackImages.of("edoburu/pgbouncer"))
            .dependsOn(POSTGRES)
            .withNetwork(NETWORK)
            .withEnv("DB_USER", APP)
            .withEnv("DB_PASSWORD", APP_PASSWORD)
            .withEnv("AUTH_TYPE", "scram-sha-256")
            .withEnv("MONITOR_DB_PASSWORD", PASSWORD)
            .withEnv("PGPASSWORD", PASSWORD)   // lets tests' psql log in to the console as uber_monitor
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/pgbouncer.ini", 0644), "/etc/pgbouncer/pgbouncer.ini")
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/pgbouncer/start.sh", 0755), "/pgbouncer-start.sh")
            .withCommand("/usr/bin/pgbouncer", "/etc/pgbouncer/pgbouncer.ini")
            .withExposedPorts(5432)
            .waitingFor(Wait.forListeningPort()), "sh", "/pgbouncer-start.sh");

    protected static final GenericContainer<?> REDIS = Certificates.give("redis", new GenericContainer<>(StackImages.of("redis"))
            .withEnv("REDIS_PASSWORD_CORE", PASSWORD + "-core")
            .withEnv("REDIS_PASSWORD_ADMIN", PASSWORD)
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/redis/start.sh", 0644), "/start.sh")
            .withCopyFileToContainer(MountableFile.forHostPath("../../infra/redis/users.acl", 0644), "/users.acl")
            .withCommand("redis-server", "--save", "", "--port", "0", "--tls-port", "6379", "--tls-protocols", "TLSv1.3", "--tls-auth-clients", "no",
                    "--tls-cert-file", "/tls/tls.crt", "--tls-key-file", "/tls/tls.key", "--tls-ca-cert-file", "/tls/ca.crt")
            .withExposedPorts(6379)
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1)), "sh", "/start.sh");

    /**
     * The stack's version, compiled to a native program: the same broker with a
     * quarter of the memory, up in a second. It knows its clients by their certificates.
     */
    protected static final KafkaContainer KAFKA = Certificates.give("kafka",
            new KafkaContainer(StackImages.of("apache/kafka").replace("kafka:", "kafka-native:"))
                    .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")
                    .withEnv("KAFKA_LISTENER_SECURITY_PROTOCOL_MAP", "BROKER:SSL,PLAINTEXT:SSL,CONTROLLER:SSL")   // "PLAINTEXT" is only what it is called here
                    .withEnv("KAFKA_SSL_CLIENT_AUTH", "required")
                    .withEnv("KAFKA_SSL_ENABLED_PROTOCOLS", "TLSv1.3")
                    .withEnv("KAFKA_SSL_KEYSTORE_TYPE", "PEM").withEnv("KAFKA_SSL_KEYSTORE_LOCATION", "/tls/tls.pem")
                    .withEnv("KAFKA_SSL_TRUSTSTORE_TYPE", "PEM").withEnv("KAFKA_SSL_TRUSTSTORE_LOCATION", "/tls/ca.crt")
                    .withEnv("KAFKA_SSL_PRINCIPAL_MAPPING_RULES", "RULE:^CN=([a-z-]+),.*$/$1/")
                    .withEnv("KAFKA_AUTHORIZER_CLASS_NAME", "org.apache.kafka.metadata.authorizer.StandardAuthorizer")
                    .withEnv("KAFKA_SUPER_USERS", "User:kafka")
                    .withStartupAttempts(3));   // once in many runs its start script is still being written: "text file busy"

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
        createLoginsAndCopy();
        try (Admin admin = Admin.create(kafkaAs("kafka"))) {
            admin.createTopics(Stream.of("driver.location", "trip.events", "trip.events.DLT", "safety.alerts", MessageQueue.TOPIC)
                    .map(topic -> new NewTopic(topic, 12, (short) 1)).toList()).all().toCompletionStage().toCompletableFuture().join();
            admin.createAcls(kafkaRights()).all().toCompletionStage().toCompletableFuture().join();
        }
    }

    /** infra/kafka/rights.txt, as setup.sh reads it. */
    private static List<AclBinding> kafkaRights() {
        try {
            return Files.readAllLines(Path.of("../../infra/kafka/rights.txt")).stream()
                    .map(line -> line.replaceFirst("#.*", "").strip()).filter(line -> !line.isEmpty()).map(line -> line.split("\\s+"))
                    .map(word -> new AclBinding(new ResourcePattern(ResourceType.fromString(word[2]), word[3], PatternType.LITERAL),
                            new AccessControlEntry("User:" + word[0], "*", AclOperation.fromString(word[1].replaceAll("(?<=[a-z])(?=[A-Z])", "_")), AclPermissionType.ALLOW)))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Settings of a Kafka client that acts as this service; "kafka" may do everything. */
    protected static Map<String, Object> kafkaAs(String service) {
        return Certificates.kafkaAs(service, KAFKA.getBootstrapServers());
    }

    private static void createLoginsAndCopy() {
        try {
            var role = POSTGRES.execInContainer("psql", "-U", USER, "-d", DB, "-f", "/app-role.sql", "-f", "/replica-role.sql");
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
        registry.add("TLS_DIR", () -> Certificates.dir("core-platform").toString());
        registry.add("spring.datasource.username", () -> APP);
        registry.add("spring.datasource.password", () -> APP_PASSWORD);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", () -> USER);
        registry.add("spring.flyway.password", () -> PASSWORD);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> PASSWORD + "-core");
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

    /**
     * A test that froze Redis leaves an open circuit breaker behind, or one that is closed but remembers the failed calls
     * of the last five seconds: one more, and it opens in the middle of the next test. So it has to forget them.
     */
    @BeforeEach
    protected void awaitRedis() {
        Road.await("Redis, and a circuit breaker that has forgotten the last test", () -> {
            try {
                redisOfTheApp.hasKey("auth:any");
            } catch (DataAccessException e) {
                return false;
            }
            if (breakerOfRedis.getState() == CircuitBreaker.State.CLOSED && breakerOfRedis.getMetrics().getNumberOfFailedCalls() == 0) {
                return true;
            }
            breakerOfRedis.reset();   // and look again: a call of the test before may still be on its way
            return false;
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

    /**
     * What Redis refuses the app, it mostly gets over: no surge, a slower answer, a warning in the log. So a right that
     * is missing in infra/redis/users.acl would not fail a test by itself. It was HMSET, and there was no surge at all.
     */
    @AfterEach
    void redisHasRefusedNothing() throws Exception {
        Properties stats = Admins.REDIS_ADMIN.execute((RedisCallback<Properties>) redis -> redis.serverCommands().info("stats"));
        long now = stats.stringPropertyNames().stream().filter(name -> name.startsWith("acl_access_denied_")).mapToLong(name -> Long.parseLong(stats.getProperty(name))).sum();
        long before = REFUSED.getAndSet(now);
        if (now != before) {
            throw new AssertionError("Redis has refused something:\n" + REDIS.execInContainer("redis-cli", "--tls", "--cacert", "/tls/ca.crt",
                    "--no-auth-warning", "--user", "admin", "--pass", PASSWORD, "ACL", "LOG", "3").getStdout());
        }
    }

    /** Empty, on the same server. Close it when the test is over. */
    protected static OwnDatabase ownDatabase(String name) {
        return new OwnDatabase(name, JdbcClient.create(Admins.JDBC), POSTGRES.getJdbcUrl(), USER, PASSWORD);
    }

    /** For a reader that is not a part of the app: Kafka lets the app join its own groups only. */
    protected static Consumer<String, String> readerOf(ConsumerFactory<String, String> consumers) {
        Properties login = new Properties();
        kafkaAs("kafka").forEach((name, value) -> login.setProperty(name, value.toString()));
        login.setProperty("ssl.engine.factory.class", DefaultSslEngineFactory.class.getName());
        return consumers.createConsumer("it-" + UUID.randomUUID(), null, null, login);
    }

    protected static String pgBouncerUrl(String database) {
        return "jdbc:postgresql://%s:%d/%s".formatted(PGBOUNCER.getHost(), PGBOUNCER.getMappedPort(5432), database);
    }

    /** One pool and one connection for the whole run, whatever contexts there are. */
    private static final class Admins {
        private static final JdbcTemplate JDBC = new JdbcTemplate(ownerOfTheTables());
        private static final StringRedisTemplate REDIS_ADMIN = redis();

        private static DataSource ownerOfTheTables() {
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(POSTGRES.getJdbcUrl());
            config.setUsername(USER);
            config.setPassword(PASSWORD);
            config.setMaximumPoolSize(20);
            config.setMinimumIdle(1);
            config.addDataSourceProperty("sslmode", "verify-full");
            config.addDataSourceProperty("sslrootcert", Certificates.authority().toString());
            return new HikariDataSource(config);
        }

        private static StringRedisTemplate redis() {
            RedisStandaloneConfiguration server = new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379));
            server.setUsername("admin");
            server.setPassword(PASSWORD);
            LettuceConnectionFactory connections = new LettuceConnectionFactory(server, LettuceClientConfiguration.builder()
                    .clientOptions(ClientOptions.builder().sslOptions(SslOptions.builder().trustManager(Certificates.authority().toFile()).build()).build())
                    .commandTimeout(Duration.ofSeconds(5)).useSsl().build());
            connections.afterPropertiesSet();
            connections.start();
            return new StringRedisTemplate(connections);
        }
    }

    /** Test-only endpoints, open without a token (they exist only in tests). */
    @TestConfiguration
    public static class TestEndpoints {

        @Bean(defaultCandidate = false)   // nobody in the app gets it by accident
        @AsAdmin
        JdbcTemplate jdbcOfTheOwner() {
            return Admins.JDBC;
        }

        @Bean(defaultCandidate = false)
        @AsAdmin
        StringRedisTemplate redisOfTheAdmin() {
            return Admins.REDIS_ADMIN;
        }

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

    /** Log lines without their times: whoever looks for the latitude 12.955 in them also finds it in 18:17:12.955. */
    protected static String withoutTimes(String log) {
        return log.replaceAll("\\d\\d:\\d\\d:\\d\\d\\.\\d+", "");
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
