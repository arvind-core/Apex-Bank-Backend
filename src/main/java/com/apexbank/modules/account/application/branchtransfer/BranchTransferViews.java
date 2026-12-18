package com.apexbank.modules.account.application.branchtransfer;

import com.apexbank.modules.account.domain.BranchTransferRequest.Outcome;
import com.apexbank.modules.account.domain.BranchTransferRequest.Status;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class BranchTransferViews {
    private BranchTransferViews() {}

    public record Branch(UUID branchId, String branchCode) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Details(UUID requestId, UUID accountId, Branch currentBranch, Branch destinationBranch,
                          Status status, Instant createdAt, Instant validTill, String reason, Instant sourceApprovedAt,
                          Instant destinationApprovedAt, Instant scheduledAt, Instant resolvedAt,
                          Outcome outcome, String rejectionReason, boolean cancellationAllowed) {}

    public record Page(List<Details> items, int page, int pageSize, long totalElements, long totalPages) {}

    public record Filter(UUID accountId, Status status, int page, int pageSize, boolean oldestFirst) {
        public Filter {
            if (page < 0 || page > 10_000 || pageSize < 1 || pageSize > 100) {
                throw new IllegalArgumentException("Invalid branch transfer pagination");
            }
        }
        public long offset() {
            return (long) page * pageSize;
        }
    }
}
