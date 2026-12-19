package com.apexbank.modules.account.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class BranchTransferRequest {
    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Kolkata");
    public static final LocalTime WINDOW_OPEN = LocalTime.of(2, 0);
    public static final LocalTime WINDOW_CLOSE = LocalTime.of(4, 0);

    public enum Status {
        PENDING_CURRENT_BRANCH_APPROVAL, PENDING_DESTINATION_BRANCH_APPROVAL, CANCELLED,
        REJECTED, SCHEDULED, PROCESSING, COMPLETED, FAILED
    }

    public enum Outcome { SOURCE_REJECTED, DESTINATION_REJECTED, CANCELLED_BY_CUSTOMER, RELOCATED, INELIGIBLE }

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.TIME)
    @Column(updatable = false)
    private UUID id;

    @Column(updatable = false)
    private UUID customerId;
    @Column(updatable = false)
    private UUID accountId;
    @Column(updatable = false)
    private UUID sourceBranchId;
    @Column(updatable = false)
    private UUID destinationBranchId;
    @Column(updatable = false)
    private long validityPolicyVersion;
    @Column(updatable = false)
    private String reason;
    @Column(updatable = false)
    private Instant createdAt;
    @Column(updatable = false)
    private Instant validTill;

    @Enumerated(EnumType.STRING)
    private Status status;
    private UUID sourceManagerId;
    private UUID sourceAssignmentId;
    private Instant sourceReviewedAt;
    private String sourceReviewReason;
    private UUID destinationManagerId;
    private UUID destinationAssignmentId;
    private Instant destinationReviewedAt;
    private String destinationReviewReason;
    private Instant scheduledAt;
    private Instant resolvedAt;
    @Enumerated(EnumType.STRING)
    private Outcome outcome;

    public static BranchTransferRequest submit(Account account, UUID destination, String reason, Instant now,
                                                Instant validTill, long policyVersion) {
        var request = new BranchTransferRequest();
        request.accountId = account.getId();
        request.customerId = account.getCustomerId();
        request.sourceBranchId = account.getBranchId();
        request.destinationBranchId = destination;
        request.reason = reason;
        request.createdAt = now;
        request.validTill = validTill;
        request.validityPolicyVersion = policyVersion;
        request.status = Status.PENDING_CURRENT_BRANCH_APPROVAL;
        return request;
    }

    public boolean awaitingApproval() {
        return status == Status.PENDING_CURRENT_BRANCH_APPROVAL || status == Status.PENDING_DESTINATION_BRANCH_APPROVAL;
    }

    public UUID reviewBranch() {
        return switch (status) {
            case PENDING_CURRENT_BRANCH_APPROVAL -> sourceBranchId;
            case PENDING_DESTINATION_BRANCH_APPROVAL -> destinationBranchId;
            default -> null;
        };
    }

    public boolean cancellableAt(Instant now) {
        return awaitingApproval() && now.isBefore(validTill);
    }

    public void review(UUID branch, UUID manager, UUID assignment, boolean approve, String note, Instant now) {
        if (!cancellableAt(now) || !branch.equals(reviewBranch())
                || (!approve && note == null)
                || (approve && status == Status.PENDING_DESTINATION_BRANCH_APPROVAL && manager.equals(sourceManagerId))) {
            throw new IllegalStateException("Invalid branch transfer review");
        }
        if (status == Status.PENDING_CURRENT_BRANCH_APPROVAL) {
            sourceManagerId = manager;
            sourceAssignmentId = assignment;
            sourceReviewedAt = now;
            sourceReviewReason = note;
            if (approve) {
                status = Status.PENDING_DESTINATION_BRANCH_APPROVAL;
            } else {
                resolve(Status.REJECTED, Outcome.SOURCE_REJECTED, now);
            }
            return;
        }
        destinationManagerId = manager;
        destinationAssignmentId = assignment;
        destinationReviewedAt = now;
        destinationReviewReason = note;
        if (approve) {
            status = Status.SCHEDULED;
            scheduledAt = nextWindow(now);
        } else {
            resolve(Status.REJECTED, Outcome.DESTINATION_REJECTED, now);
        }
    }

    public void cancel(Instant now) {
        if (!cancellableAt(now)) {
            throw new IllegalStateException("Branch transfer request cannot be cancelled");
        }
        resolve(Status.CANCELLED, Outcome.CANCELLED_BY_CUSTOMER, now);
    }

    public boolean dueAt(Instant now) {
        return (status == Status.SCHEDULED || status == Status.PROCESSING) && !now.isBefore(scheduledAt);
    }

    public void deferMissedWindow(Instant now) {
        if (!dueAt(now) || now.isBefore(windowEnd(scheduledAt))) {
            throw new IllegalStateException("Only a missed window can be rescheduled");
        }
        status = Status.SCHEDULED;
        scheduledAt = nextWindow(now);
    }

    public void beginProcessing(Instant now) {
        if (!dueAt(now) || !now.isBefore(windowEnd(scheduledAt))) {
            throw new IllegalStateException("Migration requires an open execution window");
        }
        status = Status.PROCESSING;
    }

    public void finish(boolean relocated, Instant now) {
        if (status != Status.PROCESSING || now.isBefore(scheduledAt) || !now.isBefore(windowEnd(scheduledAt))) {
            throw new IllegalStateException("Migration outcome requires active processing within its window");
        }
        resolve(relocated ? Status.COMPLETED : Status.FAILED, relocated ? Outcome.RELOCATED : Outcome.INELIGIBLE, now);
    }

    public static Instant windowEnd(Instant opening) {
        return opening.atZone(BUSINESS_ZONE).toLocalDate().atTime(WINDOW_CLOSE).atZone(BUSINESS_ZONE).toInstant();
    }

    private void resolve(Status result, Outcome code, Instant now) {
        status = result;
        resolvedAt = now;
        outcome = code;
    }

    public static Instant nextWindow(Instant after) {
        var dateTime = after.atZone(BUSINESS_ZONE);
        var opening = dateTime.toLocalDate().atTime(WINDOW_OPEN).atZone(BUSINESS_ZONE);
        return (dateTime.isBefore(opening) ? opening : opening.plusDays(1)).toInstant();
    }
}
