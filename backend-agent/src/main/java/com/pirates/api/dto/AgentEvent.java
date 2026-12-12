package com.pirates.api.dto;

import java.time.Instant;
import java.util.Map;

/**
 * Typed SSE event emitted to the UI.
 * Phase 1 uses STEP_STATUS, TOKEN, DONE, and ERROR;
 * Gmail MCP tool execution adds TOOL_CALL and TOOL_RESULT;
 * PLAN_CREATED and APPROVAL_REQUIRED are reserved for Phases 2 and 4.
 */
public record AgentEvent(
        EventType type,
        String conversationId,
        String content,
        Map<String, Object> metadata,
        Instant timestamp
) {

    /** Upper bound for tool argument/result payloads placed on the wire. */
    static final int MAX_TOOL_PAYLOAD_CHARS = 2000;

    public enum EventType {
        PLAN_CREATED,
        STEP_STATUS,
        TOKEN,
        TOOL_CALL,
        TOOL_RESULT,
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

    /**
     * A tool invocation started (e.g. the model asked Gmail MCP to search threads).
     * {@code content} holds the (truncated) JSON arguments; metadata carries
     * {@code toolName} and {@code status=RUNNING}.
     */
    public static AgentEvent toolCall(String conversationId, String toolName, String arguments) {
        return new AgentEvent(
                EventType.TOOL_CALL,
                conversationId,
                truncate(arguments),
                Map.of("toolName", toolName != null ? toolName : "", "status", "RUNNING"),
                Instant.now()
        );
    }

    /**
     * A tool invocation finished. {@code content} holds the (truncated) tool result
     * (or error message when {@code success} is {@code false}); metadata carries
     * {@code toolName} and {@code status=SUCCESS|FAILED}.
     */
    public static AgentEvent toolResult(String conversationId, String toolName, String result, boolean success) {
        return new AgentEvent(
                EventType.TOOL_RESULT,
                conversationId,
                truncate(result),
                Map.of("toolName", toolName != null ? toolName : "",
                        "status", success ? "SUCCESS" : "FAILED"),
                Instant.now()
        );
    }

    /**
     * {@link #stepStatus} variant that also carries structured metadata (e.g. the list of
     * available Gmail tool names under the {@code tools} key).
     */
    public static AgentEvent stepStatus(String conversationId, String label, String status,
                                        Map<String, Object> extraMetadata) {
        java.util.Map<String, Object> metadata = new java.util.HashMap<>();
        metadata.put("status", status);
        if (extraMetadata != null) {
            metadata.putAll(extraMetadata);
        }
        return new AgentEvent(
                EventType.STEP_STATUS,
                conversationId,
                label,
                metadata,
                Instant.now()
        );
    }

    static String truncate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= MAX_TOOL_PAYLOAD_CHARS
                ? value
                : value.substring(0, MAX_TOOL_PAYLOAD_CHARS) + "…[truncated]";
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
