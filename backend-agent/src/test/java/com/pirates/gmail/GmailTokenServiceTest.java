package com.pirates.gmail;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class GmailTokenServiceTest {

    @Mock
    private GmailTokenRepository repository;

    @Mock
    private GoogleTokenClient tokenClient;

    private final GmailProperties properties = new GmailProperties();
    private GmailTokenService service;

    @BeforeEach
    void setUp() {
        service = new GmailTokenService(properties, repository, tokenClient);
        when(repository.find()).thenReturn(Optional.empty());
    }

    @Test
    void statusIsNoneWhenNothingConfigured() {
        assertThat(service.status().connected()).isFalse();
        assertThat(service.status().source()).isEqualTo("NONE");
        assertThat(service.getValidAccessTokenBlocking()).isNull();
    }

    @Test
    void envAccessTokenIsUsedAsFallback() {
        properties.setAccessToken("env-access-token");

        GmailTokenService.TokenStatus status = service.status();
        assertThat(status.connected()).isTrue();
        assertThat(status.source()).isEqualTo("ENV_ACCESS_TOKEN");
        assertThat(status.redirectUri()).isEqualTo(GmailProperties.DEFAULT_REDIRECT_URI);
        assertThat(status.oauthConfigured()).isFalse();
        assertThat(service.getValidAccessTokenBlocking()).isEqualTo("env-access-token");
        verify(tokenClient, never()).refreshAccessToken(any());
    }

    @Test
    void envRefreshTokenIsExchangedAndPersisted() {
        properties.setRefreshToken("env-refresh-token");
        when(tokenClient.refreshAccessToken("env-refresh-token"))
                .thenReturn(new GoogleTokenClient.TokenResponse("fresh-access", null, 3600, "gmail.readonly"));

        assertThat(service.status().source()).isEqualTo("ENV_REFRESH_TOKEN");
        assertThat(service.getValidAccessTokenBlocking()).isEqualTo("fresh-access");

        ArgumentCaptor<StoredGmailToken> saved = ArgumentCaptor.forClass(StoredGmailToken.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().accessToken()).isEqualTo("fresh-access");
        // Google does not re-issue a refresh token on refresh: the old one must be kept.
        assertThat(saved.getValue().refreshToken()).isEqualTo("env-refresh-token");
        assertThat(saved.getValue().expiresAt()).isAfter(Instant.now().plus(59, ChronoUnit.MINUTES));
    }

    @Test
    void usableStoredTokenIsReturnedWithoutRefreshing() {
        StoredGmailToken stored = new StoredGmailToken(
                "stored-access", "stored-refresh",
                Instant.now().plus(30, ChronoUnit.MINUTES), "gmail.readonly");
        when(repository.find()).thenReturn(Optional.of(stored));

        assertThat(service.status().source()).isEqualTo("DATABASE");
        assertThat(service.status().scope()).isEqualTo("gmail.readonly");
        assertThat(service.getValidAccessTokenBlocking()).isEqualTo("stored-access");
        verify(tokenClient, never()).refreshAccessToken(any());
    }

    @Test
    void expiredStoredTokenIsRefreshedWithStoredRefreshToken() {
        StoredGmailToken stored = new StoredGmailToken(
                "stale-access", "stored-refresh",
                Instant.now().minus(5, ChronoUnit.MINUTES), "gmail.readonly");
        when(repository.find()).thenReturn(Optional.of(stored));
        when(tokenClient.refreshAccessToken("stored-refresh"))
                .thenReturn(new GoogleTokenClient.TokenResponse("fresh-access", "rotated-refresh", 3600, null));

        assertThat(service.getValidAccessTokenBlocking()).isEqualTo("fresh-access");

        ArgumentCaptor<StoredGmailToken> saved = ArgumentCaptor.forClass(StoredGmailToken.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().refreshToken()).isEqualTo("rotated-refresh");
    }

    @Test
    void forceRefreshBypassesUsableStoredToken() {
        // A token can look unexpired locally yet be rejected by Google (revoked,
        // secret rotation); the force path used after a 401 must mint a new one
        // instead of returning the cached credential.
        StoredGmailToken stored = new StoredGmailToken(
                "cached-access", "stored-refresh",
                Instant.now().plus(30, ChronoUnit.MINUTES), "gmail.readonly");
        when(repository.find()).thenReturn(Optional.of(stored));
        when(tokenClient.refreshAccessToken("stored-refresh"))
                .thenReturn(new GoogleTokenClient.TokenResponse("fresh-access", null, 3600, null));

        assertThat(service.refreshAccessTokenBlocking()).isEqualTo("cached-access");
        verify(tokenClient, never()).refreshAccessToken(any());

        assertThat(service.forceRefreshAccessTokenBlocking()).isEqualTo("fresh-access");
        verify(tokenClient).refreshAccessToken("stored-refresh");
    }

    @Test
    void storeAuthorizationCodePersistsTokens() {
        when(tokenClient.exchangeAuthorizationCode(eq("auth-code"), eq("http://localhost:8080/cb")))
                .thenReturn(new GoogleTokenClient.TokenResponse("at", "rt", 3600, "gmail.readonly"));

        service.storeAuthorizationCode("auth-code", "http://localhost:8080/cb");

        ArgumentCaptor<StoredGmailToken> saved = ArgumentCaptor.forClass(StoredGmailToken.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().accessToken()).isEqualTo("at");
        assertThat(saved.getValue().refreshToken()).isEqualTo("rt");
    }

    @Test
    void disconnectDeletesStoredTokens() {
        service.disconnectBlocking();
        verify(repository).delete();
    }
}
