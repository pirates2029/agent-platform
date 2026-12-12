package com.pirates.gmail;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class GmailOAuthControllerTest {

    @Mock
    private GmailTokenService tokenService;

    private final GmailProperties properties = new GmailProperties();
    private GmailOAuthController controller;

    @BeforeEach
    void setUp() {
        controller = new GmailOAuthController(properties, tokenService);
    }

    private void configureOAuth() {
        properties.getOauth().setClientId("test-client-id");
        properties.getOauth().setClientSecret("test-client-secret");
    }

    private ServerHttpRequest requestAt(String uri) {
        ServerHttpRequest request = mock(ServerHttpRequest.class);
        when(request.getURI()).thenReturn(URI.create(uri));
        return request;
    }

    private ServerHttpRequest localhostRequest() {
        return requestAt("http://localhost:8080/api/oauth/gmail/authorize");
    }

    @Test
    void authorizeReturns503WhenOAuthNotConfigured() {
        var response = controller.authorize(localhostRequest());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).contains("GMAIL_OAUTH_CLIENT_ID");
    }

    @Test
    void authorizeRedirectsToGoogleConsentWithOfflineAccessAndStateCookie() {
        configureOAuth();

        var response = controller.authorize(localhostRequest());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SEE_OTHER);
        String location = response.getHeaders().getFirst(HttpHeaders.LOCATION);
        assertThat(location)
                .contains("https://accounts.google.com/o/oauth2/v2/auth")
                .contains("client_id=test-client-id")
                .contains("access_type=offline")
                .contains("prompt=consent")
                .contains("gmail.readonly")
                .contains("state=")
                // Derived from the request (no redirect-uri configured): the exact
                // value that must be registered on the OAuth client.
                .contains("redirect_uri=http://localhost:8080/api/oauth/gmail/callback");
        assertThat(response.getHeaders().getFirst(HttpHeaders.SET_COOKIE))
                .contains(GmailOAuthController.STATE_COOKIE);
    }

    @Test
    void authorizeDerivesRedirectUriFromRequestHostAndPort() {
        configureOAuth();

        var response = controller.authorize(requestAt("http://127.0.0.1:8081/api/oauth/gmail/authorize"));

        assertThat(response.getHeaders().getFirst(HttpHeaders.LOCATION))
                .contains("redirect_uri=http://127.0.0.1:8081/api/oauth/gmail/callback");
    }

    @Test
    void authorizeUsesConfiguredRedirectUriVerbatim() {
        configureOAuth();
        properties.getOauth().setRedirectUri("https://example.com:8443/api/oauth/gmail/callback");

        var response = controller.authorize(localhostRequest());

        assertThat(response.getHeaders().getFirst(HttpHeaders.LOCATION))
                .contains("redirect_uri=https://example.com:8443/api/oauth/gmail/callback");
    }

    @Test
    void callbackRejectsMismatchedState() {
        configureOAuth();

        StepVerifier.create(controller.callback("code-1", "state-from-google", null, "different-cookie", localhostRequest()))
                .assertNext(response -> assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST))
                .verifyComplete();
    }

    @Test
    void callbackExchangesCodeAndRedirectsToSuccessUri() {
        configureOAuth();
        when(tokenService.storeAuthorizationCodeReactive(anyString(), anyString()))
                .thenReturn(Mono.empty());

        StepVerifier.create(controller.callback("code-1", "state-1", null, "state-1", localhostRequest()))
                .assertNext(response -> {
                    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SEE_OTHER);
                    assertThat(response.getHeaders().getFirst(HttpHeaders.LOCATION))
                            .isEqualTo(properties.getOauth().getSuccessRedirectUri());
                })
                .verifyComplete();

        // The token exchange must use the exact redirect_uri sent in the authorize
        // request, or Google rejects it with redirect_uri_mismatch.
        verify(tokenService).storeAuthorizationCodeReactive(
                eq("code-1"), eq("http://localhost:8080/api/oauth/gmail/callback"));
    }

    @Test
    void callbackReportsGoogleError() {
        StepVerifier.create(controller.callback(null, null, "access_denied", null, localhostRequest()))
                .assertNext(response -> {
                    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(response.getBody()).contains("access_denied");
                })
                .verifyComplete();
    }

    @Test
    void statusReturnsTokenServiceStatus() {
        when(tokenService.statusReactive())
                .thenReturn(Mono.just(new GmailTokenService.TokenStatus(true, true, null, "ENV_REFRESH_TOKEN",
                        GmailProperties.DEFAULT_REDIRECT_URI, true, "https://www.googleapis.com/auth/gmail.readonly")));

        StepVerifier.create(controller.status())
                .assertNext(status -> {
                    assertThat(status.connected()).isTrue();
                    assertThat(status.source()).isEqualTo("ENV_REFRESH_TOKEN");
                    assertThat(status.redirectUri()).isEqualTo(GmailProperties.DEFAULT_REDIRECT_URI);
                    assertThat(status.oauthConfigured()).isTrue();
                    assertThat(status.scope()).isEqualTo("https://www.googleapis.com/auth/gmail.readonly");
                })
                .verifyComplete();
    }
}
