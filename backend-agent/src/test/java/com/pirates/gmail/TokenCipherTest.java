package com.pirates.gmail;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TokenCipherTest {

    @Test
    void plainModeRoundTripsWithoutKey() {
        TokenCipher cipher = new TokenCipher(new GmailProperties());
        String encrypted = cipher.encrypt("refresh-token-value");
        assertThat(encrypted).startsWith("v1:plain:");
        assertThat(cipher.decrypt(encrypted)).isEqualTo("refresh-token-value");
        assertThat(cipher.isEncryptionEnabled()).isFalse();
    }

    @Test
    void aesModeRoundTripsAndHidesPlaintext() {
        GmailProperties properties = new GmailProperties();
        byte[] key = new byte[32];
        ThreadLocalRandom.current().nextBytes(key);
        properties.setTokenEncryptionKey(Base64.getEncoder().encodeToString(key));

        TokenCipher cipher = new TokenCipher(properties);
        String encrypted = cipher.encrypt("refresh-token-value");
        assertThat(encrypted).startsWith("v1:aesgcm:");
        assertThat(encrypted).doesNotContain("refresh-token-value");
        // Random IV per value: encrypting twice must differ but decrypt identically.
        assertThat(cipher.encrypt("refresh-token-value")).isNotEqualTo(encrypted);
        assertThat(cipher.decrypt(encrypted)).isEqualTo("refresh-token-value");
        assertThat(cipher.isEncryptionEnabled()).isTrue();
    }

    @Test
    void rejectsKeysThatAreNot32Bytes() {
        GmailProperties properties = new GmailProperties();
        properties.setTokenEncryptionKey(Base64.getEncoder().encodeToString(new byte[10]));
        assertThatThrownBy(() -> new TokenCipher(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exactly 32 bytes");
    }

    @Test
    void legacyPlainValuesStillDecrypt() {
        TokenCipher cipher = new TokenCipher(new GmailProperties());
        assertThat(cipher.decrypt("legacy-token-without-prefix")).isEqualTo("legacy-token-without-prefix");
        assertThat(cipher.decrypt(null)).isNull();
    }
}
