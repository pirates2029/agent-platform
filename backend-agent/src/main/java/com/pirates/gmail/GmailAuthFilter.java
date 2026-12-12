package com.pirates.gmail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * Injects {@code Authorization: Bearer …} into every Gmail MCP request.
 *
 * <p>The access token is resolved (and proactively refreshed) per request via
 * {@link GmailTokenService#getValidAccessToken()}, so tokens minted by the OAuth flow or
 * refreshed after expiry are picked up without restarting or reconnecting the MCP client.
 * On a {@code 401} the token is force-refreshed once and the request retried once
 * (guarded by a request attribute to prevent loops).
 *
 * <p>Other HTTP error statuses (403 from a disabled API/insufficient scopes, 429, 5xx)
 * on POST requests are converted into a clear {@link IllegalStateException} carrying the
 * real status and a truncated Google error body. Without this, the MCP transport wraps
 * such responses in a misleading "Can't parse the jsonResponse …" dump of the entire
 * payload. Non-POST requests (e.g. the GET SSE stream, which stateless servers may
 * legitimately answer with 405) and 404s are passed through untouched so the transport
 * can handle stream/session semantics itself.
 */
@Component
public class GmailAuthFilter implements ExchangeFilterFunction {

    private static final Logger log = LoggerFactory.getLogger(GmailAuthFilter.class);
    private static final String RETRIED_ATTRIBUTE = "gmail.auth.retried";

    private final GmailTokenService tokenService;

    public GmailAuthFilter(GmailTokenService tokenService) {
        this.tokenService = tokenService;
    }

    @Override
    public Mono<ClientResponse> filter(ClientRequest request, ExchangeFunction next) {
        boolean alreadyRetried = Boolean.TRUE.equals(request.attribute(RETRIED_ATTRIBUTE).orElse(false));
        return tokenService.getValidAccessToken()
                .defaultIfEmpty("")
                .flatMap(token -> {
                    log.debug("Gmail MCP request {} tokenPresent={}", request.url().getPath(), !token.isBlank());
                    return next.exchange(withBearer(request, token, alreadyRetried));
                })
                .flatMap(response -> {
                    if (response.statusCode() != HttpStatus.UNAUTHORIZED || alreadyRetried) {
                        return errorOrResponse(request, response);
                    }
                    log.warn("Gmail MCP returned HTTP 401 for {}; force-refreshing token and retrying once",
                            request.url().getPath());
                    return tokenService.refreshAccessToken()
                            .defaultIfEmpty("")
                            .flatMap(newToken -> {
                                if (newToken.isBlank()) {
                                    log.warn("Gmail MCP HTTP 401 for {} and no refresh token available to retry",
                                            request.url().getPath());
                                    return response.releaseBody()
                                            .then(Mono.error(new IllegalStateException(
                                                    "Gmail MCP returned HTTP 401 and no refresh token is "
                                                            + "available to retry — disconnect and reconnect Gmail")));
                                }
                                return response.releaseBody()
                                        .then(next.exchange(withBearer(request, newToken, true)))
                                        .flatMap(retryResponse -> {
                                            if (retryResponse.statusCode() == HttpStatus.UNAUTHORIZED) {
                                                log.warn("Gmail MCP retry after token refresh still returned HTTP 401 for {}",
                                                        request.url().getPath());
                                                return retryResponse.releaseBody()
                                                        .then(Mono.error(new IllegalStateException(
                                                                "Gmail MCP returned HTTP 401 after token refresh — "
                                                                        + "the stored Gmail token appears revoked or expired; "
                                                                        + "disconnect and reconnect Gmail")));
                                            }
                                            if (retryResponse.statusCode().is2xxSuccessful()) {
                                                log.debug("Gmail MCP retry succeeded after token refresh (status={})",
                                                        retryResponse.statusCode().value());
                                            }
                                            return errorOrResponse(request, retryResponse);
                                        });
                            });
                });
    }

    /**
     * Passes successful, 404, and non-POST responses through untouched; converts other
     * HTTP error responses to POST (JSON-RPC) requests into a clear
     * {@link IllegalStateException} with the real status, an actionable hint, and a
     * truncated Google error body.
     */
    private static Mono<ClientResponse> errorOrResponse(ClientRequest request, ClientResponse response) {
        HttpStatusCode status = response.statusCode();
        boolean isError = status.is4xxClientError() || status.is5xxServerError();
        if (!isError || status.value() == 404 || request.method() != HttpMethod.POST) {
            return Mono.just(response);
        }
        String path = request.url().getPath();
        return response.bodyToMono(String.class)
                .defaultIfEmpty("")
                .timeout(Duration.ofSeconds(5))
                .onErrorResume(ex -> Mono.just(""))
                .flatMap(body -> {
                    String snippet = summarizeBody(body);
                    String hint = hintFor(status);
                    String message = "Gmail MCP returned HTTP " + status.value() + " for " + path
                            + (hint.isBlank() ? "" : " — " + hint)
                            + (snippet.isBlank() ? "" : ": " + snippet);
                    log.warn("{}", message);
                    return Mono.error(new IllegalStateException(message));
                });
    }

    private static String hintFor(HttpStatusCode status) {
        return switch (status.value()) {
            case 403 -> "check that gmailmcp.googleapis.com and gmail.googleapis.com APIs are enabled "
                    + "in your Google Cloud project, that the consent grant includes the gmail scopes, "
                    + "that the OAuth client has 'Use this client for an AI-powered agent' enabled, "
                    + "and that your account is enrolled in the Workspace Developer Preview if required";
            case 429 -> "rate limited — retry later";
            default -> status.is5xxServerError()
                    ? "Gmail MCP server error — retry later; if it persists, check Google service status"
                    : "";
        };
    }

    private static String summarizeBody(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        String singleLine = body.strip().replaceAll("\\s+", " ");
        return singleLine.length() <= 300 ? singleLine : singleLine.substring(0, 300) + "…";
    }

    private static ClientRequest withBearer(ClientRequest request, String token, boolean retried) {
        ClientRequest.Builder builder = ClientRequest.from(request);
        if (token != null && !token.isBlank()) {
            builder.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        if (retried) {
            builder.attribute(RETRIED_ATTRIBUTE, true);
        }
        return builder.build();
    }
}
