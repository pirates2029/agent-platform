package com.pirates.gmail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Duration;
import java.util.Map;

/**
 * {@link GoogleTokenClient} backed by WebFlux {@link WebClient} against
 * {@code https://oauth2.googleapis.com/token}.
 */
@Component
public class WebClientGoogleTokenClient implements GoogleTokenClient {

    private static final Logger log = LoggerFactory.getLogger(WebClientGoogleTokenClient.class);
    private static final String TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final GmailProperties properties;
    private final WebClient webClient;

    @Autowired
    public WebClientGoogleTokenClient(GmailProperties properties) {
        this(properties, WebClient.builder().baseUrl(TOKEN_ENDPOINT).build());
    }

    WebClientGoogleTokenClient(GmailProperties properties, WebClient webClient) {
        this.properties = properties;
        this.webClient = webClient;
    }

    @Override
    public TokenResponse exchangeAuthorizationCode(String code, String redirectUri) {
        MultiValueMap<String, String> form = baseForm();
        form.set("grant_type", "authorization_code");
        form.set("code", code);
        form.set("redirect_uri", redirectUri);
        return execute(form);
    }

    @Override
    public TokenResponse refreshAccessToken(String refreshToken) {
        MultiValueMap<String, String> form = baseForm();
        form.set("grant_type", "refresh_token");
        form.set("refresh_token", refreshToken);
        return execute(form);
    }

    private MultiValueMap<String, String> baseForm() {
        if (!properties.isOAuthConfigured()) {
            throw new IllegalStateException("Gmail OAuth is not configured: set "
                    + "GMAIL_OAUTH_CLIENT_ID and GMAIL_OAUTH_CLIENT_SECRET (see documentation/gmail-mcp.md)");
        }
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.set("client_id", properties.getOauth().getClientId());
        form.set("client_secret", properties.getOauth().getClientSecret());
        return form;
    }

    @SuppressWarnings("unchecked")
    private TokenResponse execute(MultiValueMap<String, String> form) {
        String grantType = form.getFirst("grant_type");
        log.debug("POST Google token endpoint grant_type={}", grantType);
        Map<String, Object> body;
        try {
            body = webClient.post()
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(BodyInserters.fromFormData(form))
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block(TIMEOUT);
        } catch (WebClientResponseException ex) {
            log.warn("Google token endpoint error grant_type={} httpStatus={} body={}",
                    grantType, ex.getStatusCode().value(), ex.getResponseBodyAsString());
            throw new IllegalStateException("Google token endpoint returned HTTP "
                    + ex.getStatusCode().value() + ": " + ex.getResponseBodyAsString(), ex);
        }
        if (body == null || !(body.get("access_token") instanceof String accessToken)
                || !StringUtils.hasText(accessToken)) {
            log.warn("Google token endpoint response without access_token grant_type={}", grantType);
            throw new IllegalStateException("Google token endpoint returned no access_token");
        }
        Object expiresIn = body.get("expires_in");
        long expiresInSeconds = expiresIn instanceof Number number ? number.longValue() : 3600L;
        boolean refreshTokenPresent = body.get("refresh_token") != null;
        log.debug("Google token endpoint ok grant_type={} expiresInSeconds={} refreshTokenPresent={}",
                grantType, expiresInSeconds, refreshTokenPresent);
        return new TokenResponse(
                accessToken,
                refreshTokenPresent ? String.valueOf(body.get("refresh_token")) : null,
                expiresInSeconds,
                body.get("scope") != null ? String.valueOf(body.get("scope")) : null);
    }
}
