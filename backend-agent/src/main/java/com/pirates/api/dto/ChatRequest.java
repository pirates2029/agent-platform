package com.pirates.api.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * Incoming chat request payload. If {@code conversationId} is omitted or blank,
 * the backend generates a new UUID so the client can start a conversation seamlessly.
 */
public record ChatRequest(
        String conversationId,
        @NotBlank(message = "Message must not be blank")
        String message
) {
}
