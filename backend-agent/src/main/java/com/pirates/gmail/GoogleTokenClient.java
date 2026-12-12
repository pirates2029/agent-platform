package com.pirates.gmail;

/**
 * Blocking client for Google's OAuth 2.0 token endpoint
 * ({@code https://oauth2.googleapis.com/token}).
 *
 * <p>Implementations block the calling thread; callers must invoke from a bounded-elastic
 * thread (this service already dispatches all JDBC/blocking work there).
 */
public interface GoogleTokenClient {

    /**
     * @param accessToken       newly issued access token
     * @param refreshToken      new refresh token, or {@code null} when Google did not return one
     *                          (common for refresh responses — keep the previous refresh token)
     * @param expiresInSeconds  access-token lifetime in seconds
     * @param scope             granted scopes, may be {@code null}
     */
    record TokenResponse(
            String accessToken,
            String refreshToken,
            long expiresInSeconds,
            String scope
    ) {
    }

    TokenResponse exchangeAuthorizationCode(String code, String redirectUri);

    TokenResponse refreshAccessToken(String refreshToken);
}
