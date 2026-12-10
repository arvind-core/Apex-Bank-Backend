package com.apexbank.modules.organization.application.branch;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.organization.application.query.OrganizationViews.BranchView;
import com.apexbank.modules.organization.domain.branch.Branch;
import com.apexbank.modules.organization.infrastructure.persistence.BranchLifecycleStore;
import com.apexbank.modules.organization.infrastructure.persistence.OrganizationReadStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class UpdateBranchDetails {
    private final CurrentIdentityService identities;
    private final BranchLifecycleStore branches;
    private final OrganizationReadStore reads;
    private final AuditRecorder audit;
    private final Clock clock;

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public BranchView update(AuthenticatedIdentity admin, UUID branchId, String name, String address) {
        UUID actor = identities.lockEligibleAdmin(admin);
        var patch = validate(name, address);
        var branch = branches.lockBranch(branchId).orElseThrow(() ->
                new ApexBankException("BRANCH_NOT_FOUND", HttpStatus.NOT_FOUND, "Branch not found."));
        String oldName = branch.getName();
        String oldAddress = branch.getAddress();
        boolean changed = branches.updateOperationalDetails(branch, patch, clock.instant().truncatedTo(ChronoUnit.MICROS));
        if (changed) {
            audit.recordActorEvent(actor, "ADMIN", branchId, "BRANCH_DETAILS_UPDATED", "BRANCH", branchId.toString(),
                    AuditState.branchOperationalDetails(oldName, oldAddress),
                    AuditState.branchOperationalDetails(branch.getName(), branch.getAddress()), null);
        }
        return reads.findBranch(branchId).orElseThrow();
    }

    private static Branch.OperationalPatch validate(String name, String address) {
        try {
            return new Branch.OperationalPatch(name, address);
        } catch (IllegalArgumentException e) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid branch details.");
        }
    }
}
