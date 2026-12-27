package com.uber;

import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import com.uber.common.db.TripPartitionMaintenance;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.testcontainers.containers.GenericContainer;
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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The service as a whole: migrations, partitions, PgBouncer prepared statements,
 * virtual threads, JSON logs and health probes. Containers come from
 * {@link IntegrationTest}.
 */
@ExtendWith(OutputCaptureExtension.class)
class CorePlatformApplicationIT extends IntegrationTest {

    @Autowired
    MeterRegistry meters;

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    @AsAdmin
    JdbcTemplate owner;

    @Autowired
    DataSource dataSource;

    @Autowired
    TripPartitionMaintenance tripPartitions;

    @Autowired
    ScheduledTaskHolder scheduledTasks;

    @Autowired
    KafkaAdmin kafka;

    @Autowired
    WebServerApplicationContext webServerContext;

    @Value("${local.server.port}")
    int serverPort;

    @Value("${local.management.port}")
    int managementPort;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    // --- Flyway ---------------------------------------------------------------

    /** Tracing asks Kafka for its name. Without our settings Spring's client would speak plain text to a TLS port. */
    @Test
    void questionsAboutKafkaAreEncryptedToo() {
        assertThat(kafka.clusterId()).isNotBlank();
    }

    @Test
    void flywayAppliedEveryMigrationOnStartup() throws Exception {
        List<String> files = Stream.of(new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/V*.sql"))
                .map(file -> file.getFilename().substring(1, file.getFilename().indexOf("__")))
                .sorted(Comparator.comparingInt(Integer::parseInt)).toList();
        assertThat(files).hasSizeGreaterThanOrEqualTo(3);
        List<Map<String, Object>> history = jdbc.queryForList(
                "SELECT version, success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank");
        assertThat(history).extracting(row -> row.get("version").toString()).containsExactlyElementsOf(files);
        assertThat(history).allSatisfy(row -> assertThat(row.get("success")).isEqualTo(true));

        Integer tables = jdbc.queryForObject("""
                SELECT count(*) FROM pg_tables
                WHERE schemaname = 'public'
                  AND tablename IN ('users', 'drivers', 'trips', 'ledger_transactions', 'ledger_entries', 'outbox_events',
                                    'admin_audit_log')
                """, Integer.class);
        assertThat(tables).isEqualTo(7);

        assertThat(monthsAhead()).as("current month + 3 ahead").isEqualTo(4);
    }

    /** Partitions from this month on. Tests of the history add months of the past. */
    private int monthsAhead() {
        return jdbc.queryForObject("""
                SELECT count(*) FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
                WHERE i.inhparent = 'trips'::regclass AND c.relname >= to_char(now() AT TIME ZONE 'UTC', '"trips_"YYYY_MM')""", Integer.class);
    }

    /** As the alert on the last partition sees it. */
    private double daysWithPartitions() {
        return meters.get("trips.partitions.left").gauge().value() / 86_400;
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
        double before = daysWithPartitions();
        assertThat(before).as("three whole months after this one").isBetween(88.0, 124.0);
        owner.execute("DROP TABLE " + furthest);
        tripPartitions.measure();
        assertThat(daysWithPartitions()).as("the alert sees a missing month").isBetween(before - 31.5, before - 27.5);

        assertThat(tripPartitions.ensureTripPartitions()).isEqualTo(1);
        assertThat(daysWithPartitions()).isBetween(before - 0.01, before + 0.01);
        assertThat(monthsAhead()).isEqualTo(4);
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
        var result = PGBOUNCER.execInContainer("psql", "-h", "127.0.0.1", "-p", "5432", "-U", "uber_monitor",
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
        assertThat(line.path("trace_id").asString()).as("one search finds it here, in the gateway's log and in Jaeger").matches("[0-9a-f]{32}");
    }

    @Test
    void unsafeRequestIdIsReplacedNotEchoed() throws Exception {
        HttpResponse<String> response = get(serverPort, "/__it/thread", "has spaces {\"x\":1}");

        String returned = response.headers().firstValue("X-Request-Id").orElseThrow();
        assertThat(UUID.fromString(returned)).isNotNull();
    }

    // --- Errors (ApiExceptionHandler) ----------------------------------------------

    @Test
    void aBugIsAPlain500ForTheClientAndAFullStackTraceForEngineers(CapturedOutput output) throws Exception {
        HttpResponse<String> response = get(serverPort, "/__it/fail/bug", "it-bug-001");

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(type ->
                assertThat(type).startsWith("application/problem+json"));
        JsonNode body = json.readTree(response.body());
        assertThat(body.path("code").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(body.path("request_id").asString()).as("to quote to support").isEqualTo("it-bug-001");
        assertThat(response.body()).as("no exception message, SQL, host name or class name")
                .doesNotContain("leaky-detail", "SELECT", "db-primary", "IllegalStateException");

        JsonNode line = awaitJsonLogLine(output, "unhandled_exception", "it-bug-001");
        assertThat(line.path("log").path("level").asString()).isEqualTo("ERROR");
        assertThat(line.path("error").path("message").asString()).contains("leaky-detail");
        assertThat(line.path("error").path("stack_trace").asString())
                .contains("IllegalStateException", "FailureProbeController");
    }

    /** Postgres answers with the whole row when it refuses one, and the error goes to the log with its text. */
    @Test
    void aRefusedRowDoesNotTellWhoItIsAbout() {
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO users (id, role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
                VALUES (gen_random_uuid(), 'RIDER', 'not a hash', decode('00', 'hex'), 'Somebody Private', 'x', 'BLR')"""))
                .rootCause().hasMessageContaining("violates check constraint").message().doesNotContain("Somebody Private", "Failing row");
    }

    @Test
    void aDatabaseOutageIsARetryable503() throws Exception {
        HttpResponse<String> response = get(serverPort, "/__it/fail/database", null);

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.headers().firstValue("Retry-After")).hasValue("5");
        assertThat(json.readTree(response.body()).path("code").asString()).isEqualTo("DEPENDENCY_UNAVAILABLE");
    }

    @Test
    void securityExceptionsKeepTheirStatusInsteadOfBecoming500() throws Exception {
        assertThat(get(serverPort, "/__it/fail/denied", null).statusCode()).isEqualTo(403);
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
                .as("public port does not expose actuator (anonymous calls get 401 before any routing)")
                .isEqualTo(401);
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
}
