package com.apexbank.modules.adminaudit.infrastructure.persistence;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class AuditExportStore {
    private static final int MAX_ATTEMPTS = 3;
    private static final int MAINTENANCE_BATCH = 16;

    private final JdbcClient jdbc;

    @Transactional(propagation = Propagation.MANDATORY)
    public void insert(UUID id, UUID requester, Instant expires, List<UUID> selected) {
        jdbc.sql("""
                INSERT INTO audit_export (id, requester_id, expires_at, row_count)
                VALUES (:id, :requester, :expires, :count)
                """).param("id", id).param("requester", requester).param("expires", timestamp(expires))
                .param("count", selected.size()).update();
        if (!selected.isEmpty()) {
            jdbc.sql("""
                    INSERT INTO audit_export_selection (export_id, ordinal, audit_log_id)
                    SELECT :id, ordinal, audit_log_id
                    FROM unnest(CAST(:selected AS uuid[])) WITH ORDINALITY AS selection(audit_log_id, ordinal)
                    """).param("id", id).param("selected", new SqlArrayValue("uuid", selected.toArray())).update();
        }
    }

    public Optional<Job> find(UUID requester, UUID id, boolean issuing) {
        String sql = """
                SELECT status, expires_at, row_count, failure_code FROM audit_export
                WHERE id = :id AND requester_id = :requester
                """;
        return jdbc.sql(issuing ? sql + " FOR SHARE" : sql).param("id", id).param("requester", requester)
                .query((row, index) -> new Job(row.getString("status"),
                        row.getObject("expires_at", OffsetDateTime.class).toInstant(),
                        row.getInt("row_count"), row.getString("failure_code"))).optional();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public Optional<Lease> claim(Instant now, Instant until) {
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT id FROM audit_export WHERE status = 'PENDING' AND expires_at > :now
                        AND attempts < :maximum AND (lease_until IS NULL OR lease_until <= :now)
                    ORDER BY expires_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE audit_export job SET attempts = job.attempts + 1, lease_until = :until
                FROM candidate WHERE job.id = candidate.id
                RETURNING job.id, job.attempts, job.row_count
                """).param("now", timestamp(now)).param("until", timestamp(until)).param("maximum", MAX_ATTEMPTS)
                .query((row, index) -> new Lease(row.getObject("id", UUID.class), row.getInt("attempts"),
                        row.getInt("row_count"))).optional();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public void finish(Lease lease, Instant now, String failure) {
        jdbc.sql("""
                UPDATE audit_export
                SET status = :status, failure_code = :failure, lease_until = NULL
                WHERE id = :id AND status = 'PENDING' AND attempts = :attempt
                    AND expires_at > :now AND lease_until > :now
                """).param("status", failure == null ? "READY" : "FAILED").param("failure", failure)
                .param("id", lease.id()).param("attempt", lease.attempt()).param("now", timestamp(now)).update();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public int reapExhausted(Instant now) {
        return jdbc.sql("""
                WITH exhausted AS (
                    SELECT id FROM audit_export WHERE status = 'PENDING' AND attempts = :maximum
                        AND expires_at > :now AND lease_until <= :now
                    ORDER BY expires_at, id LIMIT :batch FOR UPDATE SKIP LOCKED
                )
                UPDATE audit_export job SET status = 'FAILED', failure_code = 'RETRIES_EXHAUSTED', lease_until = NULL
                FROM exhausted WHERE job.id = exhausted.id
                """).param("now", timestamp(now)).param("maximum", MAX_ATTEMPTS)
                .param("batch", MAINTENANCE_BATCH).update();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public int deleteExpired(Instant now) {
        return jdbc.sql("""
                WITH expired AS (
                    SELECT id FROM audit_export WHERE expires_at <= :now
                    ORDER BY expires_at, id LIMIT :batch FOR UPDATE SKIP LOCKED
                )
                DELETE FROM audit_export job USING expired WHERE job.id = expired.id
                """).param("now", timestamp(now)).param("batch", MAINTENANCE_BATCH).update();
    }

    private static OffsetDateTime timestamp(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    public record Job(String status, Instant expiresAt, int rowCount, String failureCode) {}

    public record Lease(UUID id, int attempt, int rowCount) {}
}
