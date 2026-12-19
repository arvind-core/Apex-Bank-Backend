package com.apexbank.modules.account.application.query;

import com.apexbank.modules.customer.application.profile.ProfileReviewScope;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
class AccountProfileReviewScope implements ProfileReviewScope {
    private final ManagerBranchAccess branches;
    private final AccountAccess accounts;

    @Override
    public boolean lockActiveBranch(UUID branchId) {
        return branches.lockReviewBranch(branchId);
    }

    @Override
    public boolean lockEligibleAccount(UUID customerId, UUID branchId) {
        return accounts.hasActiveAccountInBranch(customerId, branchId);
    }

    @Override
    public void requireAvailableForNewWork(UUID branchId) {
        branches.requireAvailableForNewWork(branchId);
    }
}
