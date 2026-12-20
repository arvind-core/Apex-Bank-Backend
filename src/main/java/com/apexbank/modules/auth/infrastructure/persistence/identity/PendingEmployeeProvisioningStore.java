package com.apexbank.modules.auth.infrastructure.persistence.identity;

import com.apexbank.modules.auth.domain.identity.UserRole;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class PendingEmployeeProvisioningStore {
    private final JdbcClient jdbc;

    PendingEmployeeProvisioningStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID create(UUID employeeId) {
        return create(employeeId, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID createReenrollment(UUID employeeId, UUID generation) {
        return create(employeeId, java.util.Objects.requireNonNull(generation));
    }

    private UUID create(UUID employeeId, UUID reenrollmentGeneration) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO pending_employee_provisioning (id, employee_id, generation, reenrollment_generation)
                VALUES (:id, :employeeId, 1, :reenrollment)
                """).param("id", id).param("employeeId", employeeId).param("reenrollment", reenrollmentGeneration).update();
        return id;
    }

    public Optional<UUID> accountId(UUID employeeId) {
        return jdbc.sql("SELECT user_account_id FROM employee WHERE id = :employeeId")
                .param("employeeId", employeeId).query(UUID.class).optional();
    }

    public boolean exists(UUID employeeId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM pending_employee_provisioning WHERE employee_id = :id)")
                .param("id", employeeId).query(Boolean.class).single();
    }

    /** The caller must hold the target account lock before locking pending provisioning. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Pending> lockPending(UUID employeeId) {
        return jdbc.sql("""
                SELECT p.id, p.generation, a.id AS account_id, a.auth_revision, e.email, e.user_account_role,
                       p.reenrollment_generation
                FROM pending_employee_provisioning p
                JOIN employee e ON e.id = p.employee_id
                JOIN user_account a ON a.id = e.user_account_id AND a.role = e.user_account_role
                WHERE e.id = :employeeId AND e.status = 'INACTIVE' AND a.status = 'INACTIVE'
                    AND p.reenrollment_generation IS NOT DISTINCT FROM a.manager_access_generation
                FOR UPDATE OF p
                """).param("employeeId", employeeId)
                .query((row, index) -> new Pending(row.getObject("id", UUID.class), row.getLong("generation"),
                        row.getObject("account_id", UUID.class), row.getLong("auth_revision"),
                        row.getString("email"), UserRole.valueOf(row.getString("user_account_role")),
                        row.getObject("reenrollment_generation", UUID.class)))
                .optional();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public long advance(Pending pending) {
        return jdbc.sql("""
                UPDATE pending_employee_provisioning SET generation = generation + 1
                WHERE id = :id AND generation = :generation RETURNING generation
                """).param("id", pending.id()).param("generation", pending.generation()).query(Long.class).single();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean complete(Pending pending) {
        return jdbc.sql("""
                DELETE FROM pending_employee_provisioning WHERE id = :id AND generation = :generation
                """).param("id", pending.id()).param("generation", pending.generation()).update() == 1;
    }

    public record Pending(UUID id, long generation, UUID accountId, long revision, String email, UserRole role,
                          UUID reenrollmentGeneration) {
        @Override public String toString() { return "PendingEmployeeProvisioning[REDACTED]"; }
    }
}
