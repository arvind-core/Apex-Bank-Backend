package com.apexbank.modules.organization.application.query;

import com.apexbank.modules.finance.application.central.ReadBranchMovements;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.modules.organization.application.query.ManagerDashboardViews.*;
import com.apexbank.modules.organization.application.query.OrganizationQueries.PageRequest;
import com.apexbank.modules.organization.application.query.OrganizationViews.BranchSummary;
import com.apexbank.modules.organization.application.query.OrganizationViews.BranchView;
import com.apexbank.modules.organization.infrastructure.persistence.ManagerWorkQueueReadStore;
import com.apexbank.modules.organization.infrastructure.persistence.OrganizationReadStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.time.DatabaseTime;
import java.time.Clock;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ReadManagerDashboard {
    private final ManagerBranchAccess access;
    private final OrganizationReadStore branches;
    private final ManagerWorkQueueReadStore queue;
    private final ReadBranchMovements movements;
    private final Clock clock;
    private final DatabaseTime databaseTime;

    public WorkQueue workQueue(AuthenticatedIdentity actor, UUID branch, WorkType type, PageRequest requestedPage) {
        access.requireAuthorizedBranch(actor, branch);
        var now = clock.instant();
        var closureCutoff = databaseTime.now();
        var counts = queue.counts(branch, now, closureCutoff);
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        var page = requestedPage.result(queue.items(branch, now, closureCutoff, type, requestedPage),
                type == null ? total : counts.get(type));
        return new WorkQueue(page.items(), page.page(), page.pageSize(), page.totalElements(), page.totalPages(), total, counts);
    }

    public FinancialPosition financialPosition(AuthenticatedIdentity actor, UUID branch) {
        access.requireAuthorizedBranch(actor, branch);
        return position(branchView(branch));
    }

    public Dashboard dashboard(AuthenticatedIdentity actor, UUID branch) {
        access.requireAuthorizedBranch(actor, branch);
        var now = clock.instant();
        var view = branchView(branch);
        var closureCutoff = databaseTime.now();
        var counts = queue.counts(branch, now, closureCutoff);
        var preview = queue.items(branch, now, closureCutoff, null, new PageRequest(0, 3, true));
        var recent = movements.list(branch, new ReadBranchMovements.Query(0, 5, null, null, null, false)).items();
        var selected = new BranchSummary(view.branchId(), view.branchCode(), view.ifsc(), view.name(), view.status());
        String path = "/api/v1/manager/branches/" + branch;
        return new Dashboard(selected, now, counts.values().stream().mapToLong(Long::longValue).sum(), counts, preview,
                position(view), recent, path + "/work-queue", path + "/financial-movements");
    }

    private BranchView branchView(UUID branch) {
        return branches.findBranch(branch).orElseThrow(() ->
                new ApexBankException("BRANCH_NOT_FOUND", HttpStatus.NOT_FOUND, "Branch not found."));
    }

    private static FinancialPosition position(BranchView view) {
        return new FinancialPosition(view.branchId(), "INR", view.branchFunds(), view.customerDepositPosition(),
                view.financialPositionAt());
    }
}
