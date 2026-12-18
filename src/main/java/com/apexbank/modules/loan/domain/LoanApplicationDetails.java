package com.apexbank.modules.loan.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public record LoanApplicationDetails(UUID applicationId, UUID loanProductId, long productVersion, UUID branchId,
                                     UUID disbursementAccountId, UUID proposedEmiAccountId, Instant mandateVerifiedAt,
                                     BigDecimal requestedAmount, int requestedTenureMonths, LoanTerms terms,
                                     LoanApplication.Status status, boolean cancellationAllowed, Instant createdAt,
                                     Instant updatedAt, Instant validTill, Review review, UUID loanId,
                                     boolean replacementRequired) {
    public record Review(LoanApplication.Decision decision, String reason, Instant reviewedAt, UUID offerId,
                         BigDecimal approvedAmount, Instant offerRespondedAt, OfferAmounts offerAmounts) {
        public static Review from(LoanApplication.Decision decision, String reason, Instant reviewedAt, UUID offerId,
                                  BigDecimal approvedAmount, Instant respondedAt, LoanTerms terms, int tenure) {
            OfferAmounts amounts = null;
            if (offerId != null) {
                var schedule = LoanRepaymentSchedule.calculate(approvedAmount, tenure, terms.annualInterestRate(),
                        terms.processingFeeRate(), LocalDate.ofInstant(reviewedAt, Loan.BUSINESS_ZONE));
                amounts = new OfferAmounts(schedule.processingFee(), schedule.netProceeds(), schedule.regularEmi(),
                        schedule.finalEmi(), schedule.totalInterest(), schedule.totalInstallmentsPayable());
            }
            return new Review(decision, reason, reviewedAt, offerId, approvedAmount, respondedAt, amounts);
        }
    }

    public record OfferAmounts(BigDecimal processingFee, BigDecimal netProceeds, BigDecimal regularEmi, BigDecimal finalEmi,
                               BigDecimal totalInterest, BigDecimal totalInstallmentsPayable) {}

    public static LoanApplicationDetails from(LoanApplication application, LoanTerms terms, Instant now) {
        UUID destination = application.getDisbursementAccountId();
        return new LoanApplicationDetails(application.getId(), application.getLoanProductId(), application.getProductVersion(),
                application.getBranchId(), destination, destination, application.getMandateVerifiedAt(),
                application.getRequestedAmount(), application.getRequestedTenureMonths(), terms, application.statusAt(now),
                application.cancellableAt(now), application.getCreatedAt(), application.getUpdatedAt(), application.getValidTill(),
                application.getManagerDecision() == null ? null : Review.from(application.getManagerDecision(),
                        application.getReviewReason(), application.getReviewedAt(), application.getOfferId(),
                        application.getApprovedAmount(), application.getOfferRespondedAt(), terms, application.getRequestedTenureMonths()),
                application.getLoanId(),
                application.isReplacementRequired());
    }
}
