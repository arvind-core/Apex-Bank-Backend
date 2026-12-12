package com.apexbank.modules.organization.infrastructure.persistence;

import com.apexbank.modules.organization.application.branch.CreatedBranch;
import com.apexbank.modules.organization.domain.branch.Branch;
import com.apexbank.modules.organization.domain.branch.BranchManagerAssignment;
import com.apexbank.shared.money.Money;
import jakarta.persistence.EntityManager;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class BranchCreationStore {
    private final EntityManager entities;
    private final JdbcClient jdbc;

    BranchCreationStore(EntityManager entities, JdbcClient jdbc) {
        this.entities = entities;
        this.jdbc = jdbc;
    }

    public UUID insertBranch(Branch branch) {
        entities.persist(branch);
        entities.flush();
        return branch.getId();
    }

    public UUID insertAssignment(BranchManagerAssignment assignment) {
        entities.persist(assignment);
        entities.flush();
        return assignment.getId();
    }

    public void saveFundingSnapshot(Branch branch, UUID assignmentId, UUID eventId) {
        jdbc.sql("""
                INSERT INTO branch_initial_funding
                    (branch_id, financial_transaction_id, assignment_id, branch_name, branch_address)
                VALUES (:branchId, :eventId, :assignmentId, :name, :address)
                """).param("branchId", branch.getId()).param("eventId", eventId).param("assignmentId", assignmentId)
                .param("name", branch.getName()).param("address", branch.getAddress()).update();
    }

    public Optional<CreatedBranch> findCreatedBranch(UUID eventId) {
        return jdbc.sql("""
                SELECT b.id, b.branch_code, b.ifsc, i.branch_name, i.branch_address, a.manager_id, f.amount,
                    f.transaction_reference, b.created_at
                FROM branch_initial_funding i
                JOIN branch b ON b.id = i.branch_id
                JOIN branch_manager_assignment a ON a.id = i.assignment_id
                JOIN financial_transaction f ON f.id = i.financial_transaction_id
                WHERE f.id = :eventId AND f.status = 'SUCCESS' AND f.transaction_type = 'BRANCH_INITIAL_FUNDING'
                """).param("eventId", eventId).query((row, index) -> new CreatedBranch(
                row.getObject("id", UUID.class), row.getString("branch_code"), row.getString("ifsc"), row.getString("branch_name"),
                new CreatedBranch.Location(row.getString("branch_address")), row.getObject("manager_id", UUID.class),
                "ACTIVE", row.getBigDecimal("amount"), Money.ZERO.value(), row.getString("transaction_reference"),
                row.getObject("created_at", OffsetDateTime.class).toInstant())).optional();
    }
}
