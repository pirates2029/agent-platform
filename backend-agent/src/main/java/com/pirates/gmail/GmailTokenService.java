package com.pirates.gmail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Supplies valid Gmail access tokens to the MCP transport and owns the OAuth lifecycle.
 *
 * <p>Token sources, in order:
 * <ol>
 *   <li>Stored tokens (interactive OAuth flow) — refreshed proactively when close to expiry.</li>
 *   <li>{@code GMAIL_REFRESH_TOKEN} env var — refreshed and then persisted like stored tokens.</li>
 *   <li>{@code GMAIL_ACCESS_TOKEN} env var — static developer shortcut (≈1h lifetime).</li>
 * </ol>
 *
 * <p>All blocking methods (JDBC + token-endpoint HTTP) must be called from a non-event-loop
 * thread; the reactive wrappers dispatch to {@code boundedElastic}, mirroring {@code ChatService}.
 */
@Service
public class GmailTokenService {

    private static final Logger log = LoggerFactory.getLogger(GmailTokenService.class);
    /** Refresh this much before the stated expiry so in-flight MCP calls never race it. */
    private static final Duration EXPIRY_SKEW = Duration.ofSeconds(60);

    private final GmailProperties properties;
    private final GmailTokenRepository repository;
    private final GoogleTokenClient tokenClient;
    private final Object refreshLock = new Object();

    public GmailTokenService(GmailProperties properties,
                             GmailTokenRepository repository,
                             GoogleTokenClient tokenClient) {
        this.properties = properties;
        this.repository = repository;
        this.tokenClient = tokenClient;
    }

    /**
     * Public, token-free view of the connection state (safe to expose to the frontend).
     * {@code redirectUri} is the effective OAuth redirect URI (configured value, or the
     * local-dev default shown when derivation from a request is not applicable) so a
     * {@code redirect_uri_mismatch} can be diagnosed by comparing it character-for-character
     * with the Authorized redirect URIs registered on the OAuth client.
     */
    public record TokenStatus(boolean connected, boolean hasRefreshToken, Instant expiresAt, String source,
                              String redirectUri, boolean oauthConfigured, String scope) {
    }

    // ------------------------------------------------------------------ queries

    public boolean isConnected() {
        return status().connected();
    }

    public TokenStatus status() {
        String redirectUri = StringUtils.hasText(properties.getOauth().getRedirectUri())
                ? properties.getOauth().getRedirectUri().strip()
                : GmailProperties.DEFAULT_REDIRECT_URI;
        boolean oauthConfigured = properties.isOAuthConfigured();
        Optional<StoredGmailToken> stored = repository.find()
                .filter(token -> StringUtils.hasText(token.accessToken())
                        || StringUtils.hasText(token.refreshToken()));
        if (stored.isPresent()) {
            StoredGmailToken token = stored.get();
            return new TokenStatus(true, StringUtils.hasText(token.refreshToken()),
                    token.expiresAt(), "DATABASE", redirectUri, oauthConfigured, token.scope());
        }
        if (StringUtils.hasText(properties.getRefreshToken())) {
            return new TokenStatus(true, true, null, "ENV_REFRESH_TOKEN", redirectUri, oauthConfigured, null);
        }
        if (StringUtils.hasText(properties.getAccessToken())) {
            return new TokenStatus(true, false, null, "ENV_ACCESS_TOKEN", redirectUri, oauthConfigured, null);
        }
        return new TokenStatus(false, false, null, "NONE", redirectUri, oauthConfigured, null);
    }

    public boolean hasRefreshToken() {
        return repository.find()
                .map(StoredGmailToken::refreshToken)
                .filter(StringUtils::hasText)
                .isPresent()
                || StringUtils.hasText(properties.getRefreshToken());
    }

    // ------------------------------------------------------------------ access tokens (blocking)

    /**
     * Returns a currently valid access token, refreshing it first when necessary,
     * or {@code null} when Gmail is not connected. Never returns an expired stored token.
     */
    public String getValidAccessTokenBlocking() {
        Optional<StoredGmailToken> stored = repository.find();
        if (stored.isPresent() && isUsable(stored.get())) {
            log.debug("Using stored Gmail access token (expiresAt={})", stored.get().expiresAt());
            return stored.get().accessToken();
        }
        if (hasRefreshToken()) {
            log.debug("Stored Gmail access token missing/expired; refreshing via refresh token");
            return refreshAccessTokenBlocking();
        }
        if (stored.isPresent() && StringUtils.hasText(stored.get().accessToken())) {
            // Expired and no way to refresh: surface nothing rather than a dead token.
            log.warn("Stored Gmail access token expired at {} and no refresh token is available; "
                    + "returning no token (reconnect Gmail)", stored.get().expiresAt());
            return null;
        }
        if (StringUtils.hasText(properties.getAccessToken())) {
            log.debug("Using GMAIL_ACCESS_TOKEN env shortcut token (expires after ~1h; prefer OAuth flow)");
            return properties.getAccessToken();
        }
        log.debug("No Gmail token source available (no stored token, refresh token, or env access token)");
        return null;
    }

    /**
     * Refreshes using the stored (or env) refresh token, persists the result, and
     * returns the new access token — unless a usable stored token already exists, in
     * which case it is returned unchanged. Returns the static env access token, or
     * {@code null}, when no refresh token is available. Concurrent callers are de-duplicated.
     */
    public String refreshAccessTokenBlocking() {
        return refreshAccessTokenInternal(false);
    }

    /**
     * Like {@link #refreshAccessTokenBlocking()} but always mints a new access token,
     * even if the stored one has not expired yet. Used after an HTTP 401 from the Gmail
     * MCP server, where a not-yet-expired token was nevertheless rejected (revoked,
     * secret rotation, clock skew): returning the cached token would just retry the
     * same rejected credential.
     */
    public String forceRefreshAccessTokenBlocking() {
        return refreshAccessTokenInternal(true);
    }

    private String refreshAccessTokenInternal(boolean forceRefresh) {
        synchronized (refreshLock) {
            Optional<StoredGmailToken> stored = repository.find();
            if (!forceRefresh && stored.isPresent() && isUsable(stored.get())) {
                log.debug("Stored Gmail access token still usable (expiresAt={}); skipping refresh",
                        stored.get().expiresAt());
                return stored.get().accessToken();
            }
            String refreshToken = stored.map(StoredGmailToken::refreshToken)
                    .filter(StringUtils::hasText)
                    .orElseGet(properties::getRefreshToken);
            if (!StringUtils.hasText(refreshToken)) {
                if (StringUtils.hasText(properties.getAccessToken())) {
                    log.debug("No refresh token available; falling back to GMAIL_ACCESS_TOKEN env token");
                    return properties.getAccessToken();
                }
                log.debug("No refresh token and no env access token available; cannot refresh Gmail token");
                return null;
            }
            GoogleTokenClient.TokenResponse response;
            try {
                log.debug("Refreshing Gmail access token via Google token endpoint (forceRefresh={})", forceRefresh);
                response = tokenClient.refreshAccessToken(refreshToken);
            } catch (RuntimeException ex) {
                log.warn("Gmail access token refresh failed (forceRefresh={}): {}", forceRefresh, ex.getMessage());
                throw ex;
            }
            Instant expiresAt = Instant.now().plusSeconds(Math.max(response.expiresInSeconds(), 0));
            String effectiveRefreshToken = StringUtils.hasText(response.refreshToken())
                    ? response.refreshToken() : refreshToken;
            repository.save(new StoredGmailToken(
                    response.accessToken(), effectiveRefreshToken, expiresAt, response.scope()));
            log.info("Refreshed Gmail access token (forceRefresh={}, expiresAt={}, refreshTokenRotated={})",
                    forceRefresh, expiresAt, StringUtils.hasText(response.refreshToken()));
            return response.accessToken();
        }
    }

    // ------------------------------------------------------------------ lifecycle (blocking)

    /** Exchanges an authorization code from the OAuth callback and persists the tokens. */
    public void storeAuthorizationCode(String code, String redirectUri) {
        log.debug("Exchanging Gmail authorization code with Google token endpoint (redirectUri={})", redirectUri);
        GoogleTokenClient.TokenResponse response = tokenClient.exchangeAuthorizationCode(code, redirectUri);
        String previousRefreshToken = repository.find()
                .map(StoredGmailToken::refreshToken)
                .filter(StringUtils::hasText)
                .orElse(null);
        String effectiveRefreshToken = StringUtils.hasText(response.refreshToken())
                ? response.refreshToken() : previousRefreshToken;
        Instant expiresAt = Instant.now().plusSeconds(Math.max(response.expiresInSeconds(), 0));
        repository.save(new StoredGmailToken(
                response.accessToken(), effectiveRefreshToken, expiresAt, response.scope()));
        log.info("Gmail account connected (scopes={}, refreshTokenIssued={})",
                response.scope(), StringUtils.hasText(effectiveRefreshToken));
    }

    public void disconnectBlocking() {
        repository.delete();
        log.info("Gmail account disconnected (stored tokens deleted)");
    }

    // ------------------------------------------------------------------ reactive wrappers

    public Mono<String> getValidAccessToken() {
        return Mono.fromCallable(this::getValidAccessTokenBlocking)
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Force-refresh variant used by {@code GmailAuthFilter} after an HTTP 401:
     * mints a new access token even if the stored one looks unexpired.
     */
    public Mono<String> refreshAccessToken() {
        return Mono.fromCallable(this::forceRefreshAccessTokenBlocking)
                .subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<Void> storeAuthorizationCodeReactive(String code, String redirectUri) {
        return Mono.fromRunnable(() -> storeAuthorizationCode(code, redirectUri))
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    public Mono<TokenStatus> statusReactive() {
        return Mono.fromCallable(this::status).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<Void> disconnect() {
        return Mono.fromRunnable(this::disconnectBlocking).subscribeOn(Schedulers.boundedElastic()).then();
    }

    private boolean isUsable(StoredGmailToken token) {
        return StringUtils.hasText(token.accessToken())
                && token.expiresAt() != null
                && token.expiresAt().isAfter(Instant.now().plus(EXPIRY_SKEW));
    }
}
