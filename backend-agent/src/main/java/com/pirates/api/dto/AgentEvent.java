package com.pirates.api.dto;

import java.time.Instant;
import java.util.Map;

/**
 * Typed SSE event emitted to the UI.
 * Phase 1 uses STEP_STATUS, TOKEN, DONE, and ERROR;
 * PLAN_CREATED and APPROVAL_REQUIRED are reserved for Phases 2 and 4.
 */
public record AgentEvent(
        EventType type,
        String conversationId,
        String content,
        Map<String, Object> metadata,
        Instant timestamp
) {

    public enum EventType {
        PLAN_CREATED,
        STEP_STATUS,
        TOKEN,
        APPROVAL_REQUIRED,
        DONE,
        ERROR
    }

    public static AgentEvent stepStatus(String conversationId, String label, String status) {
        return new AgentEvent(
                EventType.STEP_STATUS,
                conversationId,
                label,
                Map.of("status", status),
                Instant.now()
        );
    }

    public static AgentEvent token(String conversationId, String token) {
        return new AgentEvent(
                EventType.TOKEN,
                conversationId,
                token,
                Map.of(),
                Instant.now()
        );
    }

    public static AgentEvent done(String conversationId) {
        return new AgentEvent(
                EventType.DONE,
                conversationId,
                "",
                Map.of(),
                Instant.now()
        );
    }

    public static AgentEvent error(String conversationId, String errorMessage) {
        return new AgentEvent(
                EventType.ERROR,
                conversationId,
                errorMessage,
                Map.of(),
                Instant.now()
        );
    }
}
