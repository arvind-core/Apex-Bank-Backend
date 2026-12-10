package com.apexbank.modules.organization.domain.branch;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

@Entity
@Table(name = "branch_manager_assignment")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class BranchManagerAssignment {
    public enum Status { ACTIVE, ENDED }

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.TIME)
    @Column(updatable = false)
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID branchId;

    @Column(nullable = false, updatable = false)
    private UUID managerId;

    @Column(nullable = false, updatable = false)
    private Instant assignedAt;

    private Instant endedAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    public static BranchManagerAssignment start(UUID branchId, UUID managerId, Instant assignedAt) {
        BranchManagerAssignment assignment = new BranchManagerAssignment();
        assignment.branchId = Objects.requireNonNull(branchId, "Branch is required");
        assignment.managerId = Objects.requireNonNull(managerId, "Manager is required");
        assignment.assignedAt = Objects.requireNonNull(assignedAt, "Assignment time is required");
        assignment.status = Status.ACTIVE;
        return assignment;
    }

    public void end(Instant when) {
        if (status != Status.ACTIVE) {
            throw new IllegalStateException("Assignment has already ended");
        }
        if (Objects.requireNonNull(when, "End time is required").isBefore(assignedAt)) {
            throw new IllegalArgumentException("Assignment cannot end before it starts");
        }
        endedAt = when;
        status = Status.ENDED;
    }
}
