package com.apexbank.modules.organization.domain.funding;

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
@Table(name = "branch_funding_request")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class BranchFundingRequest {
    public enum Status { PENDING, APPROVED, REJECTED }

    @Id
    @Getter
    private UUID id;
    @Column(nullable = false, updatable = false)
    private UUID branchId;
    @Column(nullable = false, updatable = false)
    private UUID managerId;
    @Column(nullable = false, updatable = false)
    private UUID assignmentId;
    @Column(nullable = false, updatable = false, length = 64)
    private String createKeyDigest;
    @Column(nullable = false, updatable = false)
    private long requestPolicyVersion;
    @Column(nullable = false, updatable = false, precision = 19, scale = 2)
    private BigDecimal requestedAmount;
    @Column(updatable = false, length = 500)
    private String reason;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    @Getter
    private Status status;
    @Column(nullable = false, updatable = false)
    @Getter
    private Instant createdAt;
    private UUID decidedBy;
    @Column(precision = 19, scale = 2)
    private BigDecimal approvedAmount;
    private Long decisionPolicyVersion;
    @Column(length = 500)
    private String decisionReason;
    private Instant decidedAt;
    private UUID eventId;

    public static BranchFundingRequest submit(UUID branchId, UUID managerId, UUID assignmentId, String keyDigest,
                                              long policyVersion, Money amount, String reason, Instant createdAt) {
        var request = new BranchFundingRequest();
        request.id = UUID.randomUUID();
        request.branchId = branchId;
        request.managerId = managerId;
        request.assignmentId = assignmentId;
        request.createKeyDigest = keyDigest;
        request.requestPolicyVersion = policyVersion;
        request.requestedAmount = amount.value();
        request.reason = reason;
        request.status = Status.PENDING;
        request.createdAt = createdAt;
        return request;
    }

    public void approve(UUID admin, Money amount, long policyVersion, String reason, Instant at, UUID event) {
        resolve(Status.APPROVED, admin, reason, at);
        approvedAmount = Money.positive(amount.value()).value();
        decisionPolicyVersion = policyVersion;
        eventId = event;
    }

    public void reject(UUID admin, String reason, Instant at) {
        resolve(Status.REJECTED, admin, reason, at);
    }

    private void resolve(Status decision, UUID admin, String reason, Instant at) {
        if (status != Status.PENDING || at.isBefore(createdAt)) {
            throw new IllegalStateException("Funding request cannot be resolved");
        }
        status = decision;
        decidedBy = admin;
        decisionReason = reason;
        decidedAt = at;
    }
}
