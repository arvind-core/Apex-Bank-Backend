package com.apexbank.modules.statement.infrastructure;

import static com.apexbank.modules.statement.domain.StatementTiming.DELIVERY_BUDGET_MILLIS;
import static com.apexbank.modules.statement.domain.StatementTiming.RESEND_ADMISSION_MILLIS;
import static com.apexbank.modules.statement.infrastructure.StatementRequestStore.instant;
import static com.apexbank.modules.statement.infrastructure.StatementRequestStore.utc;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.statement.application.Statements;
import com.apexbank.modules.statement.domain.StatementChecksum;
import com.apexbank.modules.statement.domain.StatementObject;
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
            AND (r.execution_deadline <= :now OR (r.artifact_id IS NULL AND r.attempts = 3)
                OR r.delivery_attempts = 3 OR r.email_state = 'SENDING')
            """;

    private static final String OBJECT_FIELDS = """
            o.id AS object_id, o.request_id, o.format, o.object_key, o.expected_size, o.storage_account, o.storage_bucket,
            o.content_sha256
            """;
    private static final String ELIGIBLE = """
            u.status = 'ACTIVE' AND u.role = 'CUSTOMER'
                AND NOT EXISTS (SELECT 1 FROM employee e WHERE e.user_account_id = u.id)
                AND EXISTS (SELECT 1 FROM statement_request_account a WHERE a.statement_request_id = r.id
                    AND a.customer_id = c.id)
            """;
    private static final String RETRY_DELAY = "make_interval(mins => CASE WHEN %s = 1 THEN 1 ELSE 5 END)";

    private final JdbcClient jdbc;
    private final Clock clock;
    private final AuditRecorder audit;

    public Optional<Lease> claimGeneration() {
        return claimRequestWork(false);
    }

    public Optional<Lease> claimInitialDelivery() {
        return claimRequestWork(true);
    }

    private Optional<Lease> claimRequestWork(boolean delivery) {
        String phase = delivery ? "artifact_id IS NOT NULL AND delivery_attempts < 3" : "artifact_id IS NULL AND attempts < 3";
        String counter = delivery ? "delivery_attempts" : "attempts";
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT id FROM statement_request
                    WHERE status IN ('REQUESTED', 'PROCESSING') AND email_state = 'WAITING'
                        AND due_at <= :now AND execution_deadline > :now AND %s
                        AND (lease_until IS NULL OR lease_until <= :now)
                    ORDER BY due_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE statement_request r SET status = 'PROCESSING', %s = r.%s + 1,
                    lease_token = gen_random_uuid(), lease_until = least(r.execution_deadline, :now + interval '2 minutes')
                FROM candidate WHERE r.id = candidate.id
                RETURNING r.id, r.lease_token, r.lease_until
                """.formatted(phase, counter, counter)).param("now", utc(now())).query(StatementWorkStore::lease).optional();
    }

    public Optional<StatementObject> startUpload(Lease lease, StatementObject.Destination destination, int size,
                                                 StatementChecksum checksum) {
        Instant now = now();
        if (!lockLiveRequest(lease, now, "AND r.artifact_id IS NULL AND r.email_state = 'WAITING'")) {
            return Optional.empty();
        }
        return live("""
                INSERT INTO statement_object AS o (id, request_id, format, upload_token, created_at, state, delete_after,
                    storage_account, storage_bucket, expected_size, content_sha256)
                SELECT gen_random_uuid(), r.id, r.format, r.lease_token, :now, 'INTENT', r.lease_until + interval '2 minutes',
                    :account, :bucket, :size, :checksum
                FROM statement_request r WHERE NOT EXISTS (
                    SELECT 1 FROM statement_object prior WHERE prior.request_id = r.id AND prior.state = 'INTENT')
                    AND
                """ + LIVE + " ON CONFLICT (request_id, upload_token) DO NOTHING RETURNING " + OBJECT_FIELDS, lease, now)
                .param("account", destination.account()).param("bucket", destination.bucket()).param("size", size)
                .param("checksum", checksum.bytes())
                .query(StatementWorkStore::artifact).optional();
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public Optional<StatementObject> pendingUpload(Lease lease) {
        return live("SELECT " + OBJECT_FIELDS + """
                 FROM statement_object o JOIN statement_request r ON r.id = o.request_id
                WHERE o.state = 'INTENT' AND
                """ + LIVE + " ORDER BY o.created_at DESC, o.id LIMIT 1", lease, now()).query(StatementWorkStore::artifact).optional();
    }

    public boolean retireUpload(Lease lease, UUID objectId) {
        Instant now = now();
        return lockLiveRequest(lease, now, "AND r.artifact_id IS NULL AND r.email_state = 'WAITING'")
                && jdbc.sql("""
                        UPDATE statement_object SET state = 'ABANDONED'
                        WHERE id = :object AND request_id = :id AND state = 'INTENT'
                        """).param("object", objectId).param("id", lease.id()).update() == 1;
    }

    public boolean confirmUpload(Lease lease, UUID objectId) {
        Instant now = now();
        if (!lockLiveRequest(lease, now, "AND r.artifact_id IS NULL AND r.email_state = 'WAITING'")) {
            return false;
        }
        boolean stored = jdbc.sql("""
                UPDATE statement_object SET state = 'STORED', byte_count = expected_size, delete_after = NULL
                WHERE id = :object AND request_id = :id AND state = 'INTENT' AND content_sha256 IS NOT NULL
                """).param("object", objectId).param("id", lease.id()).update() == 1;
        if (stored) {
            live("""
                    UPDATE statement_request r SET artifact_id = :object, lease_token = NULL, lease_until = NULL, due_at = :now
                    WHERE
                    """ + LIVE, lease, now).param("object", objectId).update();
            abandonUploads(lease.id());
        }
        return stored;
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public Optional<StatementObject> storedForDelivery(Lease lease) {
        return live("SELECT " + OBJECT_FIELDS + """
                 FROM statement_request r JOIN statement_object o ON o.id = r.artifact_id
                WHERE o.state = 'STORED' AND
                """ + LIVE, lease, now()).query(StatementWorkStore::artifact).optional();
    }

    public Optional<Destination> startInitialSend(Lease lease) {
        if (!lockDeliveryOwner(lease.id())) {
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
                WHERE r.destination_revision = c.notification_email_revision AND
                """ + ELIGIBLE + " AND " + LIVE, lease, now).query((row, index) -> new Destination(row.getString("email"),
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
            case RETRYABLE_REJECTION -> retryOrFail(lease, now, true);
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
            retryOrFail(lease, now, false);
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

    public boolean finishDeliveryPreflightFailure(Lease lease, boolean retryable) {
        if (!lockCustomer(lease.id())) {
            return false;
        }
        Instant now = now();
        if (!lockLiveRequest(lease, now, "AND r.email_state = 'WAITING' AND r.artifact_id IS NOT NULL")) {
            return false;
        }
        if (retryable) {
            retryOrFail(lease, now, true);
        } else {
            failed(lease.id(), now, Failure.STATEMENT_GENERATION_FAILED, "REJECTED");
        }
        return true;
    }

    private void retryOrFail(Lease lease, Instant now, boolean delivery) {
        String attempts = delivery ? "delivery_attempts" : "attempts";
        String delay = RETRY_DELAY.formatted(attempts);
        int retried = live("""
                UPDATE statement_request r SET email_state = 'WAITING', due_at = :now + %s,
                    lease_token = NULL, lease_until = NULL
                WHERE r.%s < 3 AND r.execution_deadline > :now + %s AND
                """.formatted(delay, attempts, delay) + LIVE, lease, now).update();
        if (retried == 0) {
            failed(lease.id(), now, Failure.STATEMENT_GENERATION_FAILED, delivery ? "REJECTED" : "WAITING");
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

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public Optional<StatementObject> availableArtifact(UUID customer, UUID request, Instant now) {
        return jdbc.sql("SELECT " + OBJECT_FIELDS + """
                 FROM statement_request r JOIN statement_object o ON o.id = r.artifact_id
                WHERE r.customer_id = :customer AND r.id = :id AND r.status = 'READY'
                    AND r.expires_at > :now AND o.state = 'STORED'
                """).param("customer", customer).param("id", request).param("now", utc(now))
                .query(StatementWorkStore::artifact).optional();
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public Optional<ReadyCache> readyCache(UUID request) {
        return jdbc.sql("SELECT " + OBJECT_FIELDS + """
                , r.customer_id, r.expires_at
                FROM statement_request r JOIN statement_object o ON o.id = r.artifact_id
                WHERE r.id = :id AND r.status = 'READY' AND r.expires_at > :now AND o.state = 'STORED'
                """).param("id", request).param("now", utc(now())).query((row, index) ->
                        new ReadyCache(row.getObject("customer_id", UUID.class), artifact(row, index),
                                instant(row, "expires_at"))).optional();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void lockResendRequest(UUID customer, UUID request) {
        jdbc.sql("SELECT id FROM statement_request WHERE id = :id AND customer_id = :customer FOR UPDATE")
                .param("id", request).param("customer", customer).query(UUID.class).optional()
                .orElseThrow(Statements::notFound);
    }

    /** The caller holds the customer and request locks and rechecks the verified artifact before enqueueing. */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID enqueueResend(ReadyCache current, UUID deliveryId, Instant now) {
        UUID request = current.object().requestId();
        var latest = jdbc.sql("""
                SELECT id, created_at, status FROM statement_resend WHERE request_id = :id
                ORDER BY (id = :delivery) DESC, (status IN ('QUEUED', 'SENDING')) DESC, created_at DESC, id DESC LIMIT 1
                """).param("id", request).param("delivery", deliveryId).query((row, index) -> new ResendStatus(
                        row.getObject("id", UUID.class), instant(row, "created_at"), row.getString("status"))).optional();
        if (latest.isPresent()) {
            var previous = latest.orElseThrow();
            if (previous.id().equals(deliveryId) || "QUEUED".equals(previous.status()) || "SENDING".equals(previous.status())) {
                return previous.id();
            }
        }
        if (!current.expiresAt().isAfter(now.plusMillis(RESEND_ADMISSION_MILLIS))) {
            throw Statements.resendWindowClosed();
        }
        if (latest.isPresent()) {
            Instant next = latest.orElseThrow().createdAt().plusSeconds(60);
            if (now.isBefore(next)) {
                throw Statements.resendLimited(next, now);
            }
        }
        return jdbc.sql("""
                INSERT INTO statement_resend (id, request_id, artifact_id, destination_revision, created_at, send_before, due_at, status)
                SELECT :delivery, r.id, o.id, c.notification_email_revision, :now, r.expires_at, :now, 'QUEUED'
                FROM statement_request r JOIN customer c ON r.customer_id = c.id
                JOIN statement_object o ON o.id = r.artifact_id
                WHERE r.id = :id AND r.status = 'READY' AND r.expires_at > :now AND o.state = 'STORED' AND o.id = :object
                RETURNING id
                """).param("id", request).param("delivery", deliveryId).param("now", utc(now))
                .param("object", current.object().id())
                .query(UUID.class).optional().orElseThrow(Statements::fileExpired);
    }

    public Optional<Resend> claimResend() {
        Instant now = now();
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT s.id AS resend_id, %s
                    FROM statement_resend s JOIN statement_object o ON o.id = s.artifact_id
                    WHERE s.status = 'QUEUED' AND s.due_at <= :now AND s.send_before > :budget_deadline AND s.attempts < 3
                        AND o.state = 'STORED'
                    ORDER BY s.due_at, s.id LIMIT 1 FOR UPDATE OF s SKIP LOCKED
                )
                UPDATE statement_resend s SET status = 'SENDING', attempts = s.attempts + 1, lease_token = gen_random_uuid(),
                    lease_until = least(s.send_before, :now + interval '2 minutes')
                FROM candidate c WHERE s.id = c.resend_id
                RETURNING s.id, s.lease_token, s.lease_until, c.*
                """.formatted(OBJECT_FIELDS)).param("now", utc(now))
                .param("budget_deadline", utc(now.plusMillis(DELIVERY_BUDGET_MILLIS))).query((row, index) ->
                        new Resend(lease(row, index), artifact(row, index))).optional();
    }

    public Optional<Destination> startResendSend(Lease lease) {
        var request = jdbc.sql("SELECT request_id FROM statement_resend WHERE id = :id")
                .param("id", lease.id()).query(UUID.class).optional();
        if (request.isEmpty() || !lockDeliveryOwner(request.orElseThrow())) {
            return Optional.empty();
        }
        Instant now = now();
        var destination = live("""
                UPDATE statement_resend s SET submission_started = TRUE
                FROM statement_request r JOIN customer c ON c.id = r.customer_id
                JOIN user_account u ON u.id = c.user_account_id
                WHERE s.request_id = r.id AND s.status = 'SENDING' AND NOT s.submission_started
                    AND c.notification_email_revision = s.destination_revision AND
                """ + ELIGIBLE + """
                    AND s.id = :id AND s.lease_token = :token AND s.lease_until > :now
                RETURNING c.email, s.destination_revision
                """, lease, now).query((row, index) -> new Destination(row.getString("email"),
                        row.getObject("destination_revision", UUID.class))).optional();
        if (destination.isEmpty()) {
            finishResend(lease, SendOutcome.REJECTED, now, false);
        }
        return destination;
    }

    public boolean finishResend(Lease lease, SendOutcome outcome) {
        return finishResend(lease, outcome, now(), true);
    }

    public boolean finishResendPreflightFailure(Lease lease, boolean retryable) {
        return finishResend(lease, retryable ? SendOutcome.RETRYABLE_REJECTION : SendOutcome.REJECTED, now(), false);
    }

    private boolean finishResend(Lease lease, SendOutcome outcome, Instant now, boolean submitted) {
        String delay = RETRY_DELAY.formatted("attempts");
        return live("""
                UPDATE statement_resend SET status = CASE :outcome
                    WHEN 'ACCEPTED' THEN 'ACCEPTED' WHEN 'AMBIGUOUS' THEN 'AMBIGUOUS'
                    WHEN 'RETRYABLE_REJECTION' THEN CASE WHEN attempts < 3 AND send_before > :budget_deadline + %s
                        THEN 'QUEUED' ELSE 'FAILED' END ELSE 'FAILED' END,
                    due_at = :now + %s, lease_token = NULL, lease_until = NULL, submission_started = FALSE
                WHERE status = 'SENDING' AND id = :id AND lease_token = :token AND lease_until > :now
                    AND submission_started = :submitted
                """.formatted(delay, delay), lease, now).param("outcome", outcome.name()).param("submitted", submitted)
                .param("budget_deadline", utc(now.plusMillis(DELIVERY_BUDGET_MILLIS))).update() == 1;
    }

    public int expireResends() {
        Instant now = now();
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT id FROM statement_resend WHERE status IN ('QUEUED', 'SENDING')
                        AND (coalesce(lease_until, send_before) <= :now
                            OR (status = 'QUEUED' AND (
                                send_before <= :budget_deadline
                                OR send_before <= due_at + :budget_millis * interval '1 millisecond')))
                    ORDER BY coalesce(lease_until, send_before), id LIMIT 32 FOR UPDATE SKIP LOCKED
                )
                UPDATE statement_resend s SET status = CASE WHEN s.submission_started THEN 'AMBIGUOUS'
                        WHEN s.status = 'SENDING' AND s.send_before > :budget_deadline AND s.attempts < 3 THEN 'QUEUED'
                        ELSE 'FAILED' END,
                    lease_token = NULL, lease_until = NULL, submission_started = FALSE
                FROM candidate WHERE s.id = candidate.id
                """).param("now", utc(now)).param("budget_deadline", utc(now.plusMillis(DELIVERY_BUDGET_MILLIS)))
                .param("budget_millis", DELIVERY_BUDGET_MILLIS).update();
    }

    public Optional<Cleanup> claimObjectCleanup() {
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT o.id FROM statement_object o
                    WHERE o.state IN ('ABANDONED', 'STORED') AND o.delete_after <= :now
                        AND (o.cleanup_until IS NULL OR o.cleanup_until <= :now)
                        AND NOT EXISTS (SELECT 1 FROM statement_resend s WHERE s.artifact_id = o.id
                            AND s.status IN ('QUEUED', 'SENDING'))
                    ORDER BY o.delete_after, o.id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE statement_object o SET cleanup_token = gen_random_uuid(), cleanup_until = :now + interval '1 minute'
                FROM candidate WHERE o.id = candidate.id RETURNING o.cleanup_token,
                """ + OBJECT_FIELDS).param("now", utc(now())).query((row, index) ->
                        new Cleanup(artifact(row, index), row.getObject("cleanup_token", UUID.class))).optional();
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

    private boolean lockDeliveryOwner(UUID request) {
        return jdbc.sql("""
                SELECT u.id FROM user_account u JOIN customer c ON c.user_account_id = u.id
                JOIN statement_request r ON r.customer_id = c.id
                WHERE r.id = :id FOR UPDATE OF u
                """).param("id", request).query(UUID.class).optional().isPresent() && lockCustomer(request);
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

    private static StatementObject artifact(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new StatementObject(row.getObject("object_id", UUID.class), row.getObject("request_id", UUID.class),
                Format.valueOf(row.getString("format")), row.getString("object_key"), row.getInt("expected_size"),
                new StatementObject.Destination(row.getString("storage_account"), row.getString("storage_bucket")),
                StatementChecksum.read(row.getBytes("content_sha256")).orElse(null));
    }

    private static Lease lease(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Lease(row.getObject("id", UUID.class), row.getObject("lease_token", UUID.class), instant(row, "lease_until"));
    }

    private record ResendStatus(UUID id, Instant createdAt, String status) {}
    public record ReadyCache(UUID customerId, StatementObject object, Instant expiresAt) {}

    public enum SendOutcome { ACCEPTED, RETRYABLE_REJECTION, REJECTED, AMBIGUOUS }
    public record Lease(UUID id, UUID token, Instant until) {}
    public record Destination(String email, UUID revision) {
        @Override public String toString() { return "StatementDestination[REDACTED]"; }
    }
    public record Resend(Lease lease, StatementObject artifact) {}
    public record Cleanup(StatementObject artifact, UUID token) {
        public UUID id() { return artifact.id(); }
    }
}
