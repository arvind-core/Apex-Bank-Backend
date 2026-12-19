package com.apexbank.modules.customer.application.profile;

import java.util.UUID;

/** Branch and account eligibility for requests. The branch must be locked before the owner. */
public interface ProfileReviewScope {
    boolean lockActiveBranch(UUID branchId);

    /** The caller holds the branch and customer locks. */
    boolean lockEligibleAccount(UUID customerId, UUID branchId);

    /** The caller holds the branch lock. */
    void requireAvailableForNewWork(UUID branchId);
}
