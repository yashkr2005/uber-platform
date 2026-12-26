package com.uber.admin;

import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Who decided what about whom (table admin_audit_log, append-only). The entry is
 * written in the transaction of the change: MANDATORY makes a call outside of
 * one fail, instead of quietly recording something that may be rolled back.
 */
@Component
public class AuditLog {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public AuditLog(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Entry(UUID auditId, UUID adminId, String action, JsonNode details, Instant createdAt) {
    }

    private record Row(UUID auditId, UUID adminId, String action, String details, Instant createdAt) {
    }

    /** @param adminId null for a command run on the server */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(UUID adminId, String action, String targetType, UUID targetId, Map<String, ?> details) {
        jdbc.sql("""
                        INSERT INTO admin_audit_log (admin_id, action, target_type, target_id, details, request_id)
                        VALUES (:admin, :action, :type, :target, CAST(:details AS jsonb), :request)""")
                .param("admin", adminId).param("action", action).param("type", targetType).param("target", targetId)
                .param("details", json.writeValueAsString(details)).param("request", MDC.get("request_id"))
                .update();
    }

    /** The latest entries about one target, newest first. */
    public List<Entry> about(UUID targetId, int limit) {
        return jdbc.sql("""
                        SELECT audit_id, admin_id, action, details::text AS details, created_at FROM admin_audit_log
                        WHERE target_id = :target ORDER BY audit_id DESC LIMIT :limit""")
                .param("target", targetId).param("limit", limit).query(Row.class)
                .list().stream()   // not .stream() on the query: that one keeps its connection until somebody closes it
                .map(r -> new Entry(r.auditId(), r.adminId(), r.action(), json.readTree(r.details()), r.createdAt()))
                .toList();
    }
}
