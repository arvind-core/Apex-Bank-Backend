package com.apexbank.modules.account.infrastructure.persistence;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
@Transactional(
        propagation = Propagation.REQUIRES_NEW,
        timeout = 15
)
public class ScheduledPaymentSyncStore {

    private final JdbcClient jdbc;

    public enum DesiredState {
        PRESENT,
        ABSENT
    }

    public record Claim(
            UUID paymentId,
            Instant scheduledAt,
            Instant executionDeadline,
            DesiredState desiredState,
            long revision,
            int attemptCount,
            UUID leaseToken,
            Instant leaseUntil
    ) {
    }

    public Optional<Claim> claimNext(DesiredState desiredState) {
        return claim(null, desiredState);
    }

    public Optional<Claim> claimPayment(UUID paymentId) {
        return claim(paymentId, null);
    }

    private Optional<Claim> claim(UUID paymentId, DesiredState desiredState) {
        configureTimeouts();
        UUID token = UUID.randomUUID();

        return jdbc.sql("""
                WITH candidate AS (
                    SELECT scheduled_payment_id
                    FROM scheduled_payment_sync
                    WHERE (
                        CAST(:paymentId AS UUID) IS NULL
                        OR scheduled_payment_id = CAST(:paymentId AS UUID)
                    )
                    AND (CAST(:state AS VARCHAR) IS NULL OR desired_state = :state)
                    AND (
                        synchronized_at IS NULL
                        OR (
                            desired_state = 'ABSENT'
                            AND synchronized_at <
                                execution_deadline + INTERVAL '15 minutes'
                            AND execution_deadline <=
                                statement_timestamp() - INTERVAL '15 minutes'
                        )
                    )
                    AND next_attempt_at <= statement_timestamp()
                    AND (
                        lease_until IS NULL
                        OR lease_until <= statement_timestamp()
                    )
                    AND (
                        desired_state = 'ABSENT'
                        OR scheduled_at > statement_timestamp()
                    )
                    ORDER BY
                        next_attempt_at,
                        scheduled_payment_id
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE scheduled_payment_sync s
                SET lease_token = :token,
                    lease_until =
                        clock_timestamp() + INTERVAL '90 seconds',
                    attempt_count =
                        LEAST(s.attempt_count, 999999) + 1,
                    updated_at = clock_timestamp()
                FROM candidate c
                WHERE s.scheduled_payment_id =
                      c.scheduled_payment_id
                RETURNING
                    s.scheduled_payment_id,
                    s.scheduled_at,
                    s.execution_deadline,
                    s.desired_state,
                    s.revision,
                    s.attempt_count,
                    s.lease_token,
                    s.lease_until
                """)
                .param("token", token)
                .param("paymentId", paymentId)
                .param("state", desiredState == null ? null : desiredState.name(), Types.VARCHAR)
                .query((row, index) -> new Claim(
                        row.getObject(
                                "scheduled_payment_id", UUID.class),
                        row.getObject(
                                "scheduled_at",
                                OffsetDateTime.class).toInstant(),
                        row.getObject(
                                "execution_deadline",
                                OffsetDateTime.class).toInstant(),
                        DesiredState.valueOf(
                                row.getString("desired_state")),
                        row.getLong("revision"),
                        row.getInt("attempt_count"),
                        row.getObject("lease_token", UUID.class),
                        row.getObject(
                                "lease_until",
                                OffsetDateTime.class).toInstant()
                ))
                .optional();
    }

    public boolean markSynchronized(Claim claim) {
        configureTimeouts();
        return jdbc.sql("""
                UPDATE scheduled_payment_sync
                SET synchronized_at = CASE
                        WHEN desired_state = 'ABSENT'
                            AND lease_until - INTERVAL '90 seconds' < execution_deadline + INTERVAL '15 minutes'
                        THEN LEAST(clock_timestamp(), execution_deadline + INTERVAL '15 minutes' - INTERVAL '1 microsecond')
                        ELSE clock_timestamp()
                    END,
                    lease_token = NULL,
                    lease_until = NULL,
                    last_error_code = NULL,
                    updated_at = clock_timestamp()
                WHERE scheduled_payment_id = :id
                  AND revision = :revision
                  AND lease_token = :token
                  AND lease_until > clock_timestamp()
                """)
                .param("id", claim.paymentId())
                .param("revision", claim.revision())
                .param("token", claim.leaseToken())
                .update() == 1;
    }

    public boolean markFailed(
            Claim claim,
            String errorCode,
            int retryDelaySeconds
    ) {
        configureTimeouts();
        if (errorCode == null
                || !errorCode.matches("[A-Z0-9_]{1,64}")) {
            throw new IllegalArgumentException(
                    "Invalid synchronization error code");
        }

        if (retryDelaySeconds < 1 || retryDelaySeconds > 300) {
            throw new IllegalArgumentException(
                    "Invalid synchronization retry delay");
        }

        return jdbc.sql("""
                UPDATE scheduled_payment_sync
                SET synchronized_at = NULL,
                    lease_token = NULL,
                    lease_until = NULL,
                    last_error_code = :error,
                    next_attempt_at = clock_timestamp()
                        + (:delay * INTERVAL '1 second'),
                    updated_at = clock_timestamp()
                WHERE scheduled_payment_id = :id
                  AND revision = :revision
                  AND lease_token = :token
                  AND lease_until > clock_timestamp()
                """)
                .param("id", claim.paymentId())
                .param("revision", claim.revision())
                .param("token", claim.leaseToken())
                .param("error", errorCode)
                .param("delay", retryDelaySeconds)
                .update() == 1;
    }

    public void release(Claim claim) {
        configureTimeouts();
        jdbc.sql("""
                UPDATE scheduled_payment_sync
                SET lease_token = NULL,
                    lease_until = NULL,
                    updated_at = clock_timestamp()
                WHERE scheduled_payment_id = :id
                  AND lease_token = :token
                """)
                .param("id", claim.paymentId())
                .param("token", claim.leaseToken())
                .update();
    }

    public void requeueAbsence(UUID paymentId) {
        configureTimeouts();
        jdbc.sql("""
                UPDATE scheduled_payment_sync
                SET revision = revision + 1,
                    attempt_count = 0,
                    synchronized_at = NULL,
                    last_error_code = NULL,
                    next_attempt_at = clock_timestamp(),
                    updated_at = clock_timestamp()
                WHERE scheduled_payment_id = :id
                  AND desired_state = 'ABSENT'
                """)
                .param("id", paymentId)
                .update();
    }

    public boolean canSynchronize(Claim claim) {
        configureTimeouts();
        return jdbc.sql("""
            SELECT EXISTS (
                SELECT 1
                FROM scheduled_payment_sync
                WHERE scheduled_payment_id = :id
                  AND revision = :revision
                  AND lease_token = :token
                  AND lease_until >
                      clock_timestamp() + INTERVAL '25 seconds'
                  AND (
                      desired_state = 'ABSENT'
                      OR scheduled_at > clock_timestamp()
                  )
            )
            """)
                .param("id", claim.paymentId())
                .param("revision", claim.revision())
                .param("token", claim.leaseToken())
                .query(Boolean.class)
                .single();
    }

    public int removeSynchronizedBatch() {
        configureTimeouts();

        return jdbc.sql("""
            WITH removable AS (
                SELECT scheduled_payment_id
                FROM scheduled_payment_sync
                WHERE desired_state = 'ABSENT'
                  AND lease_token IS NULL
                  AND synchronized_at >=
                      execution_deadline + INTERVAL '15 minutes'
                  AND synchronized_at <
                      statement_timestamp() - INTERVAL '7 days'
                ORDER BY synchronized_at, scheduled_payment_id
                LIMIT 100
                FOR UPDATE SKIP LOCKED
            )
            DELETE FROM scheduled_payment_sync s
            USING removable r
            WHERE s.scheduled_payment_id =
                  r.scheduled_payment_id
            """).update();
    }

    public void deferRecovery(UUID paymentId) {
        configureTimeouts();
        jdbc.sql("""
                UPDATE scheduled_payment_sync
                SET execution_retry_at = clock_timestamp() + INTERVAL '1 minute'
                WHERE scheduled_payment_id = :id AND desired_state = 'PRESENT'
                """).param("id", paymentId).update();
    }

    private void configureTimeouts() {
        jdbc.sql("SET LOCAL lock_timeout = '3s'").update();
        jdbc.sql("SET LOCAL statement_timeout = '10s'").update();
    }
}
