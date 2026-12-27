package com.uber.common.outbox;

import com.uber.common.id.UuidV7;
import com.uber.common.tracing.Tracing;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Events for Kafka, written in the transaction of the change they report.
 *
 * <p>"Save the trip, then send to Kafka" loses the event when the pod dies in
 * between, and "send, then save" reports things that never happened. Here both are
 * saved together or not at all; {@link OutboxRelay} sends them afterwards.
 *
 * <p>MANDATORY makes a call outside of a transaction fail, instead of quietly
 * giving up exactly this guarantee.
 */
@Component
public class Outbox {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public Outbox(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * @param aggregateId what the event is about, and its key in Kafka: events of one trip stay in order
     * @param payload     IDs, states and amounts. No names, numbers or positions: Kafka keeps it for days
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void add(String topic, String aggregateType, UUID aggregateId, String eventType, Map<String, ?> payload) {
        UUID eventId = UuidV7.next();
        String here = Tracing.here();   // whoever reads the event goes on in the same trace
        Map<String, Object> full = new LinkedHashMap<>();
        full.put("event_id", eventId);
        full.put("type", eventType);
        full.putAll(payload);
        jdbc.sql("""
                        INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, event_type, topic, payload, headers)
                        VALUES (:id, :aggregateType, :aggregate, :type, :topic, CAST(:payload AS jsonb), CAST(:headers AS jsonb))""")
                .param("id", eventId).param("aggregateType", aggregateType).param("aggregate", aggregateId)
                .param("type", eventType).param("topic", topic).param("payload", json.writeValueAsString(full))
                .param("headers", here == null ? "{}" : json.writeValueAsString(Map.of("traceparent", here)))
                .update();
    }
}
