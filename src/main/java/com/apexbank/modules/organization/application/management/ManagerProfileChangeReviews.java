package com.apexbank.modules.organization.application.management;

import com.apexbank.modules.customer.application.profile.ProfileChangeReviews;
import com.apexbank.modules.customer.application.profile.ProfileChangeReviews.Decision;
import com.apexbank.modules.customer.application.profile.ProfileChangeReviews.Details;
import com.apexbank.modules.customer.application.profile.ProfileChangeReviews.Filter;
import com.apexbank.modules.customer.application.profile.ProfileChangeReviews.Page;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ManagerProfileChangeReviews {
    private final ManagerBranchAccess branches;
    private final ProfileChangeReviews reviews;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(AuthenticatedIdentity actor, UUID branch, Filter filter) {
        branches.requireAuthorizedBranch(actor, branch);
        return reviews.list(branch, filter);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Details detail(AuthenticatedIdentity actor, UUID branch, UUID request) {
        branches.requireAuthorizedBranch(actor, branch);
        return reviews.detail(branch, request);
    }

    @Transactional
    public Details decide(AuthenticatedIdentity actor, UUID branch, UUID request, Decision decision, String reason, String key) {
        var assignment = branches.lockAuthorizedAssignment(actor, branch);
        return reviews.decide(actor.userId(), assignment.managerId(), assignment.assignmentId(), branch, request, decision, reason, key);
    }
}
