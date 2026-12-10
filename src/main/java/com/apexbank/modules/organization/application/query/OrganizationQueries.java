package com.apexbank.modules.organization.application.query;

import java.util.List;

public final class OrganizationQueries {
    private OrganizationQueries() {}

    public record PageRequest(int page, int pageSize, boolean ascending) {
        public long offset() {
            return (long) page * pageSize;
        }

        public <T> OrganizationViews.Page<T> result(List<T> items, long total) {
            long pages = total == 0 ? 0 : (total - 1) / pageSize + 1;
            return new OrganizationViews.Page<>(List.copyOf(items), page, pageSize, total, pages);
        }
    }

    public enum BranchSort { branchCode, name, status, createdAt, updatedAt }

    public enum ManagerSort { employeeNumber, fullName, userId, createdAt }

    public enum AssignmentSort { assignedAt, endedAt }

    public enum AssignmentFilter { ASSIGNED, UNASSIGNED }

    public record BranchQuery(PageRequest page, String status, String search, BranchSort sort) {}

    public record ManagerQuery(PageRequest page, String status, String search, ManagerSort sort,
                               AssignmentFilter assignment) {}

    public record AssignmentQuery(PageRequest page, String status, AssignmentSort sort) {}
}
