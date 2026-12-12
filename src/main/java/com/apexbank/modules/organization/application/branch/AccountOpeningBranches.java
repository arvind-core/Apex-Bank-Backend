package com.apexbank.modules.organization.application.branch;

import com.apexbank.modules.organization.infrastructure.persistence.OrganizationReadStore;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AccountOpeningBranches {
    private final OrganizationReadStore reads;

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public List<SelectableBranch> selectableBranches() {
        return List.copyOf(reads.listAccountOpeningBranches());
    }

    public record SelectableBranch(UUID branchId, String branchCode, String name, String address, boolean active) {}
}
