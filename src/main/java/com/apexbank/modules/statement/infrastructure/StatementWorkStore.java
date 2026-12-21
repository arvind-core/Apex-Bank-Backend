package com.apexbank.modules.statement.infrastructure;

import static com.apexbank.modules.statement.infrastructure.StatementRequestStore.instant;
import static com.apexbank.modules.statement.infrastructure.StatementRequestStore.utc;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.statement.domain.StatementRequest.Failure;
import com.apexbank.modules.statement.domain.StatementRequest.Format;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
public class StatementWorkStore {
    private static final String LIVE = "r.id = :id AND r.lease_token = :token AND r.lease_until > :now";
    private static final String FINISH_FAILED = """
            status = 'FAILED', failure_code = :code, email_state = :emailState,
            lease_token = NULL, lease_until = NULL, terminal_at = :now,
            purge_after = :now + retention_days * interval '24 hours'
            """;
    private static final String EXHAUSTED = """
            r.status IN ('REQUESTED', 'PROCESSING') AND (r.lease_until IS NULL OR r.lease_until <= :now)
            AND (r.execution_deadline <= :now OR r.attempts = 3 OR r.email_state = 'SENDING')
            """;

    private final JdbcClient jdbc;
    private final Clock clock;
    private final AuditRecorder audit;

    public Optional<Lease> claimGeneration() {
        Instant now = now();
        var lease = jdbc.sql("""
                WITH candidate AS (
                    SELECT id FROM statement_request
                    WHERE status IN ('REQUESTED', 'PROCESSING') AND email_state = 'WAITING'
                        AND due_at <= :now AND execution_deadline > :now AND attempts < 3
                        AND (lease_until IS NULL OR lease_until <= :now)
                    ORDER BY due_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE statement_request r SET status = 'PROCESSING', attempts = r.attempts + 1,
                    lease_token = gen_random_uuid(), lease_until = least(r.execution_deadline, :now + interval '2 minutes')
                FROM candidate WHERE r.id = candidate.id
                RETURNING r.id, r.lease_token, r.lease_until
                """).param("now", utc(now)).query((row, index) -> new Lease(row.getObject("id", UUID.class),
                        row.getObject("lease_token", UUID.class), instant(row, "lease_until"))).optional();
        lease.ifPresent(receipt -> abandonUploads(receipt.id()));
        return lease;
    }

    public Optional<Artifact> startUpload(Lease lease) {
        Instant now = now();
        if (!lockLiveRequest(lease, now, "AND r.artifact_id IS NULL AND r.email_state = 'WAITING'")) {
            return Optional.empty();
        }
        return live("""
                INSERT INTO statement_object (id, request_id, format, upload_token, created_at, state, delete_after)
                SELECT gen_random_uuid(), r.id, r.format, r.lease_token, :now, 'INTENT', r.lease_until + interval '2 minutes'
                FROM statement_request r WHERE
                """ + LIVE + """
                 ON CONFLICT (request_id, upload_token) DO NOTHING
                RETURNING id, format, object_key, byte_count
                """, lease, now).query(StatementWorkStore::artifact).optional();
    }

    public boolean confirmUpload(Lease lease, UUID objectId, int size) {
        Instant now = now();
        if (!lockLiveRequest(lease, now, "AND r.artifact_id IS NULL AND r.email_state = 'WAITING'")) {
            return false;
        }
        boolean stored = jdbc.sql("""
                UPDATE statement_object SET state = 'STORED', byte_count = :size, delete_after = NULL
                WHERE id = :object AND request_id = :id AND upload_token = :token AND state = 'INTENT'
                """).param("object", objectId).param("id", lease.id()).param("token", lease.token()).param("size", size).update() == 1;
        if (stored) {
            live("UPDATE statement_request r SET artifact_id = :object WHERE " + LIVE, lease, now)
                    .param("object", objectId).update();
        }
        return stored;
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public Optional<Artifact> storedForGeneration(Lease lease) {
        return live("""
                SELECT o.id, o.format, o.object_key, o.byte_count
                FROM statement_request r JOIN statement_object o ON o.id = r.artifact_id
                WHERE o.state = 'STORED' AND
                """ + LIVE, lease, now()).query(StatementWorkStore::artifact).optional();
    }

    public Optional<Destination> startInitialSend(Lease lease) {
        if (!lockCustomer(lease.id())) {
            return Optional.empty();
        }
        Instant now = now();
        if (!lockLiveRequest(lease, now, "AND r.artifact_id IS NOT NULL AND r.email_state = 'WAITING'")) {
            return Optional.empty();
        }
        var destination = live("""
                SELECT c.email, c.notification_email_revision
                FROM statement_request r JOIN customer c ON c.id = r.customer_id
                JOIN user_account u ON u.id = c.user_account_id
                WHERE u.status = 'ACTIVE' AND r.destination_revision = c.notification_email_revision AND
                """ + LIVE, lease, now).query((row, index) -> new Destination(row.getString("email"),
                        row.getObject("notification_email_revision", UUID.class))).optional();
        if (destination.isEmpty()) {
            failed(lease.id(), now, Failure.STATEMENT_GENERATION_FAILED, "REJECTED");
        } else {
            live("UPDATE statement_request r SET email_state = 'SENDING' WHERE " + LIVE, lease, now).update();
        }
        return destination;
    }

    public boolean finishInitialSend(Lease lease, SendOutcome outcome) {
        if (!lockCustomer(lease.id())) {
            return false;
        }
        Instant now = now();
        if (!lockLiveRequest(lease, now, "AND r.email_state = 'SENDING'")) {
            return false;
        }
        switch (outcome) {
            case ACCEPTED -> {
                jdbc.sql("""
                        UPDATE statement_object o SET delete_after = :now + interval '24 hours'
                        FROM statement_request r WHERE r.id = :id AND o.id = r.artifact_id AND o.state = 'STORED'
                        """).param("id", lease.id()).param("now", utc(now)).update();
                live("""
                        UPDATE statement_request r SET status = 'READY', email_state = 'ACCEPTED',
                            ready_at = :now, expires_at = :now + interval '24 hours', terminal_at = :now,
                            purge_after = :now + retention_days * interval '24 hours', lease_token = NULL, lease_until = NULL
                        WHERE
                        """ + LIVE, lease, now).update();
                audit.recordSystemEvent("STATEMENT_READY", "STATEMENT_REQUEST", lease.id().toString());
            }
            case RETRYABLE_REJECTION -> retryOrFail(lease, now);
            case REJECTED -> failed(lease.id(), now, Failure.STATEMENT_GENERATION_FAILED, "REJECTED");
            case AMBIGUOUS -> failed(lease.id(), now, Failure.STATEMENT_GENERATION_FAILED, "AMBIGUOUS");
        }
        return true;
    }

    public boolean finishGenerationFailure(Lease lease, Failure failure, boolean retryable) {
        if (!lockCustomer(lease.id())) {
            return false;
        }
        Instant now = now();
        if (!lockLiveRequest(lease, now, "AND r.email_state = 'WAITING'")) {
            return false;
        }
        if (retryable && failure == Failure.STATEMENT_GENERATION_FAILED) {
            retryOrFail(lease, now);
        } else {
            failed(lease.id(), now, failure, "WAITING");
        }
        return true;
    }

    public int expireGeneration() {
        Instant now = now();
        var candidates = jdbc.sql("""
                SELECT id FROM statement_request r WHERE
                """ + EXHAUSTED + " ORDER BY execution_deadline, id LIMIT 32").param("now", utc(now)).query(UUID.class).list();
        int expired = 0;
        for (UUID id : candidates) {
            if (!lockCustomerIfFree(id)) {
                continue;
            }
            now = now();
            var state = jdbc.sql("SELECT email_state FROM statement_request r WHERE r.id = :id AND "
                            + EXHAUSTED + " FOR UPDATE SKIP LOCKED").param("now", utc(now)).param("id", id)
                    .query(String.class).optional();
            if (state.isPresent()) {
                failed(id, now, Failure.STATEMENT_GENERATION_FAILED,
                        "SENDING".equals(state.orElseThrow()) ? "AMBIGUOUS" : "WAITING");
                expired++;
            }
        }
        return expired;
    }

    private void retryOrFail(Lease lease, Instant now) {
        int retried = live("""
                UPDATE statement_request r SET email_state = 'WAITING', due_at = :now + interval '30 seconds',
                    lease_token = NULL, lease_until = NULL
                WHERE r.attempts < 3 AND r.execution_deadline > :now + interval '30 seconds' AND
                """ + LIVE, lease, now).update();
        abandonUploads(lease.id());
        if (retried == 0) {
            failed(lease.id(), now, Failure.STATEMENT_GENERATION_FAILED, "REJECTED");
        }
    }

    private void failed(UUID id, Instant now, Failure failure, String emailState) {
        jdbc.sql("UPDATE statement_request SET " + FINISH_FAILED + " WHERE id = :id")
                .param("id", id).param("now", utc(now)).param("code", failure.name()).param("emailState", emailState).update();
        abandonUploads(id);
        jdbc.sql("UPDATE statement_object SET delete_after = :now WHERE request_id = :id AND state = 'STORED'")
                .param("id", id).param("now", utc(now)).update();
        audit.recordSystemEvent("STATEMENT_FAILED", "STATEMENT_REQUEST", id.toString());
    }

    private void abandonUploads(UUID id) {
        jdbc.sql("UPDATE statement_object SET state = 'ABANDONED' WHERE request_id = :id AND state = 'INTENT'")
                .param("id", id).update();
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public Optional<Artifact> availableArtifact(UUID customer, UUID request) {
        return jdbc.sql("""
                SELECT o.id, o.format, o.object_key, o.byte_count
                FROM statement_request r JOIN statement_object o ON o.id = r.artifact_id
                WHERE r.customer_id = :customer AND r.id = :id AND r.status = 'READY'
                    AND r.expires_at > :now AND o.state = 'STORED'
                """).param("customer", customer).param("id", request).param("now", utc(now()))
                .query(StatementWorkStore::artifact).optional();
    }

    /** Caller authorizes and locks the requester before enqueueing an opaque operation ID. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> enqueueResend(UUID customer, UUID request, UUID deliveryId) {
        if (jdbc.sql("""
                SELECT id FROM statement_request WHERE id = :id AND customer_id = :customer FOR UPDATE
                """).param("id", request).param("customer", customer).query(UUID.class).optional().isEmpty()) {
            return Optional.empty();
        }
        var now = utc(now());
        var inserted = jdbc.sql("""
                INSERT INTO statement_resend (id, request_id, destination_revision, created_at, send_before, due_at, status)
                SELECT :delivery, r.id, c.notification_email_revision, :now, r.expires_at, :now, 'QUEUED'
                FROM statement_request r JOIN customer c ON r.customer_id = c.id
                JOIN statement_object o ON o.id = r.artifact_id
                WHERE r.id = :id AND r.status = 'READY' AND r.expires_at > :now AND o.state = 'STORED'
                ON CONFLICT DO NOTHING RETURNING id
                """).param("id", request).param("delivery", deliveryId).param("now", now).query(UUID.class).optional();
        return inserted.or(() -> jdbc.sql("""
                SELECT s.id FROM statement_resend s JOIN statement_request r ON r.id = s.request_id
                JOIN statement_object o ON o.id = r.artifact_id
                WHERE s.request_id = :id AND r.status = 'READY' AND r.expires_at > :now AND o.state = 'STORED'
                    AND (s.id = :delivery OR s.status IN ('QUEUED', 'SENDING'))
                ORDER BY (s.id = :delivery) DESC LIMIT 1
                """).param("id", request).param("delivery", deliveryId).param("now", now).query(UUID.class).optional());
    }

    public Optional<Resend> claimResend() {
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT s.id, o.id AS object_id, o.format, o.object_key, o.byte_count
                    FROM statement_resend s JOIN statement_request r ON r.id = s.request_id
                    JOIN statement_object o ON o.id = r.artifact_id
                    WHERE s.status = 'QUEUED' AND s.due_at <= :now AND s.send_before > :now AND s.attempts < 3
                        AND o.state = 'STORED'
                    ORDER BY s.due_at, s.id LIMIT 1 FOR UPDATE OF s SKIP LOCKED
                )
                UPDATE statement_resend s SET status = 'SENDING', attempts = s.attempts + 1, lease_token = gen_random_uuid(),
                    lease_until = least(s.send_before, :now + interval '2 minutes')
                FROM candidate c WHERE s.id = c.id
                RETURNING s.id, s.lease_token, s.lease_until, c.object_id, c.format, c.object_key, c.byte_count
                """).param("now", utc(now())).query((row, index) -> new Resend(
                        new Lease(row.getObject("id", UUID.class), row.getObject("lease_token", UUID.class),
                                instant(row, "lease_until")),
                        new Artifact(row.getObject("object_id", UUID.class), Format.valueOf(row.getString("format")),
                                row.getString("object_key"), row.getInt("byte_count")))).optional();
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public Optional<Destination> resendDestination(Lease lease) {
        return live("""
                SELECT c.email, s.destination_revision
                FROM statement_resend s JOIN statement_request r ON r.id = s.request_id
                JOIN customer c ON c.id = r.customer_id JOIN user_account u ON u.id = c.user_account_id
                WHERE s.status = 'SENDING' AND u.status = 'ACTIVE' AND c.notification_email_revision = s.destination_revision
                    AND s.id = :id AND s.lease_token = :token AND s.lease_until > :now
                """, lease, now()).query((row, index) -> new Destination(row.getString("email"),
                        row.getObject("destination_revision", UUID.class))).optional();
    }

    public boolean finishResend(Lease lease, SendOutcome outcome) {
        return live("""
                UPDATE statement_resend SET status = CASE :outcome
                    WHEN 'ACCEPTED' THEN 'ACCEPTED' WHEN 'AMBIGUOUS' THEN 'AMBIGUOUS'
                    WHEN 'RETRYABLE_REJECTION' THEN CASE WHEN attempts < 3 AND send_before > :now + interval '30 seconds'
                        THEN 'QUEUED' ELSE 'FAILED' END ELSE 'FAILED' END,
                    due_at = :now + interval '30 seconds', lease_token = NULL, lease_until = NULL
                WHERE status = 'SENDING' AND id = :id AND lease_token = :token AND lease_until > :now
                """, lease, now()).param("outcome", outcome.name()).update() == 1;
    }

    public int expireResends() {
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT id FROM statement_resend WHERE (status = 'QUEUED' AND send_before <= :now)
                        OR (status = 'SENDING' AND lease_until <= :now)
                    ORDER BY send_before, id LIMIT 32 FOR UPDATE SKIP LOCKED
                )
                UPDATE statement_resend s SET status = CASE WHEN s.status = 'SENDING' THEN 'AMBIGUOUS' ELSE 'FAILED' END,
                    lease_token = NULL, lease_until = NULL FROM candidate WHERE s.id = candidate.id
                """).param("now", utc(now())).update();
    }

    public Optional<Cleanup> claimObjectCleanup() {
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT o.id FROM statement_object o
                    WHERE o.state IN ('ABANDONED', 'STORED') AND o.delete_after <= :now
                        AND (o.cleanup_until IS NULL OR o.cleanup_until <= :now)
                        AND NOT EXISTS (SELECT 1 FROM statement_resend s WHERE s.request_id = o.request_id
                            AND s.status IN ('QUEUED', 'SENDING'))
                    ORDER BY o.delete_after, o.id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE statement_object o SET cleanup_token = gen_random_uuid(), cleanup_until = :now + interval '1 minute'
                FROM candidate WHERE o.id = candidate.id RETURNING o.id, o.cleanup_token, o.object_key
                """).param("now", utc(now())).query((row, index) -> new Cleanup(row.getObject("id", UUID.class),
                        row.getObject("cleanup_token", UUID.class), row.getString("object_key"))).optional();
    }

    public boolean confirmObjectDeleted(Cleanup cleanup) {
        return jdbc.sql("""
                UPDATE statement_object SET state = 'DELETED', cleanup_token = NULL, cleanup_until = NULL
                WHERE id = :id AND cleanup_token = :token AND cleanup_until > :now
                """).param("id", cleanup.id()).param("token", cleanup.token()).param("now", utc(now())).update() == 1;
    }

    public int purgeMetadata() {
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT r.id FROM statement_request r WHERE r.purge_after <= :now
                        AND NOT EXISTS (SELECT 1 FROM statement_object o WHERE o.request_id = r.id AND o.state <> 'DELETED')
                        AND NOT EXISTS (SELECT 1 FROM statement_resend s WHERE s.request_id = r.id
                            AND s.status IN ('QUEUED', 'SENDING'))
                    ORDER BY r.purge_after, r.id LIMIT 32 FOR UPDATE SKIP LOCKED
                )
                DELETE FROM statement_request r USING candidate WHERE r.id = candidate.id
                """).param("now", utc(now())).update();
    }

    private boolean lockLiveRequest(Lease lease, Instant now, String guard) {
        return live("SELECT r.id FROM statement_request r WHERE " + LIVE + " " + guard + " FOR UPDATE SKIP LOCKED",
                lease, now).query(UUID.class).optional().isPresent();
    }

    private boolean lockCustomer(UUID request) {
        return lockCustomer(request, "");
    }

    private boolean lockCustomerIfFree(UUID request) {
        return lockCustomer(request, " SKIP LOCKED");
    }

    private boolean lockCustomer(UUID request, String lockOption) {
        return jdbc.sql("""
                SELECT c.id FROM customer c JOIN statement_request r ON r.customer_id = c.id
                WHERE r.id = :id FOR UPDATE OF c
                """ + lockOption).param("id", request).query(UUID.class).optional().isPresent();
    }

    private JdbcClient.StatementSpec live(String sql, Lease receipt, Instant now) {
        return jdbc.sql(sql).param("id", receipt.id()).param("token", receipt.token()).param("now", utc(now));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static Artifact artifact(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Artifact(row.getObject("id", UUID.class), Format.valueOf(row.getString("format")),
                row.getString("object_key"), row.getInt("byte_count"));
    }

    public enum SendOutcome { ACCEPTED, RETRYABLE_REJECTION, REJECTED, AMBIGUOUS }
    public record Lease(UUID id, UUID token, Instant until) {}
    public record Artifact(UUID id, Format format, String objectKey, int byteCount) {
        @Override public String toString() { return "StatementArtifact[REDACTED]"; }
    }
    public record Destination(String email, UUID revision) {
        @Override public String toString() { return "StatementDestination[REDACTED]"; }
    }
    public record Resend(Lease lease, Artifact artifact) {}
    public record Cleanup(UUID id, UUID token, String objectKey) {
        @Override public String toString() { return "StatementCleanup[REDACTED]"; }
    }
}
