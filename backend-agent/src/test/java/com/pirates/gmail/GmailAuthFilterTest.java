package com.pirates.gmail;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class GmailAuthFilterTest {

    @Mock
    private GmailTokenService tokenService;

    private final List<ClientRequest> captured = new ArrayList<>();
    private GmailAuthFilter filter;

    @BeforeEach
    void setUp() {
        captured.clear();
        filter = new GmailAuthFilter(tokenService);
    }

    private ClientRequest request() {
        return ClientRequest.create(HttpMethod.POST, URI.create("https://gmailmcp.googleapis.com/mcp/v1")).build();
    }

    private ExchangeFunction responding(HttpStatus... statuses) {
        AtomicInteger index = new AtomicInteger();
        return req -> {
            captured.add(req);
            HttpStatus status = statuses[Math.min(index.getAndIncrement(), statuses.length - 1)];
            return Mono.just(ClientResponse.create(status).build());
        };
    }

    @Test
    void addsBearerTokenToRequest() {
        when(tokenService.getValidAccessToken()).thenReturn(Mono.just("tok-1"));

        StepVerifier.create(filter.filter(request(), responding(HttpStatus.OK)))
                .assertNext(response -> assertThat(response.statusCode()).isEqualTo(HttpStatus.OK))
                .verifyComplete();

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).headers().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer tok-1");
    }

    @Test
    void sendsRequestWithoutAuthorizationWhenNoTokenAvailable() {
        when(tokenService.getValidAccessToken()).thenReturn(Mono.empty());

        StepVerifier.create(filter.filter(request(), responding(HttpStatus.OK)))
                .assertNext(response -> assertThat(response.statusCode()).isEqualTo(HttpStatus.OK))
                .verifyComplete();

        assertThat(captured.get(0).headers().getFirst(HttpHeaders.AUTHORIZATION)).isNull();
    }

    @Test
    void refreshesTokenOnceAndRetriesOn401() {
        when(tokenService.getValidAccessToken()).thenReturn(Mono.just("stale-tok"));
        when(tokenService.refreshAccessToken()).thenReturn(Mono.just("fresh-tok"));

        StepVerifier.create(filter.filter(request(), responding(HttpStatus.UNAUTHORIZED, HttpStatus.OK)))
                .assertNext(response -> assertThat(response.statusCode()).isEqualTo(HttpStatus.OK))
                .verifyComplete();

        assertThat(captured).hasSize(2);
        assertThat(captured.get(0).headers().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer stale-tok");
        assertThat(captured.get(1).headers().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer fresh-tok");
    }

    @Test
    void surfacesClearErrorWhenRefreshStillReturns401() {
        when(tokenService.getValidAccessToken()).thenReturn(Mono.just("stale-tok"));
        when(tokenService.refreshAccessToken()).thenReturn(Mono.just("still-bad-tok"));

        // Instead of surfacing the raw 401 body (which the MCP transport turns into
        // a giant misleading "Can't parse the jsonResponse" dump), the filter fails
        // with an actionable message after exactly one retry.
        StepVerifier.create(filter.filter(request(), responding(HttpStatus.UNAUTHORIZED)))
                .expectErrorMatches(ex -> ex instanceof IllegalStateException
                        && ex.getMessage().contains("HTTP 401 after token refresh")
                        && ex.getMessage().contains("reconnect Gmail"))
                .verify();

        // First attempt + exactly one retry.
        assertThat(captured).hasSize(2);
    }

    @Test
    void surfacesClearErrorOn403WithoutRetrying() {
        when(tokenService.getValidAccessToken()).thenReturn(Mono.just("tok-1"));
        when(tokenService.refreshAccessToken()).thenReturn(Mono.just("tok-2"));

        // 403 (e.g. gmailmcp API not enabled / insufficient scopes) must surface with
        // its real status and hint instead of the transport's parse-error dump.
        StepVerifier.create(filter.filter(request(), responding(HttpStatus.FORBIDDEN)))
                .expectErrorMatches(ex -> ex instanceof IllegalStateException
                        && ex.getMessage().contains("HTTP 403")
                        && ex.getMessage().contains("gmailmcp.googleapis.com"))
                .verify();

        assertThat(captured).hasSize(1);
    }

    @Test
    void surfacesClearErrorWhenRetryReturns403() {
        when(tokenService.getValidAccessToken()).thenReturn(Mono.just("stale-tok"));
        when(tokenService.refreshAccessToken()).thenReturn(Mono.just("fresh-tok"));

        StepVerifier.create(filter.filter(request(), responding(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN)))
                .expectErrorMatches(ex -> ex instanceof IllegalStateException
                        && ex.getMessage().contains("HTTP 403"))
                .verify();

        assertThat(captured).hasSize(2);
    }

    @Test
    void passesThrough405OnGetSseStreamRequest() {
        when(tokenService.getValidAccessToken()).thenReturn(Mono.just("tok-1"));

        // Stateless MCP servers legitimately answer the GET SSE-stream request with
        // 405; the transport handles that itself, so the filter must not convert it.
        ClientRequest getRequest = ClientRequest.create(HttpMethod.GET,
                URI.create("https://gmailmcp.googleapis.com/mcp/v1")).build();

        StepVerifier.create(filter.filter(getRequest, responding(HttpStatus.METHOD_NOT_ALLOWED)))
                .assertNext(response -> assertThat(response.statusCode())
                        .isEqualTo(HttpStatus.METHOD_NOT_ALLOWED))
                .verifyComplete();

        assertThat(captured).hasSize(1);
    }

    @Test
    void surfacesClearErrorOn401WhenNoRefreshTokenAvailable() {
        when(tokenService.getValidAccessToken()).thenReturn(Mono.just("stale-tok"));
        when(tokenService.refreshAccessToken()).thenReturn(Mono.empty());

        StepVerifier.create(filter.filter(request(), responding(HttpStatus.UNAUTHORIZED)))
                .expectErrorMatches(ex -> ex instanceof IllegalStateException
                        && ex.getMessage().contains("HTTP 401")
                        && ex.getMessage().contains("no refresh token"))
                .verify();

        assertThat(captured).hasSize(1);
    }
}
