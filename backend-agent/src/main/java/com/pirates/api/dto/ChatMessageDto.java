package com.pirates.api.dto;

/**
 * Serializable representation of a stored conversation message returned to the UI.
 */
public record ChatMessageDto(
        String role,
        String content
) {
}
