package com.apexbank.modules.loan.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;

@Entity
@Getter
public class LoanApplication {
    public enum Status {
        PENDING_REVIEW, OFFER_PENDING, ACCEPTED_AWAITING_FUNDS, CANCELLED, REJECTED, DECLINED, DISBURSED, EXPIRED
    }

    public enum Decision { APPROVE, APPROVE_WITH_DIFFERENT_AMOUNT, REJECT }

    @Id private UUID id;
    private UUID customerId;
    private UUID loanProductId;
    private long productVersion;
    private long validityPolicyVersion;
    private UUID branchId;
    @Column(insertable = false, updatable = false)
    private UUID reviewBranchId;
    @Column(insertable = false, updatable = false)
    private UUID reviewRelocationId;
    private UUID disbursementAccountId;
    private Instant mandateVerifiedAt;
    private long destinationRevision;
    private BigDecimal requestedAmount;
    private int requestedTenureMonths;
    private int submittedAge;
    private int submittedTrustScore;
    @Enumerated(EnumType.STRING) private Status status;
    private Instant createdAt;
    private Instant updatedAt;
    private Instant validTill;
    @Enumerated(EnumType.STRING) private Decision managerDecision;
    private UUID reviewingManagerId;
    private String reviewReason;
    private Instant reviewedAt;
    private UUID offerId;
    private Long offerValidityPolicyVersion;
    private Instant offerValidTill;
    private BigDecimal approvedAmount;
    private Instant offerRespondedAt;
    private UUID loanId;
    private UUID acceptanceProofRef;
    private Instant nextOriginationAttemptAt;
    private boolean replacementRequired;

    protected LoanApplication() {}

    public static LoanApplication submit(UUID customerId, LoanProduct product, UUID branchId, UUID accountId,
                                         BigDecimal amount, int months, int age, int score, long policyVersion,
                                         Duration validity, Instant now) {
        var application = new LoanApplication();
        application.id = UUID.randomUUID();
        application.customerId = customerId;
        application.loanProductId = product.getId();
        application.productVersion = product.getVersion();
        application.validityPolicyVersion = policyVersion;
        application.branchId = branchId;
        application.requestedAmount = amount;
        application.requestedTenureMonths = months;
        application.submittedAge = age;
        application.submittedTrustScore = score;
        application.status = Status.PENDING_REVIEW;
        application.createdAt = now;
        application.updatedAt = now;
        application.validTill = now.plus(validity);
        if (accountId != null) {
            application.changeDestination(accountId, now);
        }
        return application;
    }

    public UUID getBranchId() {
        return reviewBranchId == null ? branchId : reviewBranchId;
    }

    public boolean expiredAt(Instant now) {
        return (status == Status.PENDING_REVIEW || status == Status.OFFER_PENDING) && !now.isBefore(getValidTill());
    }

    public Instant getValidTill() {
        return offerValidTill == null ? validTill : offerValidTill;
    }

    public Status statusAt(Instant now) {
        return expiredAt(now) ? Status.EXPIRED : status;
    }

    public boolean cancellableAt(Instant now) {
        return statusAt(now) == Status.PENDING_REVIEW;
    }

    public boolean destinationChangeAllowedAt(Instant now) {
        var current = statusAt(now);
        return current == Status.PENDING_REVIEW || current == Status.OFFER_PENDING
                || (current == Status.ACCEPTED_AWAITING_FUNDS && now.isBefore(getValidTill()));
    }

    public void reject(UUID manager, String reason, Instant now) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("A rejection reason is required");
        }
        review(manager, Decision.REJECT, reason, now);
        status = Status.REJECTED;
    }

    public void offer(UUID manager, String reason, BigDecimal amount, long policyVersion, Duration validity, Instant now) {
        if (disbursementAccountId == null || amount.signum() <= 0 || amount.compareTo(requestedAmount) == 0
                || !validity.isPositive()) {
            throw new IllegalArgumentException("A different amount and verified destination are required");
        }
        review(manager, Decision.APPROVE_WITH_DIFFERENT_AMOUNT, reason, now);
        offerId = UUID.randomUUID();
        approvedAmount = amount;
        offerValidityPolicyVersion = policyVersion;
        offerValidTill = now.plus(validity);
        status = Status.OFFER_PENDING;
    }

    public void respondToOffer(UUID expectedOffer, boolean accept, UUID proof, Instant now) {
        if (statusAt(now) != Status.OFFER_PENDING || offerId == null || !offerId.equals(expectedOffer)) {
            throw new IllegalStateException("The offer is no longer open");
        }
        offerRespondedAt = now;
        updatedAt = now;
        status = accept ? Status.ACCEPTED_AWAITING_FUNDS : Status.DECLINED;
        if (accept) {
            acceptanceProofRef = java.util.Objects.requireNonNull(proof);
            nextOriginationAttemptAt = now;
        }
    }

    public void disburse(UUID loan, UUID manager, String reason, Instant postedAt) {
        if (!postedAt.isBefore(getValidTill()) || disbursementAccountId == null
                || (status != Status.PENDING_REVIEW && status != Status.ACCEPTED_AWAITING_FUNDS)) {
            throw new IllegalStateException("The application is no longer eligible for disbursement");
        }
        if (status == Status.PENDING_REVIEW) {
            review(manager, Decision.APPROVE, reason, postedAt);
            approvedAmount = requestedAmount;
        }
        loanId = java.util.Objects.requireNonNull(loan);
        nextOriginationAttemptAt = null;
        status = Status.DISBURSED;
        updatedAt = postedAt;
    }

    public void deferOrigination(Instant now, boolean needsReplacement) {
        nextOriginationAttemptAt = now.plusSeconds(30);
        replacementRequired |= needsReplacement;
        updatedAt = now;
    }

    public void expireAcceptedOffer(Instant now) {
        if (status != Status.ACCEPTED_AWAITING_FUNDS || now.isBefore(getValidTill())) {
            throw new IllegalStateException("The accepted loan offer has not expired");
        }
        status = Status.EXPIRED;
        nextOriginationAttemptAt = null;
        replacementRequired = false;
        updatedAt = now;
    }

    private void review(UUID manager, Decision decision, String reason, Instant now) {
        if (!cancellableAt(now) || reviewedAt != null) {
            throw new IllegalStateException("The application is no longer pending review");
        }
        reviewingManagerId = manager;
        managerDecision = decision;
        reviewReason = reason;
        reviewedAt = now;
        updatedAt = now;
    }

    public void cancel(Instant now) {
        status = Status.CANCELLED;
        updatedAt = now;
    }

    public void changeDestination(UUID accountId, Instant now) {
        disbursementAccountId = accountId;
        mandateVerifiedAt = now;
        destinationRevision++;
        if (status == Status.ACCEPTED_AWAITING_FUNDS) {
            nextOriginationAttemptAt = now;
            replacementRequired = false;
        }
        updatedAt = now;
    }
}
