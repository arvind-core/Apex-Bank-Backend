package com.apexbank.modules.auth.infrastructure.persistence.telegram;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class TelegramLinkStore {
    private final JdbcClient jdbc;

    public Linkage lockCustomer(UUID customer) {
        return jdbc.sql("""
                SELECT notification_telegram_revision, telegram_chat_id IS NOT NULL AS linked
                FROM customer WHERE id = :customer FOR UPDATE
                """).param("customer", customer)
                .query((row, index) -> new Linkage(row.getObject(1, UUID.class), row.getBoolean(2))).single();
    }

    public Optional<Challenge> active(UUID customer) {
        return jdbc.sql("""
                SELECT id, proof_reference, auth_revision, linkage_revision, token_hash, status,
                    matched_telegram_chat_id, expires_at, expires_at <= statement_timestamp() AS expired
                FROM telegram_link_challenge
                WHERE customer_id = :customer AND status IN ('PENDING', 'MATCHED') FOR UPDATE
                """).param("customer", customer).query((row, index) -> new Challenge(
                row.getObject("id", UUID.class), row.getObject("proof_reference", UUID.class),
                row.getLong("auth_revision"), row.getObject("linkage_revision", UUID.class),
                row.getString("token_hash"), row.getObject("matched_telegram_chat_id", Long.class),
                row.getObject("expires_at", OffsetDateTime.class).toInstant(), row.getBoolean("expired"))).optional();
    }

    public boolean hasExpired(UUID customer) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM telegram_link_challenge WHERE customer_id = :customer
                    AND status = 'EXPIRED')
                """).param("customer", customer).query(Boolean.class).single();
    }

    public Instant create(UUID id, UUID customer, UUID proof, long authRevision, UUID linkageRevision,
                          String hash, Instant previousExpiry) {
        return jdbc.sql("""
                INSERT INTO telegram_link_challenge
                    (id, customer_id, proof_reference, auth_revision, linkage_revision, token_hash, status, expires_at)
                VALUES (:id, :customer, :proof, :auth, :linkage, :hash, 'PENDING',
                    coalesce(:expiry, statement_timestamp() + interval '30 minutes'))
                RETURNING expires_at
                """).param("id", id).param("customer", customer).param("proof", proof)
                .param("auth", authRevision).param("linkage", linkageRevision).param("hash", hash)
                .param("expiry", previousExpiry == null ? null : previousExpiry.atOffset(ZoneOffset.UTC),
                        java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .query(OffsetDateTime.class).single().toInstant();
    }

    public void replaceProof(UUID challenge, UUID proof) {
        jdbc.sql("UPDATE telegram_link_challenge SET proof_reference = :proof WHERE id = :id")
                .param("proof", proof).param("id", challenge).update();
    }

    public void expire(UUID customer) {
        jdbc.sql("""
                UPDATE telegram_link_challenge SET status = 'EXPIRED', matched_telegram_chat_id = NULL,
                    updated_at = statement_timestamp()
                WHERE customer_id = :customer AND status IN ('PENDING', 'MATCHED')
                """).param("customer", customer).update();
    }

    public Optional<CachedMatch> match(String hash, long chatId) {
        return jdbc.sql("""
                UPDATE telegram_link_challenge SET status = 'MATCHED', matched_telegram_chat_id = :chat,
                    updated_at = statement_timestamp()
                WHERE token_hash = :hash AND status = 'PENDING' AND expires_at > statement_timestamp()
                RETURNING id, expires_at
                """).param("hash", hash).param("chat", chatId)
                .query((row, index) -> new CachedMatch(row.getObject(1, UUID.class),
                        row.getObject(2, OffsetDateTime.class).toInstant())).optional();
    }

    public List<CachedMatch> matchesForCache() {
        return jdbc.sql("""
                SELECT id, expires_at FROM telegram_link_challenge
                WHERE status = 'MATCHED' AND expires_at > statement_timestamp()
                ORDER BY expires_at, id LIMIT 100
                """).query((row, index) -> new CachedMatch(row.getObject(1, UUID.class),
                        row.getObject(2, OffsetDateTime.class).toInstant())).list();
    }

    public Optional<Checkpoint> checkpoint() {
        return jdbc.sql("""
                SELECT next_offset, last_nonempty_at FROM telegram_update_checkpoint WHERE id = 1 AND next_offset IS NOT NULL
                """).query((row, index) -> new Checkpoint(row.getLong(1),
                        row.getObject(2, OffsetDateTime.class).toInstant())).optional();
    }

    public boolean claimChat(long chatId) {
        return jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtext('m41-telegram-chat'), hashtext(CAST(:chat AS text)))")
                .param("chat", chatId).query(Boolean.class).single();
    }

    public boolean chatIsLinked(long chatId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM customer WHERE telegram_chat_id = :chat)")
                .param("chat", chatId).query(Boolean.class).single();
    }

    public boolean consume(UUID id) {
        return jdbc.sql("""
                UPDATE telegram_link_challenge SET status = 'CONSUMED', matched_telegram_chat_id = NULL,
                    consumed_at = statement_timestamp(), updated_at = statement_timestamp()
                WHERE id = :id AND status = 'MATCHED' AND expires_at > statement_timestamp()
                """).param("id", id).update() == 1;
    }

    public UUID setChat(UUID customer, Long chatId) {
        return jdbc.sql("""
                UPDATE customer SET telegram_chat_id = :chat, notification_telegram_revision = gen_random_uuid()
                WHERE id = :customer
                RETURNING notification_telegram_revision
                """).param("chat", chatId, java.sql.Types.BIGINT).param("customer", customer).query(UUID.class).single();
    }

    public Optional<Lease> acquire(UUID owner) {
        return jdbc.sql("""
                WITH available AS (
                    SELECT id FROM telegram_update_checkpoint
                    WHERE id = 1 AND (lease_owner IS NULL OR lease_expires_at <= statement_timestamp())
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE telegram_update_checkpoint SET lease_owner = :owner,
                    lease_expires_at = statement_timestamp() + interval '15 seconds'
                FROM available WHERE telegram_update_checkpoint.id = available.id
                RETURNING CASE WHEN last_nonempty_at > statement_timestamp() - interval '5 days 23 hours'
                    THEN next_offset END AS safe_offset
                """).param("owner", owner).query((row, index) ->
                new Lease(owner, row.getObject("safe_offset", Long.class))).optional();
    }

    public boolean fence(UUID owner) {
        return jdbc.sql("""
                SELECT id FROM telegram_update_checkpoint
                WHERE id = 1 AND lease_owner = :owner AND lease_expires_at > statement_timestamp()
                FOR UPDATE
                """).param("owner", owner).query(Integer.class).optional().isPresent();
    }

    public boolean advance(UUID owner, long offset) {
        return jdbc.sql("""
                UPDATE telegram_update_checkpoint SET next_offset = :offset,
                    last_nonempty_at = statement_timestamp(), updated_at = statement_timestamp()
                WHERE id = 1 AND lease_owner = :owner AND lease_expires_at > statement_timestamp()
                """).param("owner", owner).param("offset", offset).update() == 1;
    }

    public void release(UUID owner) {
        jdbc.sql("""
                UPDATE telegram_update_checkpoint SET lease_owner = NULL, lease_expires_at = NULL
                WHERE id = 1 AND lease_owner = :owner
                """).param("owner", owner).update();
    }

    public record Linkage(UUID revision, boolean linked) {}
    public record Lease(UUID owner, Long offset) {}
    public record Checkpoint(long offset, Instant recordedAt) {}
    public record CachedMatch(UUID challengeId, Instant expiresAt) {}
    public record Challenge(UUID id, UUID proof, long authRevision, UUID linkageRevision, String hash, Long chat,
                            Instant expiresAt, boolean expired) {
        @Override public String toString() { return "TelegramLinkChallenge[REDACTED]"; }
    }
}
