package com.apexbank.modules.organization.application.management;

import com.apexbank.modules.auth.application.identity.ManagerIdentityService;
import com.apexbank.modules.organization.application.query.OrganizationViews.AssignedBranches;
import com.apexbank.modules.organization.infrastructure.persistence.BranchLifecycleStore;
import com.apexbank.modules.organization.infrastructure.persistence.BranchDecommissionStore;
import com.apexbank.modules.organization.infrastructure.persistence.OrganizationReadStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
public class ManagerBranchAccess {
    private final ManagerIdentityService managers;
    private final BranchLifecycleStore branches;
    private final OrganizationReadStore reads;
    private final BranchDecommissionStore decommission;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AssignedBranches assignedBranches(AuthenticatedIdentity identity) {
        UUID managerId = managers.requireEligibleCurrentManager(identity);
        return new AssignedBranches(reads.assignedBranches(managerId));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requireActiveBranchForApplication(UUID branchId) {
        if (!lockReviewBranch(branchId)) {
            throw new ApexBankException("BRANCH_NOT_FOUND", HttpStatus.NOT_FOUND, "An active branch is required.");
        }
    }

    /** Active branch constraints require a current Manager and assignment. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockReviewBranch(UUID branchId) {
        return branches.lockActiveBranchForRead(branchId);
    }

    /** The caller already holds the review branch lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public String reviewBranchName(UUID branchId) {
        return branches.activeBranchName(branchId)
                .orElseThrow(() -> new ApexBankException("BRANCH_NOT_FOUND", HttpStatus.NOT_FOUND, "An active branch is required."));
    }

    /** Authorizes a branch read in the same snapshot as the caller's protected read. */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public void requireAuthorizedBranch(AuthenticatedIdentity identity, UUID branchId) {
        Integer isolation = TransactionSynchronizationManager.getCurrentTransactionIsolationLevel();
        if (!TransactionSynchronizationManager.isCurrentTransactionReadOnly() || isolation == null
                || isolation < TransactionDefinition.ISOLATION_REPEATABLE_READ) {
            throw new IllegalTransactionStateException("Manager branch reads require a repeatable read-only snapshot");
        }
        UUID managerId = managers.requireEligibleCurrentManager(identity);
        if (!reads.hasBranchScope(managerId, branchId)) {
            throw denied();
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID lockAuthorizedBranch(AuthenticatedIdentity identity, UUID branchId) {
        return lockAuthorizedAssignment(identity, branchId).managerId();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public AuthorizedAssignment lockAuthorizedAssignment(AuthenticatedIdentity identity, UUID branchId) {
        UUID managerId = managers.lockEligibleCurrentManager(identity);
        // Replacement needs an exclusive branch lock. Share locks preserve the assignment
        // while allowing account postings to check their historical branch foreign keys.
        branches.lockActiveBranch(branchId)
                .filter(branch -> managerId.equals(branch.getCurrentManagerId()))
                .orElseThrow(ManagerBranchAccess::denied);
        var assignment = branches.lockCurrentAssignment(branchId)
                .filter(current -> managerId.equals(current.getManagerId()))
                .orElseThrow(ManagerBranchAccess::denied);
        return new AuthorizedAssignment(managerId, assignment.getId());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public List<ManagedBranch> lockActiveBranches(UUID source, UUID destination) {
        return branches.lockActiveBranches(source, destination).stream()
                .map(branch -> new ManagedBranch(branch.getId(), branch.getCurrentManagerId(), branch.getName())).toList();
    }

    /** The caller holds the relevant branch locks. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireAvailableForNewWork(UUID branchId) {
        if (decommission.reserved(branchId, true)) {
            throw new ApexBankException("BRANCH_DECOMMISSION_CONFLICT", HttpStatus.CONFLICT,
                    "This branch is scheduled for decommissioning.");
        }
    }

    public record AuthorizedAssignment(UUID managerId, UUID assignmentId) {}
    public record ManagedBranch(UUID branchId, UUID managerId, String name) {}

    private static ApexBankException denied() {
        return new ApexBankException("ACCESS_DENIED", HttpStatus.FORBIDDEN, "Access denied.");
    }
}
