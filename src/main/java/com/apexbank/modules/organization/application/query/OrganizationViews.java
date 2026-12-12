package com.apexbank.modules.organization.application.query;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OrganizationViews {
    private OrganizationViews() {}

    public record Page<T>(List<T> items, int page, int pageSize, long totalElements, long totalPages) {}

    public record Location(String address) {}

    public record BranchSummary(UUID branchId, String branchCode, String ifsc, String name, String status) {}

    public record ManagerSummary(UUID managerId, String employeeNumber, String fullName, String employeeStatus) {}

    public record BranchView(UUID branchId, String branchCode, String ifsc, String name, Location location, String status,
                             ManagerSummary currentManager, BigDecimal branchFunds, BigDecimal customerDepositPosition,
                             Instant createdAt, Instant updatedAt, Instant financialPositionAt) {}

    public record CurrentManager(ManagerSummary currentManager) {}

    public record BranchAssignment(UUID assignmentId, ManagerSummary manager, String status,
                                   Instant assignedAt, Instant endedAt) {}

    public record ManagerAssignment(UUID assignmentId, BranchSummary branch, String status,
                                    Instant assignedAt, Instant endedAt) {}

    public record ManagerView(UUID managerId, String userId, String employeeNumber, String fullName,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String email, String employeeStatus,
                              String accountStatus, Instant createdAt, Instant updatedAt, Instant deactivationDeadline,
                              List<BranchSummary> currentBranches, int assignmentCount) {}

    public record AssignedBranches(List<BranchSummary> branches) {}
}
