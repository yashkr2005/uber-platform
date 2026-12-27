package com.uber;

import com.uber.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** What Prometheus sees: the metrics the dashboards and alert rules (infra/prometheus) read. */
class MetricsIT extends IntegrationTest {

    @Value("${local.server.port}")
    int serverPort;

    @Value("${local.management.port}")
    int managementPort;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void exposesWhatDashboardsAndAlertsNeed() throws Exception {
        assertThat(get(serverPort, "/__it/thread").statusCode()).isEqualTo(200);

        String metrics = scrape();
        assertThat(metrics).contains(
                "log_lines_lost_total", "requests_refused_total{kind=\"rides\"}", "requests_refused_total{kind=\"new_rides\"}", "requests_limit{kind=\"logins\"}", "requests_taken{kind=\"rides\"}",
                "hikaricp_connections_pending{", "hikaricp_connections_active{", "hikaricp_connections_max{",
                "jvm_memory_used_bytes{", "jvm_gc_pause_seconds", "process_cpu_usage", "redis_circuit_state",
                "auth_password_busy_total", "jvm_threads_virtual_pinned_seconds",
                "osrm_circuit_state", "route_lookups_seconds_count{result=\"timeout\"}", "route_lookups_seconds_bucket{result=\"road\",le=\"0.25\"}",
                "driver_presence_renewed_seconds",
                "route_cache_total{result=\"memory\"}", "route_cache_total{result=\"miss\"}",
                "pricing_quotes_total{surge=\"yes\"}", "pricing_quotes_checked_total{result=\"invalid\"}",
                "surge_active{city=\"BLR\"}", "surge_hexagons{city=\"BLR\"}", "surge_max{city=\"BLR\"}",
                "surge_positions_total{result=\"stored\"}",
                "trips_bookings_total{result=\"repeated\"}", "trips_changes_total{reason=\"no_driver_found\",status=\"cancelled\"}",
                "trips_pin_entries_total{result=\"locked\"}", "trips_time_to_driver_seconds_bucket{le=\"60.0\"}",
                "trips_searching", "trips_riding", "trips_old", "dispatch_overdue_seconds", "dispatch_offers_total{result=\"expired\"}",
                "dispatch_steps_seconds_count{result=\"nobody\"}", "outbox_oldest_waiting_seconds", "outbox_events_total{result=\"failed\"}",
                "dispatch_delay_seconds_bucket{le=\"1.0\"}", "payments_decision_seconds_bucket{le=\"60.0\"}", "trips_partitions_left_seconds", "backup_age_seconds{what=\"taken\"}",
                "safety_rides_going", "safety_rides_watched", "safety_cases_oldest_urgent_seconds", "safety_cases_waiting{urgent=\"yes\"}",
                "safety_cases_opened_total{", "safety_cases_closed_total{", "safety_positions_total{result=\"used\"}", "calls_lines_total{",
                "trip_pushes_total{result=\"delivered\"}", "driver_silent_offline_total",
                "gateway_calls_seconds_count{method=\"offer\",result=\"failed\"}", "kafka_consumer_fetch_manager_records_lag_max");
        assertThat(requestLines(metrics)).as("time buckets for p95/p99, up to the 3 s limit")
                .anyMatch(line -> line.startsWith("http_server_requests_seconds_bucket{")
                        && line.contains("uri=\"/__it/thread\"") && line.contains("le=\"3.0\""))
                .as("the goal for a booking").anyMatch(line -> line.contains("uri=\"/__it/thread\"") && line.contains("le=\"1.0\""));
    }

    /** One time series per user ID would fill Prometheus' memory, and is personal data. */
    @Test
    void idsAndUnknownPathsNeverBecomeLabels() throws Exception {
        String id = UUID.randomUUID().toString();
        get(serverPort, "/api/v1/users/" + id);
        get(serverPort, "/scanner-" + id + "/wp-admin.php");
        get(serverPort, "/__it/" + id);   // passes security, reaches no controller: a real 404

        assertThat(scrape()).doesNotContain(id);
    }

    @Test
    void isServedOnTheManagementPortOnly() throws Exception {
        assertThat(get(serverPort, "/actuator/prometheus").statusCode()).isEqualTo(401);
    }

    private String scrape() throws Exception {
        HttpResponse<String> response = get(managementPort, "/actuator/prometheus");
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private static List<String> requestLines(String metrics) {
        return metrics.lines().filter(line -> line.startsWith("http_server_requests_seconds")).toList();
    }

    private HttpResponse<String> get(int port, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
