package com.apexbank.modules.auth.infrastructure.persistence.identity;

import com.apexbank.modules.auth.infrastructure.security.invitation.EmployeeInvitationSecrets.Binding;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class EmployeeInvitationStore {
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
}
