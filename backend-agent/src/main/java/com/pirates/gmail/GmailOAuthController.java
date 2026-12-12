package com.pirates.gmail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Duration;
import java.util.UUID;

/**
 * Interactive OAuth 2.0 (authorization-code) flow for connecting a Gmail account.
 *
 * <pre>
 * GET    /api/oauth/gmail/authorize   → 302 to Google's consent screen (offline access)
 * GET    /api/oauth/gmail/callback    → exchanges the code, stores tokens, redirects to the UI
 * GET    /api/oauth/gmail/status      → {connected, hasRefreshToken, expiresAt, source}
 * DELETE /api/oauth/gmail/disconnect  → deletes the stored tokens
 * </pre>
 *
 * <p>Register the exact redirect URI sent by this controller as an authorized redirect
 * URI on the OAuth client (with “Use this client for an AI-powered agent” enabled);
 * Google rejects anything else with {@code redirect_uri_mismatch}. The URI is the
 * configured {@code app.gmail.oauth.redirect-uri} when set, otherwise it is derived
 * from the incoming request: {@code <scheme>://<host>:<port>/api/oauth/gmail/callback}
 * (for local dev: {@code http://localhost:8080/api/oauth/gmail/callback}).
 * The {@code state} value is carried in an HttpOnly cookie and verified on callback.
 * The effective URI is logged at INFO on every authorize/callback and exposed
 * read-only via the status endpoint.
 */
@RestController
@RequestMapping("/api/oauth/gmail")
public class GmailOAuthController {

    private static final Logger log = LoggerFactory.getLogger(GmailOAuthController.class);
    private static final String AUTHORIZATION_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth";
    static final String STATE_COOKIE = "gmail_oauth_state";
    private static final String STATE_COOKIE_PATH = "/api/oauth/gmail";

    private final GmailProperties properties;
    private final GmailTokenService tokenService;

    public GmailOAuthController(GmailProperties properties, GmailTokenService tokenService) {
        this.properties = properties;
        this.tokenService = tokenService;
    }

    @GetMapping("/authorize")
    public ResponseEntity<String> authorize(ServerHttpRequest request) {
        if (!properties.isOAuthConfigured()) {
            log.warn("Gmail OAuth authorize requested but OAuth client is not configured "
                    + "(GMAIL_OAUTH_CLIENT_ID/GMAIL_OAUTH_CLIENT_SECRET)");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body("Gmail OAuth is not configured. Set GMAIL_OAUTH_CLIENT_ID and "
                            + "GMAIL_OAUTH_CLIENT_SECRET (see documentation/gmail-mcp.md).");
        }
        String redirectUri = resolveRedirectUri(request);
        log.info("Starting Gmail OAuth flow with redirect_uri={} — this exact URI must be "
                + "registered as an authorized redirect URI on the OAuth client", redirectUri);
        String state = UUID.randomUUID().toString();
        String authorizationUrl = UriComponentsBuilder.fromUriString(AUTHORIZATION_ENDPOINT)
                .queryParam("client_id", properties.getOauth().getClientId())
                .queryParam("redirect_uri", redirectUri)
                .queryParam("response_type", "code")
                .queryParam("scope", String.join(" ", properties.getOauth().getScopes()))
                .queryParam("access_type", "offline")
                .queryParam("prompt", "consent")
                .queryParam("state", state)
                .build()
                .encode()
                .toUriString();

        ResponseCookie stateCookie = ResponseCookie.from(STATE_COOKIE, state)
                .httpOnly(true)
                .path(STATE_COOKIE_PATH)
                .maxAge(Duration.ofMinutes(10))
                .sameSite("Lax")
                .build();
        log.debug("Issued Gmail OAuth state cookie (10m expiry; value not logged)");

        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .header(HttpHeaders.LOCATION, authorizationUrl)
                .header(HttpHeaders.SET_COOKIE, stateCookie.toString())
                .build();
    }

    @GetMapping("/callback")
    public Mono<ResponseEntity<String>> callback(
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String error,
            @CookieValue(value = STATE_COOKIE, required = false) String stateCookie,
            ServerHttpRequest request) {

        if (StringUtils.hasText(error)) {
            log.warn("Google OAuth callback returned error: {}", error);
            return Mono.just(ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body("Google authorization failed: " + error));
        }
        if (!StringUtils.hasText(state) || !state.equals(stateCookie)) {
            log.warn("Gmail OAuth callback rejected: state mismatch (statePresent={}, cookiePresent={})",
                    StringUtils.hasText(state), StringUtils.hasText(stateCookie));
            return Mono.just(ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body("Invalid OAuth state. Start the flow again at GET /api/oauth/gmail/authorize."));
        }
        if (!StringUtils.hasText(code)) {
            log.warn("Gmail OAuth callback rejected: missing authorization code");
            return Mono.just(ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body("Missing authorization code in OAuth callback."));
        }
        if (!properties.isOAuthConfigured()) {
            log.warn("Gmail OAuth callback received but OAuth client is not configured "
                    + "(GMAIL_OAUTH_CLIENT_ID/GMAIL_OAUTH_CLIENT_SECRET)");
            return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body("Gmail OAuth is not configured. Set GMAIL_OAUTH_CLIENT_ID and "
                            + "GMAIL_OAUTH_CLIENT_SECRET (see documentation/gmail-mcp.md)."));
        }

        ResponseCookie clearedCookie = ResponseCookie.from(STATE_COOKIE, "")
                .httpOnly(true)
                .path(STATE_COOKIE_PATH)
                .maxAge(Duration.ZERO)
                .sameSite("Lax")
                .build();

        ResponseEntity<String> successResponse = ResponseEntity.status(HttpStatus.SEE_OTHER)
                .header(HttpHeaders.LOCATION, properties.getOauth().getSuccessRedirectUri())
                .header(HttpHeaders.SET_COOKIE, clearedCookie.toString())
                .build();
        String redirectUri = resolveRedirectUri(request);
        log.info("Gmail OAuth callback received; exchanging code with redirect_uri={}", redirectUri);
        return tokenService.storeAuthorizationCodeReactive(code, redirectUri)
                .doOnSuccess(unused -> log.debug(
                        "Gmail OAuth authorization code exchanged and tokens stored; redirecting to UI"))
                .thenReturn(successResponse)
                .onErrorResume(ex -> {
                    log.error("Failed to exchange Gmail authorization code", ex);
                    String message = ex.getMessage() != null ? ex.getMessage() : "Unknown error";
                    Mono<ResponseEntity<String>> errorResponse = Mono.just(
                            ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                                    .body("Failed to connect Gmail: " + message));
                    return errorResponse;
                });
    }

    @GetMapping("/status")
    public Mono<GmailTokenService.TokenStatus> status() {
        log.debug("Received Gmail status request");
        return tokenService.statusReactive();
    }

    @DeleteMapping("/disconnect")
    public Mono<ResponseEntity<Void>> disconnect() {
        log.debug("Received Gmail disconnect request");
        return tokenService.disconnect()
                .thenReturn(ResponseEntity.noContent().build());
    }

    /**
     * Resolves the redirect URI for this request: the explicitly configured
     * {@code app.gmail.oauth.redirect-uri} when set, otherwise derived from the
     * request's scheme + authority (so the authorize and callback requests — which
     * arrive on the same host:port by construction — always agree), falling back
     * to the local-dev default when no request context is available.
     */
    static String resolveRedirectUri(String configuredRedirectUri, ServerHttpRequest request) {
        if (StringUtils.hasText(configuredRedirectUri)) {
            return configuredRedirectUri.strip();
        }
        if (request != null) {
            URI uri = request.getURI();
            if (uri != null && StringUtils.hasText(uri.getScheme()) && StringUtils.hasText(uri.getAuthority())) {
                return uri.getScheme() + "://" + uri.getAuthority() + "/api/oauth/gmail/callback";
            }
        }
        return GmailProperties.DEFAULT_REDIRECT_URI;
    }

    private String resolveRedirectUri(ServerHttpRequest request) {
        return resolveRedirectUri(properties.getOauth().getRedirectUri(), request);
    }
}
