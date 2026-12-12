package com.pirates.gmail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Optional AES-GCM encryption for tokens stored in {@code gmail_oauth_token}.
 *
 * <p>Enabled by setting {@code GMAIL_TOKEN_ENCRYPTION_KEY} to a Base64-encoded 32-byte key.
 * Values are stored with a {@code v1:aesgcm:} / {@code v1:plain:} prefix so the scheme can be
 * changed later without ambiguity. Without a key, tokens are stored as plain text (prefixed)
 * and a warning is logged — rely on database-level encryption in that case.
 */
@Component
public class TokenCipher {

    private static final Logger log = LoggerFactory.getLogger(TokenCipher.class);
    private static final String PLAIN_PREFIX = "v1:plain:";
    private static final String AES_PREFIX = "v1:aesgcm:";
    private static final int IV_LENGTH_BYTES = 12;
    private static final int TAG_LENGTH_BITS = 128;

    private final SecretKeySpec key;
    private final SecureRandom secureRandom = new SecureRandom();

    public TokenCipher(GmailProperties properties) {
        String configuredKey = properties.getTokenEncryptionKey();
        if (!StringUtils.hasText(configuredKey)) {
            this.key = null;
            log.warn("GMAIL_TOKEN_ENCRYPTION_KEY is not set; Gmail tokens will be stored in plain text. "
                    + "Set a Base64-encoded 32-byte key to encrypt tokens at rest.");
            return;
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(configuredKey.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "GMAIL_TOKEN_ENCRYPTION_KEY is not valid Base64. Provide a Base64-encoded 32-byte key.", ex);
        }
        if (decoded.length != 32) {
            throw new IllegalStateException(
                    "GMAIL_TOKEN_ENCRYPTION_KEY must decode to exactly 32 bytes (got " + decoded.length + "). "
                            + "Generate one with: openssl rand -base64 32");
        }
        this.key = new SecretKeySpec(decoded, "AES");
        log.info("TokenCipher initialized with AES-GCM encryption enabled");
    }

    public boolean isEncryptionEnabled() {
        return key != null;
    }

    public String encrypt(String plaintext) {
        if (plaintext == null) {
            return null;
        }
        if (key == null) {
            return PLAIN_PREFIX + plaintext;
        }
        try {
            byte[] iv = new byte[IV_LENGTH_BYTES];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + ciphertext.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ciphertext, 0, combined, iv.length, ciphertext.length);
            return AES_PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (Exception ex) {
            log.error("Failed to encrypt Gmail token", ex);
            throw new IllegalStateException("Failed to encrypt Gmail token", ex);
        }
    }

    public String decrypt(String storedValue) {
        if (storedValue == null) {
            return null;
        }
        if (storedValue.startsWith(PLAIN_PREFIX)) {
            return storedValue.substring(PLAIN_PREFIX.length());
        }
        if (!storedValue.startsWith(AES_PREFIX)) {
            // Legacy plain value written before this cipher existed.
            return storedValue;
        }
        if (key == null) {
            throw new IllegalStateException("Stored Gmail token is encrypted but "
                    + "GMAIL_TOKEN_ENCRYPTION_KEY is not configured");
        }
        try {
            byte[] combined = Base64.getDecoder().decode(storedValue.substring(AES_PREFIX.length()));
            byte[] iv = new byte[IV_LENGTH_BYTES];
            System.arraycopy(combined, 0, iv, 0, IV_LENGTH_BYTES);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] plaintext = cipher.doFinal(combined, IV_LENGTH_BYTES, combined.length - IV_LENGTH_BYTES);
            return new String(plaintext, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            log.warn("Failed to decrypt stored Gmail token (wrong or missing GMAIL_TOKEN_ENCRYPTION_KEY?)", ex);
            throw new IllegalStateException("Failed to decrypt Gmail token", ex);
        }
    }
}
