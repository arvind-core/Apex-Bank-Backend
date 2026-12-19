package com.apexbank.modules.organization.application.branch;

import com.apexbank.modules.organization.domain.branch.Branch;
import com.apexbank.modules.organization.infrastructure.persistence.BranchLifecycleStore;
import com.apexbank.modules.organization.infrastructure.persistence.BranchDecommissionStore;
import com.apexbank.modules.organization.infrastructure.persistence.OrganizationReadStore;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AccountOpeningBranches {
    private final OrganizationReadStore reads;
    private final BranchLifecycleStore lifecycle;
    private final BranchDecommissionStore decommission;

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public List<SelectableBranch> selectableBranches() {
        return List.copyOf(reads.listAccountOpeningBranches());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<SelectableBranch> lockSelectableBranch(UUID branchId) {
        return lifecycle.lockBranch(branchId).filter(branch -> branch.getStatus() == Branch.Status.ACTIVE
                        && !decommission.reserved(branchId, true))
                .map(branch -> new SelectableBranch(branch.getId(), branch.getBranchCode(), branch.getIfsc(), branch.getName(),
                        branch.getAddress(), true));
    }

    public record SelectableBranch(UUID branchId, String branchCode, String ifsc, String name, String address, boolean active) {}
}
