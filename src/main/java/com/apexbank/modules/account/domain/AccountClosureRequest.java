package com.apexbank.modules.account.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

@Entity
@Table(name = "account_closure_request")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AccountClosureRequest {
    public enum Status { PENDING, APPROVED, REJECTED }

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.TIME)
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID accountId;

    @Column(nullable = false, updatable = false)
    private UUID customerId;

    @Column(columnDefinition = "text", updatable = false)
    private String reason;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false, updatable = false)
    private Instant validTill;

    private UUID reviewedBy;
    private Instant reviewedAt;

    @Column(columnDefinition = "text")
    private String reviewReason;

    public static AccountClosureRequest request(Account account, String reason, Instant now, Instant deadline) {
        if (!now.isBefore(deadline)) {
            throw new IllegalArgumentException("Closure request deadline must be in the future");
        }
        var request = new AccountClosureRequest();
        request.accountId = account.getId();
        request.customerId = account.getCustomerId();
        request.reason = reason;
        request.status = Status.PENDING;
        request.createdAt = now;
        request.validTill = deadline;
        return request;
    }

    public boolean expiredAt(Instant now) {
        return !now.isBefore(validTill);
    }

    public void decide(boolean approve, UUID managerId, String reason, Instant now) {
        if (status != Status.PENDING || expiredAt(now)) {
            throw new IllegalStateException("Only an active pending closure request can be reviewed");
        }
        status = approve ? Status.APPROVED : Status.REJECTED;
        reviewedBy = managerId;
        reviewedAt = now;
        reviewReason = reason;
    }
}
