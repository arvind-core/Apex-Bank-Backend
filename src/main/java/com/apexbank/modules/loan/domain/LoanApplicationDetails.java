package com.apexbank.modules.loan.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record LoanApplicationDetails(UUID applicationId, UUID loanProductId, long productVersion, UUID branchId,
                                     UUID disbursementAccountId, UUID proposedEmiAccountId, Instant mandateVerifiedAt,
                                     BigDecimal requestedAmount, int requestedTenureMonths, LoanTerms terms,
                                     LoanApplication.Status status, boolean cancellationAllowed, Instant createdAt,
                                     Instant updatedAt, Instant validTill, Review review) {
    public record Review(LoanApplication.Decision decision, String reason, Instant reviewedAt, UUID offerId,
                         BigDecimal approvedAmount, Instant offerRespondedAt) {}

    public static LoanApplicationDetails from(LoanApplication application, LoanTerms terms, Instant now) {
        UUID destination = application.getDisbursementAccountId();
        return new LoanApplicationDetails(application.getId(), application.getLoanProductId(), application.getProductVersion(),
                application.getBranchId(), destination, destination, application.getMandateVerifiedAt(),
                application.getRequestedAmount(), application.getRequestedTenureMonths(), terms, application.statusAt(now),
                application.cancellableAt(now), application.getCreatedAt(), application.getUpdatedAt(), application.getValidTill(),
                application.getManagerDecision() == null ? null : new Review(application.getManagerDecision(),
                        application.getReviewReason(), application.getReviewedAt(), application.getOfferId(),
                        application.getApprovedAmount(), application.getOfferRespondedAt()));
    }
}
