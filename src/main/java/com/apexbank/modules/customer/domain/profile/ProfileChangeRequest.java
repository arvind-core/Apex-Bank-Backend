package com.apexbank.modules.customer.domain.profile;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "customer_profile_change_request")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ProfileChangeRequest {
    @Id
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID customerId;

    @Column(nullable = false)
    private UUID branchId;

    @Column(nullable = false, updatable = false)
    private long validityPolicyVersion;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, updatable = false, columnDefinition = "jsonb")
    private ProfileChanges proposedChanges;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, updatable = false, columnDefinition = "jsonb")
    private ProfileChanges originalValues;

    @Column(nullable = false, updatable = false, length = 500)
    private String reason;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false, updatable = false)
    private Instant validTill;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    private UUID reviewManagerId;
    private UUID reviewAssignmentId;
    private Instant decidedAt;

    @Column(length = 500)
    private String decisionReason;

    public static ProfileChangeRequest submit(UUID customer, UUID branch, long policyVersion, ProfileChanges changes,
                                              ProfileChanges original, String reason, Instant now, Instant validTill) {
        var request = new ProfileChangeRequest();
        request.id = UUID.randomUUID();
        request.customerId = customer;
        request.branchId = branch;
        request.validityPolicyVersion = policyVersion;
        request.proposedChanges = changes;
        request.originalValues = original;
        request.reason = reason;
        request.createdAt = now;
        request.validTill = validTill;
        request.status = Status.PENDING;
        return request;
    }

    public boolean expiredAt(Instant now) {
        return status == Status.PENDING && !now.isBefore(validTill);
    }

    public void decide(boolean approved, UUID manager, UUID assignment, String reason, Instant now) {
        if (status != Status.PENDING || expiredAt(now) || now.isBefore(createdAt)) {
            throw new IllegalStateException("The profile change is outside its review window.");
        }
        status = approved ? Status.APPROVED : Status.REJECTED;
        reviewManagerId = manager;
        reviewAssignmentId = assignment;
        decisionReason = reason;
        decidedAt = now;
    }

    public enum Status { PENDING, APPROVED, REJECTED }
}
