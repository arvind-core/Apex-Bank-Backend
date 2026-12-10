package com.apexbank.modules.organization.application.management;

import com.apexbank.modules.auth.application.identity.ManagerIdentityService;
import com.apexbank.modules.organization.domain.branch.Branch;
import com.apexbank.modules.organization.infrastructure.persistence.BranchLifecycleStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ManagerBranchAccess {
    private final ManagerIdentityService managers;
    private final BranchLifecycleStore branches;

    @Transactional(propagation = Propagation.MANDATORY)
    public void lockAuthorizedBranch(AuthenticatedIdentity identity, UUID branchId) {
        UUID managerId = managers.lockEligibleCurrentManager(identity);
        branches.lockBranch(branchId)
                .filter(branch -> branch.getStatus() == Branch.Status.ACTIVE
                        && managerId.equals(branch.getCurrentManagerId()))
                .orElseThrow(ManagerBranchAccess::denied);
        branches.lockCurrentAssignment(branchId)
                .filter(assignment -> managerId.equals(assignment.getManagerId()))
                .orElseThrow(ManagerBranchAccess::denied);
    }

    private static ApexBankException denied() {
        return new ApexBankException("ACCESS_DENIED", HttpStatus.FORBIDDEN, "Access denied.");
    }
}
