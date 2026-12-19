package com.apexbank.modules.organization.application.funding;

import com.apexbank.modules.organization.domain.funding.BranchFundingRequest.Status;
import com.apexbank.shared.exception.ApexBankException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;

public final class BranchFundingViews {
    private BranchFundingViews() {}

    public record Created(UUID requestId, UUID branchId, BigDecimal requestedAmount, String currency,
                          String reason, Status status, long requestPolicyVersion, Instant createdAt) {
        @Override public String toString() { return "Created[REDACTED]"; }
    }

    public record Request(UUID requestId, UUID branchId, BigDecimal requestedAmount, String currency,
                          String reason, Status status, long requestPolicyVersion, Instant createdAt,
                          BigDecimal approvedAmount, String decisionReason, Instant decidedAt,
                          Long decisionPolicyVersion, UUID requestingManagerId, UUID decidedBy,
                          String transactionReference) {
        @Override public String toString() { return "Request[REDACTED]"; }

        Created originalSubmission() {
            return new Created(requestId, branchId, requestedAmount, currency, reason, Status.PENDING,
                    requestPolicyVersion, createdAt);
        }
    }

    public record Page(List<Request> items, int page, int pageSize, long totalElements, long totalPages) {}

    public record Query(int page, int pageSize, UUID branchId, Status status, LocalDate from, LocalDate to,
                        boolean ascending) {
        public Query {
            if (page < 0 || page > 1_000 || pageSize < 1 || pageSize > 100
                    || from != null && (from.getYear() < 1 || from.getYear() > 9999)
                    || to != null && (to.getYear() < 1 || to.getYear() > 9999)
                    || from != null && to != null && from.isAfter(to)) {
                throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid funding request filters.");
            }
        }
    }
}
