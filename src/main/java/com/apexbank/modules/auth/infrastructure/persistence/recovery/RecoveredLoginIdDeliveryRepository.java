package com.apexbank.modules.auth.infrastructure.persistence.recovery;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class RecoveredLoginIdDeliveryRepository {
    private final JdbcClient jdbc;

    public void insert(UUID challengeId, UUID owner, long revision, Instant createdAt, Instant expiresAt) {
        jdbc.sql("""
                INSERT INTO recovered_login_id_delivery
                    (challenge_id, user_account_id, auth_revision, created_at, expires_at, next_attempt_at)
                VALUES (:challenge, :owner, :revision, :created, :expires, :created)
                """).param("challenge", challengeId).param("owner", owner).param("revision", revision)
                .param("created", utc(createdAt)).param("expires", utc(expiresAt)).update();
    }

    public Optional<Claim> claim(Instant now, Instant leaseDeadline, boolean customer, boolean employee) {
        UUID lease = UUID.randomUUID();
        return jdbc.sql("""
                WITH ready AS (
                    SELECT d.challenge_id, c.purpose FROM recovered_login_id_delivery d
                    JOIN otp_challenge c ON c.id = d.challenge_id
                    WHERE d.completed_at IS NULL AND NOT d.submission_started AND d.attempt_count < 3
                      AND d.next_attempt_at <= :now AND d.expires_at > :now
                      AND ((:customer AND c.purpose = 'FORGOT_USER_ID')
                        OR (:employee AND c.purpose = 'EMPLOYEE_FORGOT_USER_ID'))
                    ORDER BY d.next_attempt_at, d.challenge_id
                    LIMIT 1 FOR UPDATE OF d SKIP LOCKED
                )
                UPDATE recovered_login_id_delivery AS delivery
                SET lease_token = :lease, next_attempt_at = :leaseDeadline,
                    attempt_count = delivery.attempt_count + 1
                FROM ready WHERE delivery.challenge_id = ready.challenge_id
                RETURNING delivery.challenge_id, delivery.user_account_id, delivery.auth_revision,
                          delivery.attempt_count, delivery.expires_at, ready.purpose
                """).param("now", utc(now)).param("lease", lease).param("leaseDeadline", utc(leaseDeadline))
                .param("customer", customer).param("employee", employee)
                .query((rs, row) -> new Claim(rs.getObject("challenge_id", UUID.class),
                        rs.getObject("user_account_id", UUID.class), rs.getLong("auth_revision"),
                        lease, rs.getInt("attempt_count"), rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                        "EMPLOYEE_FORGOT_USER_ID".equals(rs.getString("purpose")))).optional();
    }

    public boolean matchesEmployeeChallenge(Claim claim, UUID employeeId, String role, String destination, Instant now) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM otp_challenge
                    WHERE id = :challenge AND purpose = 'EMPLOYEE_FORGOT_USER_ID'
                      AND status = 'CONSUMED' AND user_account_id = :owner AND expires_at > :now
                      AND target_email = :destination AND context_payload->>'employeeId' = :employee
                      AND context_payload->>'role' = :role AND context_payload->>'authRevision' = :revision)
                """).param("challenge", claim.challengeId()).param("owner", claim.ownerId()).param("now", utc(now))
                .param("destination", destination).param("employee", employeeId.toString())
                .param("role", role).param("revision", Long.toString(claim.revision())).query(Boolean.class).single();
    }

    public boolean beginSubmission(Claim claim, Instant now) {
        return jdbc.sql("""
                UPDATE recovered_login_id_delivery d SET submission_started = true
                FROM otp_challenge c
                WHERE d.challenge_id = :challenge AND d.lease_token = :lease AND NOT d.submission_started
                    AND d.expires_at > :now AND d.next_attempt_at > :now AND c.id = d.challenge_id
                    AND c.status = 'CONSUMED' AND c.user_account_id = d.user_account_id AND c.expires_at > :now
                """).param("challenge", claim.challengeId()).param("lease", claim.lease())
                .param("now", utc(now)).update() == 1;
    }

    public void retireUnconfirmed(Instant now, boolean customer, boolean employee, int limit) {
        jdbc.sql("""
                WITH elapsed AS (
                    SELECT d.challenge_id FROM recovered_login_id_delivery d
                    JOIN otp_challenge c ON c.id=d.challenge_id
                    WHERE d.submission_started AND d.completed_at IS NULL AND d.next_attempt_at <= :now
                      AND ((:customer AND c.purpose='FORGOT_USER_ID')
                        OR (:employee AND c.purpose='EMPLOYEE_FORGOT_USER_ID'))
                    ORDER BY d.next_attempt_at, d.challenge_id LIMIT :limit FOR UPDATE OF d SKIP LOCKED
                )
                UPDATE recovered_login_id_delivery d SET completed_at=:now, lease_token=NULL,
                    submission_started=false, acceptance_uncertain=true
                FROM elapsed WHERE d.challenge_id=elapsed.challenge_id
                """).param("now", utc(now)).param("customer", customer).param("employee", employee)
                .param("limit", limit).update();
    }

    public boolean finish(Claim claim, Instant now, Instant retryAt, boolean uncertain) {
        if (retryAt != null && retryAt.isBefore(claim.expiresAt()) && claim.attempt() < 3) {
            return jdbc.sql("""
                    UPDATE recovered_login_id_delivery SET lease_token=NULL, next_attempt_at=:retry, submission_started=false
                    WHERE challenge_id=:challenge AND lease_token=:lease
                    """).param("retry", utc(retryAt)).param("challenge", claim.challengeId())
                    .param("lease", claim.lease()).update() == 1;
        }
        return jdbc.sql("""
                UPDATE recovered_login_id_delivery SET lease_token=NULL, completed_at=:now,
                    submission_started=false, acceptance_uncertain=:uncertain
                WHERE challenge_id=:challenge AND lease_token=:lease
                """).param("challenge", claim.challengeId()).param("lease", claim.lease())
                .param("now", utc(now)).param("uncertain", uncertain).update() == 1;
    }

    public int deleteExpiredBatch(Instant cutoff, int batchSize) {
        return jdbc.sql("""
                WITH expired AS (
                    SELECT challenge_id FROM recovered_login_id_delivery
                    WHERE expires_at <= :cutoff
                    ORDER BY expires_at, challenge_id
                    LIMIT :batchSize FOR UPDATE SKIP LOCKED
                )
                DELETE FROM recovered_login_id_delivery AS delivery USING expired
                WHERE delivery.challenge_id = expired.challenge_id AND delivery.expires_at <= :cutoff
                """).param("cutoff", utc(cutoff)).param("batchSize", batchSize).update();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    public record Claim(UUID challengeId, UUID ownerId, long revision, UUID lease, int attempt, Instant expiresAt,
                        boolean employee) {
        @Override public String toString() { return "RecoveryDeliveryClaim[REDACTED]"; }
    }
}
