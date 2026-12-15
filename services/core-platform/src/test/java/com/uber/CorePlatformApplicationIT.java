package com.uber;

import com.zaxxer.hikari.HikariDataSource;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Import;
import com.uber.common.db.TripPartitionMaintenance;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Boots the whole service against the production topology, in Docker:
 * <pre>
 *   app queries ──► PgBouncer (infra/pgbouncer.ini, transaction pooling) ──► PostgreSQL 16
 *   Flyway      ─────────────────────────────────────────────────────────► PostgreSQL 16
 * </pre>
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.server.port=0")
@Import(CorePlatformApplicationIT.ThreadProbeController.class)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class CorePlatformApplicationIT {

    private static final String DB = "uber_core";
    private static final String USER = "uber_admin";
    private static final String PASSWORD = "it-" + UUID.randomUUID();
    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16.16-alpine")
            .withDatabaseName(DB)
            .withUsername(USER)
            .withPassword(PASSWORD)
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres");   // host name used in infra/pgbouncer.ini

    @Container
    static final GenericContainer<?> PGBOUNCER = new GenericContainer<>("edoburu/pgbouncer:v1.23.1-p0")
            .dependsOn(POSTGRES)
            .withNetwork(NETWORK)
            .withEnv("DB_USER", USER)
            .withEnv("DB_PASSWORD", PASSWORD)
            .withEnv("AUTH_TYPE", "scram-sha-256")
            .withEnv("PGPASSWORD", PASSWORD)   // lets the test's psql log in to the admin console
            .withCopyFileToContainer(
                    MountableFile.forHostPath("../../infra/pgbouncer.ini", 0644),
                    "/etc/pgbouncer/pgbouncer.ini")
            .withExposedPorts(5432)
            .waitingFor(Wait.forListeningPort());

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> pgBouncerUrl(DB));
        registry.add("spring.datasource.username", () -> USER);
        registry.add("spring.datasource.password", () -> PASSWORD);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", () -> USER);
        registry.add("spring.flyway.password", () -> PASSWORD);
    }

    private static String pgBouncerUrl(String database) {
        return "jdbc:postgresql://%s:%d/%s".formatted(PGBOUNCER.getHost(), PGBOUNCER.getMappedPort(5432), database);
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DataSource dataSource;

    @Autowired
    TripPartitionMaintenance tripPartitions;

    @Autowired
    ScheduledTaskHolder scheduledTasks;

    @Autowired
    WebServerApplicationContext webServerContext;

    @Value("${local.server.port}")
    int serverPort;

    @Value("${local.management.port}")
    int managementPort;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    // --- Flyway ---------------------------------------------------------------

    @Test
    void flywayAppliedV1AndV2OnStartup() {
        List<Map<String, Object>> history = jdbc.queryForList(
                "SELECT version, success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank");
        assertThat(history).extracting(row -> row.get("version")).containsExactly("1", "2");
        assertThat(history).allSatisfy(row -> assertThat(row.get("success")).isEqualTo(true));

        Integer tables = jdbc.queryForObject("""
                SELECT count(*) FROM pg_tables
                WHERE schemaname = 'public'
                  AND tablename IN ('users', 'drivers', 'trips', 'ledger_transactions', 'ledger_entries', 'outbox_events')
                """, Integer.class);
        assertThat(tables).isEqualTo(6);

        Integer tripPartitions = jdbc.queryForObject(
                "SELECT count(*) FROM pg_inherits WHERE inhparent = 'trips'::regclass", Integer.class);
        assertThat(tripPartitions).as("current month + 3 ahead").isEqualTo(4);
    }

    // --- Partition upkeep job ------------------------------------------------

    @Test
    void partitionJobIsScheduledDailyIdempotentAndRecreatesAMissingMonth() {
        assertThat(scheduledTasks.getScheduledTasks().stream()
                .map(task -> task.getTask())
                .filter(CronTask.class::isInstance)
                .map(task -> ((CronTask) task).getExpression()))
                .as("daily at 00:05 UTC").contains("0 5 0 * * *");

        assertThat(tripPartitions.ensureTripPartitions()).as("V2 already created all four").isZero();

        // Simulate the furthest month being missing: the job must create exactly it.
        String furthest = jdbc.queryForObject("""
                SELECT max(c.relname) FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
                WHERE i.inhparent = 'trips'::regclass
                """, String.class);
        jdbc.execute("DROP TABLE " + furthest);

        assertThat(tripPartitions.ensureTripPartitions()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM pg_inherits WHERE inhparent = 'trips'::regclass", Integer.class))
                .isEqualTo(4);
    }

    // --- PgBouncer + prepared statements -------------------------------------

    /**
     * With the default prepareThreshold (5), PgJDBC switches to named server-side
     * prepared statements. Many clients run them concurrently, one transaction
     * per execution, so PgBouncer keeps moving them between Postgres connections.
     * This only works because infra/pgbouncer.ini sets max_prepared_statements.
     * With it set to 0, two app connections that both named their statement "S_1"
     * land on the same Postgres connection and this test fails with:
     * prepared statement "S_1" already exists (or "does not exist" when a
     * statement lands on a connection that never prepared it).
     */
    @Test
    void serverSidePreparedStatementsWorkThroughPgBouncerTransactionPooling() throws Exception {
        int clients = 8;
        int executionsPerClient = 50;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Integer>> work = new ArrayList<>();
            for (int i = 0; i < clients; i++) {
                work.add(() -> runSamePreparedStatement(executionsPerClient));
            }
            for (Future<Integer> result : pool.invokeAll(work)) {
                assertThat(result.get()).isEqualTo(executionsPerClient);
            }
        }

        // PgBouncer's own view: prepared statements held per client connection
        // (the app's pool) and per Postgres server connection.
        assertThat(preparedStatementCounts("CLIENTS"))
                .as("the app's connections created named server-side prepared statements")
                .anyMatch(count -> count > 0);
        assertThat(preparedStatementCounts("SERVERS").stream().filter(count -> count > 0).count())
                .as("PgBouncer re-prepared them on more than one Postgres connection")
                .isGreaterThanOrEqualTo(2);
    }

    private int runSamePreparedStatement(int times) throws SQLException {
        int done = 0;
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT count(*) FROM users WHERE role = ? AND deleted_at IS NULL")) {
            for (int i = 0; i < times; i++) {
                statement.setString(1, "RIDER");
                try (ResultSet rs = statement.executeQuery()) {
                    rs.next();
                    done++;
                }
            }
        }
        return done;
    }

    /**
     * Runs SHOW CLIENTS / SHOW SERVERS on PgBouncer's admin console with the psql
     * inside the PgBouncer container, and returns the prepared_statements column
     * for connections to our database.
     */
    private static List<Integer> preparedStatementCounts(String what) throws Exception {
        var result = PGBOUNCER.execInContainer("psql", "-h", "127.0.0.1", "-p", "5432", "-U", USER,
                "-d", "pgbouncer", "-A", "-F", "|", "-P", "footer=off", "-c", "SHOW " + what);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();

        List<String> lines = result.getStdout().lines().toList();
        List<String> header = List.of(lines.getFirst().split("\\|", -1));
        int database = header.indexOf("database");
        int prepared = header.indexOf("prepared_statements");
        return lines.stream().skip(1)
                .map(line -> line.split("\\|", -1))
                .filter(columns -> DB.equals(columns[database]))
                .map(columns -> Integer.parseInt(columns[prepared]))
                .toList();
    }

    // --- Virtual threads + request ID + JSON logs ----------------------------

    @Test
    void requestRunsOnAVirtualThreadAndIsLoggedAsOneJsonLine(CapturedOutput output) throws Exception {
        HttpResponse<String> response = get(serverPort, "/__it/thread", "it-req-001");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("virtual");
        assertThat(response.headers().firstValue("X-Request-Id")).hasValue("it-req-001");

        JsonNode line = awaitJsonLogLine(output, "http_request_completed", "it-req-001");
        assertThat(line.path("request_id").asString()).isEqualTo("it-req-001");
        assertThat(line.path("http_method").asString()).isEqualTo("GET");
        assertThat(line.path("http_path").asString()).isEqualTo("/__it/thread");
        assertThat(line.path("http_status").asInt()).isEqualTo(200);
        assertThat(line.path("duration_ms").isNumber()).isTrue();
        assertThat(line.path("service").path("name").asString()).isEqualTo("core-platform");
        assertThat(line.path("log").path("level").asString()).isEqualTo("INFO");
        assertThat(line.has("@timestamp")).isTrue();
    }

    @Test
    void unsafeRequestIdIsReplacedNotEchoed() throws Exception {
        HttpResponse<String> response = get(serverPort, "/__it/thread", "has spaces {\"x\":1}");

        String returned = response.headers().firstValue("X-Request-Id").orElseThrow();
        assertThat(UUID.fromString(returned)).isNotNull();
    }

    // --- Health probes ------------------------------------------------------------

    @Test
    void healthIsOnTheManagementPortOnlyAndHidesDetails() throws Exception {
        HttpResponse<String> health = get(managementPort, "/actuator/health", null);
        assertThat(health.statusCode()).isEqualTo(200);
        JsonNode body = json.readTree(health.body());
        assertThat(body.path("status").asString()).isEqualTo("UP");
        assertThat(body.path("components").path("db").path("status").asString()).isEqualTo("UP");
        assertThat(health.body()).as("no database product/version or disk paths")
                .doesNotContain("PostgreSQL", "validationQuery", "path");

        JsonNode readiness = json.readTree(get(managementPort, "/actuator/health/readiness", null).body());
        assertThat(readiness.path("status").asString()).isEqualTo("UP");
        assertThat(readiness.path("components").has("db")).as("readiness checks the DB").isTrue();

        JsonNode liveness = json.readTree(get(managementPort, "/actuator/health/liveness", null).body());
        assertThat(liveness.path("status").asString()).isEqualTo("UP");
        assertThat(liveness.path("components").has("db")).as("liveness must not depend on the DB").isFalse();

        assertThat(get(serverPort, "/actuator/health", null).statusCode())
                .as("public port does not expose actuator").isEqualTo(404);
    }

    // --- Settings Envoy relies on (infra/envoy/envoy.yaml) ----------------------

    /**
     * Spring Boot silently ignores a misspelled property, so this reads the values
     * from the running Tomcat connector and connection pool.
     */
    @Test
    void timeoutsFitEnvoysEdgeTimeouts() {
        var tomcat = ((TomcatWebServer) webServerContext.getWebServer()).getTomcat().getConnector();
        assertThat(((AbstractHttp11Protocol<?>) tomcat.getProtocolHandler()).getKeepAliveTimeout())
                .as("Tomcat keeps idle connections longer than Envoy's 60 s, so Envoy closes them first")
                .isEqualTo(75_000);
        assertThat(((HikariDataSource) dataSource).getConnectionTimeout())
                .as("waiting for a DB connection gives up before Envoy's 2.5 s route timeout")
                .isEqualTo(2_000L);
    }

    // --- helpers -------------------------------------------------------------

    private HttpResponse<String> get(int port, String path, String requestId) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (requestId != null) {
            request.header("X-Request-Id", requestId);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode awaitJsonLogLine(CapturedOutput output, String message, String requestId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            Optional<JsonNode> line = output.getOut().lines()
                    .filter(l -> l.startsWith("{") && l.contains(requestId) && l.contains(message))
                    .map(json::readTree)
                    .findFirst();
            if (line.isPresent()) {
                return line.get();
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no JSON log line with message=" + message + " and request_id=" + requestId);
    }

    /** Test-only endpoint: reports whether the request was served on a virtual thread. */
    @RestController
    static class ThreadProbeController {
        @GetMapping("/__it/thread")
        String thread() {
            return Thread.currentThread().isVirtual() ? "virtual" : "platform";
        }
    }
}
