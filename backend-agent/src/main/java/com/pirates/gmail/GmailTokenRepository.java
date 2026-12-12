package com.pirates.gmail;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

/**
 * JDBC persistence for the single connected Gmail account (row {@code id = 1}).
 *
 * <p>Compatible with both PostgreSQL (default profile) and H2 in PostgreSQL mode
 * ({@code local} profile). Tokens are optionally encrypted via {@link TokenCipher}.
 */
@Repository
public class GmailTokenRepository {

    private static final Logger log = LoggerFactory.getLogger(GmailTokenRepository.class);
    private static final long SINGLETON_ID = 1L;

    private final JdbcTemplate jdbcTemplate;
    private final TokenCipher cipher;

    public GmailTokenRepository(JdbcTemplate jdbcTemplate, TokenCipher cipher) {
        this.jdbcTemplate = jdbcTemplate;
        this.cipher = cipher;
    }

    @PostConstruct
    public void initializeSchema() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS gmail_oauth_token (
                    id BIGINT PRIMARY KEY,
                    access_token TEXT,
                    refresh_token TEXT,
                    expires_at TIMESTAMP,
                    scope TEXT,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        log.info("gmail_oauth_token schema initialized (table ready)");
    }

    public Optional<StoredGmailToken> find() {
        try {
            return Optional.ofNullable(jdbcTemplate.queryForObject(
                    "SELECT access_token, refresh_token, expires_at, scope "
                            + "FROM gmail_oauth_token WHERE id = ?",
                    (rs, rowNum) -> new StoredGmailToken(
                            cipher.decrypt(rs.getString("access_token")),
                            cipher.decrypt(rs.getString("refresh_token")),
                            toInstant(rs.getTimestamp("expires_at")),
                            rs.getString("scope")),
                    SINGLETON_ID));
        } catch (EmptyResultDataAccessException ex) {
            return Optional.empty();
        }
    }

    @Transactional
    public void save(StoredGmailToken token) {
        log.debug("Saving Gmail tokens hasRefreshToken={} expiresAt={} scope={}",
                token.refreshToken() != null && !token.refreshToken().isBlank(), token.expiresAt(), token.scope());
        int updated = jdbcTemplate.update(
                "UPDATE gmail_oauth_token SET access_token = ?, refresh_token = ?, "
                        + "expires_at = ?, scope = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                cipher.encrypt(token.accessToken()),
                cipher.encrypt(token.refreshToken()),
                token.expiresAt() == null ? null : Timestamp.from(token.expiresAt()),
                token.scope(),
                SINGLETON_ID);
        if (updated == 0) {
            jdbcTemplate.update(
                    "INSERT INTO gmail_oauth_token (id, access_token, refresh_token, expires_at, scope) "
                            + "VALUES (?, ?, ?, ?, ?)",
                    SINGLETON_ID,
                    cipher.encrypt(token.accessToken()),
                    cipher.encrypt(token.refreshToken()),
                    token.expiresAt() == null ? null : Timestamp.from(token.expiresAt()),
                    token.scope());
        }
    }

    @Transactional
    public void delete() {
        log.debug("Deleting stored Gmail tokens");
        jdbcTemplate.update("DELETE FROM gmail_oauth_token WHERE id = ?", SINGLETON_ID);
    }

    private static Instant toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
