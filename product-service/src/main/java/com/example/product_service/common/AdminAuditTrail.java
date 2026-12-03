package com.example.product_service.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

/**
 * Writes {@code AdminAuditLog} rows (G-12, DB §6). It joins the caller's transaction (MANDATORY), so the audit row and
 * the change commit or roll back together. {@code before} and {@code after} must never contain tokens or passwords.
 */
@Component
public class AdminAuditTrail {

    public enum Action { REMOVE, RESTORE, CREATE, UPDATE, DELETE }

    public enum Target { PRODUCT, CATEGORY }

    private final JdbcClient database;
    private final ObjectMapper json;

    AdminAuditTrail(JdbcClient database, ObjectMapper json) {
        this.database = database;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(UUID actorUserId, Action action, Target target, UUID targetId, String reason,
                       Map<String, Object> before, Map<String, Object> after) {
        database.sql("""
                insert into admin_audit_log(actor_user_id, action, target_type, target_id, reason, before_after, request_id)
                values (:actor, :action, :target, :targetId, :reason, cast(:beforeAfter as jsonb), :requestId)
                """)
                .param("actor", actorUserId)
                .param("action", action.name())
                .param("target", target.name())
                .param("targetId", targetId)
                .param("reason", reason)
                .param("beforeAfter", beforeAfter(before, after))
                .param("requestId", MDC.get("requestId"))
                .update();
    }

    private String beforeAfter(Map<String, Object> before, Map<String, Object> after) {
        Map<String, Object> value = new java.util.LinkedHashMap<>();
        value.put("before", before);
        value.put("after", after);
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize audit state", e);
        }
    }
}
