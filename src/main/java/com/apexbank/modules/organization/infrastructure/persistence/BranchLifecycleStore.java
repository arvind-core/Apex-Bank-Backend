package com.apexbank.modules.organization.infrastructure.persistence;

import com.apexbank.modules.organization.domain.branch.Branch;
import com.apexbank.modules.organization.domain.branch.BranchManagerAssignment;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class BranchLifecycleStore {
    private final EntityManager entities;
    private final JdbcClient jdbc;

    BranchLifecycleStore(EntityManager entities, JdbcClient jdbc) {
        this.entities = entities;
        this.jdbc = jdbc;
    }

    public Optional<CurrentAssignment> observeCurrentAssignment(UUID branchId) {
        return jdbc.sql("""
                SELECT b.status, b.current_manager_id, a.id AS assignment_id
                FROM branch b
                LEFT JOIN branch_manager_assignment a ON a.branch_id = b.id AND a.status = 'ACTIVE'
                WHERE b.id = :id
                """).param("id", branchId).query((row, index) -> new CurrentAssignment(
                Branch.Status.valueOf(row.getString("status")), row.getObject("current_manager_id", UUID.class),
                row.getObject("assignment_id", UUID.class))).optional();
    }

    public Optional<Branch> lockBranch(UUID branchId) {
        return Optional.ofNullable(entities.find(Branch.class, branchId, LockModeType.PESSIMISTIC_WRITE));
    }

    public List<Branch> lockActiveBranches(UUID first, UUID second) {
        return entities.createQuery("""
                select b from Branch b where b.id in (:first, :second) and b.status = :status order by b.id
                """, Branch.class).setParameter("first", first).setParameter("second", second)
                .setParameter("status", Branch.Status.ACTIVE).setLockMode(LockModeType.PESSIMISTIC_READ).getResultList();
    }

    public List<Branch> lockBranchesForChange(UUID first, UUID second) {
        return entities.createQuery("select b from Branch b where b.id in (:first, :second) order by b.id", Branch.class)
                .setParameter("first", first).setParameter("second", second)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
    }

    public boolean lockActiveBranchForRead(UUID branchId) {
        return lockActiveBranch(branchId).isPresent();
    }

    public Optional<Branch> lockActiveBranch(UUID branchId) {
        return Optional.ofNullable(entities.find(Branch.class, branchId, LockModeType.PESSIMISTIC_READ))
                .filter(branch -> branch.getStatus() == Branch.Status.ACTIVE);
    }

    public Optional<String> activeBranchName(UUID branchId) {
        return Optional.ofNullable(entities.find(Branch.class, branchId))
                .filter(branch -> branch.getStatus() == Branch.Status.ACTIVE).map(Branch::getName);
    }

    public boolean branchExists(UUID branchId) {
        return entities.find(Branch.class, branchId) != null;
    }

    public Optional<BranchManagerAssignment> lockCurrentAssignment(UUID branchId) {
        var assignment = entities.createQuery("""
                SELECT a FROM BranchManagerAssignment a WHERE a.branchId = :branchId AND a.status = :status
                """, BranchManagerAssignment.class).setParameter("branchId", branchId)
                .setParameter("status", BranchManagerAssignment.Status.ACTIVE)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getSingleResultOrNull();
        return Optional.ofNullable(assignment);
    }

    public UUID replace(Branch branch, BranchManagerAssignment outgoing, UUID managerId, Instant now) {
        outgoing.end(now);
        entities.flush();
        var incoming = BranchManagerAssignment.start(branch.getId(), managerId, now);
        entities.persist(incoming);
        branch.replaceManager(managerId, now);
        entities.flush();
        return incoming.getId();
    }

    public void close(Branch branch, BranchManagerAssignment assignment, Instant now) {
        if (!assignment.getBranchId().equals(branch.getId())
                || !assignment.getManagerId().equals(branch.getCurrentManagerId())) {
            throw new IllegalStateException("Closure requires the current Manager assignment");
        }
        assignment.end(now);
        branch.close(now);
        entities.flush();
    }

    public boolean updateOperationalDetails(Branch branch, Branch.OperationalPatch patch, Instant now) {
        boolean changed = branch.updateOperationalDetails(patch, now);
        if (changed) {
            entities.flush();
        }
        return changed;
    }

    public boolean hasActiveAssignments(UUID managerId) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM branch_manager_assignment WHERE manager_id = :id AND status = 'ACTIVE')
                """).param("id", managerId).query(Boolean.class).single();
    }

    public record CurrentAssignment(Branch.Status branchStatus, UUID managerId, UUID assignmentId) {}
}
