package com.apexbank.modules.organization.application.query;

import com.apexbank.modules.finance.application.central.ReadBranchMovements.Movement;
import com.apexbank.modules.organization.application.query.OrganizationViews.BranchSummary;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class ManagerDashboardViews {
    private ManagerDashboardViews() {}

    public enum WorkType {
        ACCOUNT_CLOSURE("account-closure-requests"), BRANCH_TRANSFER("branch-transfer-requests"),
        CREDIT_CARD_APPLICATION("credit-card-applications"), CREDIT_CARD_LIMIT("card-limit-requests"),
        DEBIT_CARD_LIMIT("debit-card-limit-requests"), LOAN_APPLICATION("loan-applications"),
        PROFILE_CHANGE("profile-change-requests");

        private final String segment;

        WorkType(String segment) {
            this.segment = segment;
        }

        public String detailPath(UUID branchId, UUID requestId) {
            return "/api/v1/manager/branches/" + branchId + "/" + segment + "/" + requestId;
        }
    }

    public record WorkItem(WorkType type, UUID requestId, UUID branchId, UUID customerId,
                           String status, Instant createdAt, Instant validTill, String detailPath) {}

    public record WorkQueue(List<WorkItem> items, int page, int pageSize, long totalElements, long totalPages,
                            long totalPending, Map<WorkType, Long> countsByType) {}

    public record FinancialPosition(UUID branchId, String currency, BigDecimal branchFunds,
                                    BigDecimal customerDepositPosition, Instant financialPositionAt) {}

    public record Dashboard(BranchSummary branch, Instant asOf, long totalPending, Map<WorkType, Long> countsByType,
                            List<WorkItem> workQueue, FinancialPosition financialPosition,
                            List<Movement> recentMovements, String workQueuePath, String financialMovementsPath) {}
}
