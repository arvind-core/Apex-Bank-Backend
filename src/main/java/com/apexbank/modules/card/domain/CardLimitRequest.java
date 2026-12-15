package com.apexbank.modules.card.domain;

import com.apexbank.shared.money.Money;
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
@Table(name = "card_limit_request")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class CardLimitRequest {
    public enum Status { PENDING, APPROVED, REJECTED, EXPIRED, INVALIDATED }

    @Id
    private UUID id;
    @Column(updatable = false, nullable = false)
    private UUID debitCardId;
    @Column(updatable = false, nullable = false)
    private UUID accountId;
    @Column(updatable = false, nullable = false)
    private UUID customerId;
    @Column(updatable = false, nullable = false)
    private UUID submittedBranchId;
    @Enumerated(EnumType.STRING)
    @Column(updatable = false, nullable = false)
    private Limits.Type limitType;
    @Column(updatable = false, nullable = false)
    private BigDecimal previousLimit;
    @Column(updatable = false, nullable = false)
    private BigDecimal requestedLimit;
    private BigDecimal approvedLimit;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;
    @Column(updatable = false, nullable = false)
    private Instant createdAt;
    @Column(updatable = false, nullable = false)
    private Instant validTill;
    private UUID reviewedBy;
    private UUID reviewedBranchId;
    private Instant reviewedAt;
    private String reviewReason;

    public static CardLimitRequest pending(DebitCard card, UUID customerId, UUID branchId, Limits.Type type,
                                           Money requested, Instant now, Instant validTill) {
        var request = new CardLimitRequest();
        request.id = UUID.randomUUID();
        request.debitCardId = card.getId();
        request.accountId = card.getAccountId();
        request.customerId = customerId;
        request.submittedBranchId = branchId;
        request.limitType = type;
        request.previousLimit = card.limits().get(type).value();
        request.requestedLimit = requested.value();
        request.status = Status.PENDING;
        request.createdAt = now;
        request.validTill = validTill;
        return request;
    }

    public Status statusAt(Instant now) {
        return status == Status.PENDING && !now.isBefore(validTill) ? Status.EXPIRED : status;
    }

    public void invalidate(Instant now) {
        if (status == Status.PENDING) {
            status = statusAt(now) == Status.EXPIRED ? Status.EXPIRED : Status.INVALIDATED;
        }
    }

    public void decide(UUID managerId, UUID branchId, Money approved, String reason, Instant now) {
        if (statusAt(now) != Status.PENDING) {
            throw new IllegalStateException("Only a valid pending limit request can be decided");
        }
        status = approved == null ? Status.REJECTED : Status.APPROVED;
        approvedLimit = approved == null ? null : approved.value();
        reviewedBy = managerId;
        reviewedBranchId = branchId;
        reviewedAt = now;
        reviewReason = reason;
    }
}
