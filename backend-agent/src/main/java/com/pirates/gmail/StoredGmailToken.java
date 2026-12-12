package com.pirates.gmail;

import java.time.Instant;

/**
 * Persisted Gmail OAuth tokens for the single connected account.
 *
 * @param accessToken  short-lived (~1h) bearer token sent to the Gmail MCP server
 * @param refreshToken long-lived token used to mint new access tokens; may be {@code null}
 * @param expiresAt    expiry instant of {@code accessToken}; may be {@code null} if unknown
 * @param scope        granted scopes returned by Google's token endpoint; may be {@code null}
 */
public record StoredGmailToken(
        String accessToken,
        String refreshToken,
        Instant expiresAt,
        String scope
) {
}
