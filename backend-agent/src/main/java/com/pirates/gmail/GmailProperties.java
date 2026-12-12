package com.pirates.gmail;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.util.List;

/**
 * Configuration for the remote Gmail MCP server ({@code https://gmailmcp.googleapis.com/mcp/v1})
 * and its user-delegated OAuth 2.0 client.
 *
 * <p>This phase-1 backend has no application user accounts, so Gmail is connected as a
 * single account per server deployment: either interactively through
 * {@code GET /api/oauth/gmail/authorize} (refresh token persisted by
 * {@link GmailTokenRepository}) or, for local development, through the
 * {@code GMAIL_ACCESS_TOKEN} / {@code GMAIL_REFRESH_TOKEN} environment variables.
 */
@ConfigurationProperties(prefix = "app.gmail")
public class GmailProperties {

    public static final String DEFAULT_SERVER_URL = "https://gmailmcp.googleapis.com/mcp/v1";
    public static final String DEFAULT_REDIRECT_URI = "http://localhost:8080/api/oauth/gmail/callback";
    public static final List<String> DEFAULT_SCOPES = List.of(
            "https://www.googleapis.com/auth/gmail.readonly",
            "https://www.googleapis.com/auth/gmail.compose",
            "https://www.googleapis.com/auth/gmail.modify");

    private boolean enabled = true;
    private String serverUrl = DEFAULT_SERVER_URL;
    private final OAuth oauth = new OAuth();
    /** Static developer shortcut; expires after ~1h. Prefer the OAuth refresh-token flow. */
    private String accessToken;
    /** Static developer shortcut used to mint access tokens without the browser flow. */
    private String refreshToken;
    /** Optional Base64-encoded 32-byte AES key used to encrypt tokens at rest. */
    private String tokenEncryptionKey;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getServerUrl() {
        return serverUrl;
    }

    public void setServerUrl(String serverUrl) {
        this.serverUrl = serverUrl;
    }

    public OAuth getOauth() {
        return oauth;
    }

    public String getAccessToken() {
        return accessToken;
    }

    public void setAccessToken(String accessToken) {
        this.accessToken = accessToken;
    }

    public String getRefreshToken() {
        return refreshToken;
    }

    public void setRefreshToken(String refreshToken) {
        this.refreshToken = refreshToken;
    }

    public String getTokenEncryptionKey() {
        return tokenEncryptionKey;
    }

    public void setTokenEncryptionKey(String tokenEncryptionKey) {
        this.tokenEncryptionKey = tokenEncryptionKey;
    }

    /** Scheme + authority of {@link #serverUrl}, e.g. {@code https://gmailmcp.googleapis.com}. */
    public String mcpBaseUrl() {
        URI uri = URI.create(StringUtils.hasText(serverUrl) ? serverUrl : DEFAULT_SERVER_URL);
        return uri.getScheme() + "://" + uri.getAuthority();
    }

    /** Path of {@link #serverUrl}, e.g. {@code /mcp/v1}. */
    public String mcpEndpoint() {
        URI uri = URI.create(StringUtils.hasText(serverUrl) ? serverUrl : DEFAULT_SERVER_URL);
        String path = uri.getPath();
        return StringUtils.hasText(path) ? path : "/mcp/v1";
    }

    public boolean isOAuthConfigured() {
        // NOTE: redirectUri is intentionally not required here — when unset it is
        // derived from the incoming request (see GmailOAuthController).
        return StringUtils.hasText(oauth.getClientId())
                && StringUtils.hasText(oauth.getClientSecret());
    }

    public static class OAuth {
        private String clientId;
        private String clientSecret;
        /** Null/blank = derive from the incoming request: {@code <scheme>://<host>:<port>/api/oauth/gmail/callback}. */
        private String redirectUri;
        private List<String> scopes = new java.util.ArrayList<>(DEFAULT_SCOPES);
        private String successRedirectUri = "http://localhost:5173/?gmail=connected";

        public String getClientId() {
            return clientId;
        }

        public void setClientId(String clientId) {
            this.clientId = clientId;
        }

        public String getClientSecret() {
            return clientSecret;
        }

        public void setClientSecret(String clientSecret) {
            this.clientSecret = clientSecret;
        }

        public String getRedirectUri() {
            return redirectUri;
        }

        public void setRedirectUri(String redirectUri) {
            this.redirectUri = redirectUri;
        }

        public List<String> getScopes() {
            return scopes;
        }

        public void setScopes(List<String> scopes) {
            this.scopes = scopes;
        }

        public String getSuccessRedirectUri() {
            return successRedirectUri;
        }

        public void setSuccessRedirectUri(String successRedirectUri) {
            this.successRedirectUri = successRedirectUri;
        }
    }
}
