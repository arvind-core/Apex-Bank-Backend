package com.apexbank.modules.loan.domain;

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
    public enum Status { PENDING_REVIEW, OFFER_PENDING, ACCEPTED_AWAITING_FUNDS, CANCELLED, EXPIRED }

    @Id private UUID id;
    private UUID customerId;
    private UUID loanProductId;
    private long productVersion;
    private long validityPolicyVersion;
    private UUID branchId;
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

    public boolean expiredAt(Instant now) {
        return (status == Status.PENDING_REVIEW || status == Status.OFFER_PENDING) && !now.isBefore(validTill);
    }

    public Status statusAt(Instant now) {
        return expiredAt(now) ? Status.EXPIRED : status;
    }

    public boolean cancellableAt(Instant now) {
        return statusAt(now) == Status.PENDING_REVIEW;
    }

    public boolean destinationChangeAllowedAt(Instant now) {
        var current = statusAt(now);
        return current == Status.PENDING_REVIEW || current == Status.OFFER_PENDING;
    }

    public void cancel(Instant now) {
        status = Status.CANCELLED;
        updatedAt = now;
    }

    public void changeDestination(UUID accountId, Instant now) {
        disbursementAccountId = accountId;
        mandateVerifiedAt = now;
        destinationRevision++;
        updatedAt = now;
    }
}
