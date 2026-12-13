package com.uber.common.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.event.KeyValuePair;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CorrelationIdFilterTest {

    private final CorrelationIdFilter filter = new CorrelationIdFilter();
    private final Logger filterLogger = (Logger) LoggerFactory.getLogger(CorrelationIdFilter.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void captureLogs() {
        MDC.clear();
        logs.start();
        filterLogger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        filterLogger.detachAppender(logs);
        MDC.clear();
    }

    @Test
    void reusesASafeIncomingIdAndEchoesItBack() throws Exception {
        var request = get("/api/v1/trips");
        request.addHeader("X-Request-Id", "req-day4-test-001");
        var response = new MockHttpServletResponse();
        var idSeenByController = new AtomicReference<String>();

        filter.doFilter(request, response, (req, res) -> idSeenByController.set(MDC.get("request_id")));

        assertThat(idSeenByController.get()).isEqualTo("req-day4-test-001");
        assertThat(response.getHeader("X-Request-Id")).isEqualTo("req-day4-test-001");
        assertThat(MDC.get("request_id")).as("MDC must be cleaned after the request").isNull();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "",
            "has space",
            "line\nbreak",                 // would forge a second log line in plain-text logs
            "{\"injected\":true}",
            "a-65-character-request-id-is-too-long-xxxxxxxxxxxxxxxxxxxxxxxxxxx"
    })
    void replacesAMissingOrUnsafeIdWithAFreshUuid(String incoming) throws Exception {
        var request = get("/api/v1/trips");
        if (incoming != null) {
            request.addHeader("X-Request-Id", incoming);
        }
        var response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> { });

        String returned = response.getHeader("X-Request-Id");
        assertThat(returned).isNotEqualTo(incoming);
        assertThat(UUID.fromString(returned)).isNotNull();
    }

    @Test
    void writesOneSummaryLineWithMethodPathStatusAndDuration() throws Exception {
        var request = get("/api/v1/trips");
        request.addHeader("X-Request-Id", "req-summary");

        filter.doFilter(request, new MockHttpServletResponse(),
                (req, res) -> ((HttpServletResponse) res).setStatus(201));

        assertThat(logs.list).hasSize(1);
        ILoggingEvent event = logs.list.getFirst();
        assertThat(event.getMessage()).isEqualTo("http_request_completed");
        assertThat(event.getMDCPropertyMap()).containsEntry("request_id", "req-summary");
        assertThat(keyValues(event))
                .containsEntry("http_method", "GET")
                .containsEntry("http_path", "/api/v1/trips")
                .containsEntry("http_status", 201)
                .containsKey("duration_ms");
        assertThat((Long) keyValues(event).get("duration_ms")).isNotNegative();
    }

    @Test
    void logsStatus500AndCleansUpWhenTheRequestThrows() {
        var request = get("/api/v1/trips");

        assertThatThrownBy(() -> filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(keyValues(logs.list.getFirst())).containsEntry("http_status", 500);
        assertThat(MDC.get("request_id")).isNull();
    }

    @Test
    void leavesOtherMdcEntriesAlone() throws Exception {
        MDC.put("trace_id", "4bf92f3577b34da6a3ce929d0e0e4736");

        filter.doFilter(get("/api/v1/trips"), new MockHttpServletResponse(), (req, res) -> { });

        assertThat(MDC.get("trace_id")).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
    }

    @Test
    void neverLogsTheQueryString() throws Exception {
        var request = get("/api/v1/users/lookup");
        request.setQueryString("phone=%2B919876543210");

        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> { });

        ILoggingEvent event = logs.list.getFirst();
        assertThat(keyValues(event)).containsEntry("http_path", "/api/v1/users/lookup");
        assertThat(event.toString() + keyValues(event)).doesNotContain("9876543210");
    }

    private static MockHttpServletRequest get(String path) {
        return new MockHttpServletRequest("GET", path);
    }

    private static Map<String, Object> keyValues(ILoggingEvent event) {
        return event.getKeyValuePairs().stream()
                .collect(Collectors.toMap(kv -> kv.key, (KeyValuePair kv) -> kv.value));
    }
}
