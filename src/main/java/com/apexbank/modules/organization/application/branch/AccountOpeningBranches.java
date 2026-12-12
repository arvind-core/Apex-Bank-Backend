package com.apexbank.modules.organization.application.branch;

import com.apexbank.modules.organization.domain.branch.Branch;
import com.apexbank.modules.organization.infrastructure.persistence.BranchLifecycleStore;
import com.apexbank.modules.organization.infrastructure.persistence.OrganizationReadStore;
import com.apexbank.shared.exception.ApexBankException;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AccountOpeningBranches {
    private final OrganizationReadStore reads;
    private final BranchLifecycleStore lifecycle;

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public List<SelectableBranch> selectableBranches() {
        return List.copyOf(reads.listAccountOpeningBranches());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public SelectableBranch lockSelectableBranch(UUID branchId) {
        return lifecycle.lockBranch(branchId).filter(branch -> branch.getStatus() == Branch.Status.ACTIVE)
                .map(branch -> new SelectableBranch(branch.getId(), branch.getBranchCode(), branch.getIfsc(), branch.getName(),
                        branch.getAddress(), true))
                .orElseThrow(() -> new ApexBankException("BRANCH_NOT_AVAILABLE", HttpStatus.CONFLICT,
                        "The selected branch is unavailable for account opening."));
    }

    public record SelectableBranch(UUID branchId, String branchCode, String ifsc, String name, String address, boolean active) {}
}
