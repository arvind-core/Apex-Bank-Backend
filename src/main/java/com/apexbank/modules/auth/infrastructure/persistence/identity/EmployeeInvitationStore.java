package com.apexbank.modules.auth.infrastructure.persistence.identity;

import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.security.invitation.EmployeeInvitationSecrets.Binding;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class EmployeeInvitationStore {
    private static final RowMapper<Invitation> INVITATION = (row, ignored) -> new Invitation(
            new Binding(row.getObject("reference", UUID.class), row.getObject("pending_id", UUID.class),
                    row.getObject("employee_id", UUID.class), row.getObject("user_account_id", UUID.class),
                    UserRole.valueOf(row.getString("employee_role")),
                    row.getString("email"), row.getLong("auth_revision"), row.getLong("generation")),
            row.getString("secret_digest"), row.getObject("expires_at", OffsetDateTime.class).toInstant());
    private final JdbcClient jdbc;

    EmployeeInvitationStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void insert(Binding binding, String digest, Instant issuedAt, Instant expiresAt) {
        jdbc.sql("""
                INSERT INTO employee_invitation (reference, pending_id, employee_id, user_account_id, employee_role,
                    email, auth_revision, generation, secret_digest, issued_at, expires_at)
                VALUES (:reference, :pending, :employee, :account, :role, :email, :revision, :generation,
                    :digest, :issuedAt, :expiresAt)
                """).param("reference", binding.reference()).param("pending", binding.pendingId())
                .param("employee", binding.employeeId()).param("account", binding.accountId())
                .param("role", binding.role().name()).param("email", binding.email()).param("revision", binding.revision())
                .param("generation", binding.generation()).param("digest", digest)
                .param("issuedAt", OffsetDateTime.ofInstant(issuedAt, ZoneOffset.UTC))
                .param("expiresAt", OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC)).update();
    }
    public Optional<Invitation> findOpen(UUID reference) {
        return jdbc.sql("""
                SELECT * FROM employee_invitation
                WHERE reference = :reference AND consumed_at IS NULL AND revoked_at IS NULL
                """).param("reference", reference).query(INVITATION).optional();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Invitation> lockOpen(UUID reference) {
        return jdbc.sql("""
                SELECT * FROM employee_invitation
                WHERE reference = :reference AND consumed_at IS NULL AND revoked_at IS NULL FOR UPDATE
                """).param("reference", reference).query(INVITATION).optional();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean consume(UUID reference, Instant now) {
        return jdbc.sql("""
                UPDATE employee_invitation SET consumed_at = :now
                WHERE reference = :reference AND consumed_at IS NULL AND revoked_at IS NULL AND expires_at > :now
                """).param("reference", reference).param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .update() == 1;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void revokeOpen(UUID employeeId, Instant now) {
        jdbc.sql("""
                UPDATE employee_invitation SET revoked_at = GREATEST(:now, issued_at)
                WHERE employee_id = :employee AND consumed_at IS NULL AND revoked_at IS NULL
                """).param("employee", employeeId).param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC)).update();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public int deleteExpiredBatch(Instant cutoff, int batchSize) {
        return jdbc.sql("""
                WITH expired AS (
                    SELECT reference FROM employee_invitation WHERE expires_at <= :cutoff
                    ORDER BY expires_at, reference LIMIT :limit FOR UPDATE SKIP LOCKED
                )
                DELETE FROM employee_invitation invitation USING expired
                WHERE invitation.reference = expired.reference
                """).param("cutoff", OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC))
                .param("limit", batchSize).update();
    }

    public record Invitation(Binding binding, String digest, Instant expiresAt) {
        @Override public String toString() { return "EmployeeInvitation[REDACTED]"; }
    }
}
