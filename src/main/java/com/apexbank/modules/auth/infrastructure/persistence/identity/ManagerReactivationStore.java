package com.apexbank.modules.auth.infrastructure.persistence.identity;

import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class ManagerReactivationStore {
    private final JdbcClient jdbc;

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(UUID employeeId, UUID generation, long revision) {
        jdbc.sql("""
                INSERT INTO manager_reactivation_eligibility (employee_id, deactivation_generation, auth_revision)
                VALUES (:employee, :generation, :revision)
                ON CONFLICT (employee_id) DO UPDATE SET deactivation_generation = EXCLUDED.deactivation_generation,
                    auth_revision = EXCLUDED.auth_revision
                """).param("employee", employeeId).param("generation", generation).param("revision", revision).update();
    }

    /** The caller holds the target account and employee locks. All assignment writers use those locks. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<EligibleManager> findEligible(UUID employeeId) {
        return jdbc.sql("""
                SELECT a.id, a.auth_revision, e.email, r.deactivation_generation
                FROM manager_reactivation_eligibility r
                JOIN employee e ON e.id = r.employee_id
                JOIN user_account a ON a.id = e.user_account_id AND a.role = e.user_account_role
                WHERE e.id = :employee AND e.status = 'INACTIVE' AND a.status = 'INACTIVE'
                  AND a.role = 'MANAGER' AND a.auth_revision = r.auth_revision
                  AND NOT EXISTS (SELECT FROM customer c WHERE c.user_account_id = a.id)
                  AND NOT EXISTS (SELECT FROM pending_employee_provisioning p WHERE p.employee_id = e.id)
                  AND NOT EXISTS (SELECT FROM branch_manager_assignment b WHERE b.manager_id = e.id AND b.status = 'ACTIVE')
                  AND NOT EXISTS (SELECT FROM branch b WHERE b.current_manager_id = e.id)
                """).param("employee", employeeId)
                .query((row, index) -> new EligibleManager(row.getObject("id", UUID.class), row.getLong("auth_revision"),
                        row.getString("email"), row.getObject("deactivation_generation", UUID.class))).optional();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean consume(UUID employeeId, EligibleManager eligible) {
        return jdbc.sql("""
                DELETE FROM manager_reactivation_eligibility
                WHERE employee_id = :employee AND deactivation_generation = :generation AND auth_revision = :revision
                """).param("employee", employeeId).param("generation", eligible.generation())
                .param("revision", eligible.revision()).update() == 1;
    }

    public record EligibleManager(UUID accountId, long revision, String email, UUID generation) {
        @Override public String toString() { return "EligibleManager[REDACTED]"; }
    }
}
