package com.apexbank.modules.card.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "credit_card_application")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class CreditCardApplication {
    public enum Status { APPLICATION, APPROVED, REJECTED, EXPIRED }

    @Id
    private UUID id;
    @Column(nullable = false, updatable = false)
    private UUID customerId;
    @Column(nullable = false, updatable = false)
    private UUID branchId;
    @Column(nullable = false, updatable = false)
    private int submittedTrustScore;
    @Column(nullable = false, updatable = false)
    private int submittedAge;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;
    @Column(nullable = false, updatable = false)
    private Instant validTill;
    @Column(nullable = false, updatable = false)
    private Instant createdAt;
    private Instant reviewedAt;
    private UUID reviewedBy;
    private String reviewReason;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal approvedLimit;
    private UUID issuedCardId;

    public static CreditCardApplication submit(UUID customerId, UUID branchId, int age, int trustScore,
                                               Instant now, Instant validTill) {
        var application = new CreditCardApplication();
        application.id = UUID.randomUUID();
        application.customerId = customerId;
        application.branchId = branchId;
        application.submittedAge = age;
        application.submittedTrustScore = trustScore;
        application.status = Status.APPLICATION;
        application.createdAt = now;
        application.validTill = validTill;
        return application;
    }

    public Status statusAt(Instant now) {
        return status == Status.APPLICATION && !now.isBefore(validTill) ? Status.EXPIRED : status;
    }

    public void expire(Instant now) {
        status = statusAt(now);
    }

    public void resolve(UUID manager, String reason, CreditCard issued, Instant now) {
        if (statusAt(now) != Status.APPLICATION) {
            throw new IllegalStateException("Only a pending credit card application can be reviewed");
        }
        reviewedAt = now;
        reviewedBy = manager;
        reviewReason = reason;
        status = issued == null ? Status.REJECTED : Status.APPROVED;
        issuedCardId = issued == null ? null : issued.getId();
        approvedLimit = issued == null ? null : issued.getCreditLimit();
    }
}
