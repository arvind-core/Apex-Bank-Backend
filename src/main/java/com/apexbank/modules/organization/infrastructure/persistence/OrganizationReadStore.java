package com.apexbank.modules.organization.infrastructure.persistence;

import com.apexbank.modules.organization.application.branch.AccountOpeningBranches.SelectableBranch;
import com.apexbank.modules.organization.application.query.OrganizationQueries.AssignmentQuery;
import com.apexbank.modules.organization.application.query.OrganizationQueries.BranchQuery;
import com.apexbank.modules.organization.application.query.OrganizationQueries.ManagerQuery;
import com.apexbank.modules.organization.application.query.OrganizationQueries.PageRequest;
import com.apexbank.modules.organization.application.query.OrganizationViews.BranchAssignment;
import com.apexbank.modules.organization.application.query.OrganizationViews.BranchSummary;
import com.apexbank.modules.organization.application.query.OrganizationViews.BranchView;
import com.apexbank.modules.organization.application.query.OrganizationViews.Location;
import com.apexbank.modules.organization.application.query.OrganizationViews.ManagerAssignment;
import com.apexbank.modules.organization.application.query.OrganizationViews.ManagerSummary;
import com.apexbank.modules.organization.application.query.OrganizationViews.ManagerView;
import com.apexbank.modules.organization.application.query.OrganizationViews.Page;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OrganizationReadStore {
    private static final String BRANCH_FIELDS = """
            SELECT b.id AS branch_id, b.branch_code, b.ifsc, b.name AS branch_name, b.status AS branch_status
            """;
    private static final String BRANCH_VIEW_FIELDS = """
            , b.address, b.created_at, b.updated_at, e.id AS manager_id, e.employee_number,
              e.full_name, e.status AS employee_status, l.balance AS branch_funds, p.customer_deposit_position,
              greatest(p.updated_at, l.updated_at) AS financial_at
            """;
    private static final String BRANCH_VIEW_FROM = """
            FROM branch b
            JOIN branch_financial_position p ON p.branch_id = b.id
            JOIN ledger_account l ON l.id = p.funding_account_id AND l.branch_id = b.id
            LEFT JOIN employee e ON e.id = b.current_manager_id AND e.user_account_role = 'MANAGER'
            WHERE TRUE
            """;
    private static final String MANAGER_FROM = """
            FROM employee e JOIN user_account u ON u.id = e.user_account_id AND u.role = 'MANAGER'
            WHERE e.user_account_role = 'MANAGER'
            """;
    private static final String MANAGER_FIELDS = """
            SELECT e.id AS manager_id, u.login_id, u.status AS account_status, e.employee_number,
                e.full_name, e.status AS employee_status, e.created_at, e.updated_at, e.deactivation_scheduled_at
            """;
    private static final String CURRENT_ASSIGNMENT = """
            a.status = 'ACTIVE' AND b.status = 'ACTIVE' AND b.current_manager_id = a.manager_id
            """;

    private final JdbcClient jdbc;

    OrganizationReadStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Page<BranchView> listBranches(BranchQuery query) {
        var params = new MapSqlParameterSource();
        var from = new StringBuilder(BRANCH_VIEW_FROM);
        filterStatus(from, params, "b.status", query.status());
        if (query.search() != null) {
            from.append(" AND (strpos(lower(b.branch_code), lower(:search)) > 0"
                    + " OR strpos(lower(b.name), lower(:search)) > 0)");
            params.addValue("search", query.search());
        }
        String sort = switch (query.sort()) {
            case branchCode -> "b.branch_code";
            case name -> "lower(b.name)";
            case status -> "b.status";
            case createdAt -> "b.created_at";
            case updatedAt -> "b.updated_at";
        };
        return page(BRANCH_FIELDS + BRANCH_VIEW_FIELDS, from.toString(), params, query.page(), sort,
                "b.id", OrganizationReadStore::branchView);
    }

    public List<SelectableBranch> listAccountOpeningBranches() {
        // The active state requires both a current assignment and initial funding at commit.
        return jdbc.sql("""
                SELECT id, branch_code, ifsc, name, address
                FROM branch b
                WHERE status = 'ACTIVE' AND NOT EXISTS (
                    SELECT FROM branch_decommission_reservation r WHERE r.branch_id = b.id AND r.is_source
                )
                ORDER BY branch_code COLLATE "C", id
                """).query((row, index) -> new SelectableBranch(uuid(row, "id"), row.getString("branch_code"), row.getString("ifsc"),
                        row.getString("name"), row.getString("address"), true)).list();
    }

    public Optional<BranchView> findBranch(UUID branchId) {
        return jdbc.sql(BRANCH_FIELDS + BRANCH_VIEW_FIELDS + BRANCH_VIEW_FROM + " AND b.id = :branchId")
                .param("branchId", branchId).query(OrganizationReadStore::branchView).optional();
    }

    public Page<BranchAssignment> branchAssignments(UUID branchId, AssignmentQuery query) {
        var params = new MapSqlParameterSource("branchId", branchId);
        var from = new StringBuilder("""
                FROM branch_manager_assignment a JOIN employee e ON e.id = a.manager_id
                WHERE a.branch_id = :branchId
                """);
        filterStatus(from, params, "a.status", query.status());
        return page("""
                SELECT a.id, a.status, a.assigned_at, a.ended_at, e.id AS manager_id,
                    e.employee_number, e.full_name, e.status AS employee_status
                """, from.toString(), params, query.page(), assignmentSort(query), "a.id",
                (row, index) -> new BranchAssignment(uuid(row, "id"), managerSummary(row),
                        row.getString("status"), time(row, "assigned_at"), time(row, "ended_at")));
    }

    public Page<ManagerView> listManagers(ManagerQuery query) {
        var params = new MapSqlParameterSource();
        var from = new StringBuilder(MANAGER_FROM);
        filterStatus(from, params, "e.status", query.status());
        if (query.search() != null) {
            from.append(" AND (strpos(lower(e.employee_number), lower(:search)) > 0"
                    + " OR strpos(lower(e.full_name), lower(:search)) > 0"
                    + " OR strpos(lower(u.login_id), lower(:search)) > 0)");
            params.addValue("search", query.search());
        }
        if (query.assignment() != null) {
            String match = switch (query.assignment()) {
                case ASSIGNED -> " AND EXISTS (";
                case UNASSIGNED -> " AND NOT EXISTS (";
            };
            from.append(match).append("SELECT 1 FROM branch_manager_assignment a JOIN branch b ON b.id = a.branch_id"
                    + " WHERE a.manager_id = e.id AND ").append(CURRENT_ASSIGNMENT).append(')');
        }
        String sort = switch (query.sort()) {
            case employeeNumber -> "e.employee_number";
            case fullName -> "lower(e.full_name)";
            case userId -> "u.login_id";
            case createdAt -> "e.created_at";
        };
        var rows = page(MANAGER_FIELDS + ", NULL AS email ", from.toString(), params, query.page(), sort,
                "e.id", OrganizationReadStore::managerRow);
        var assigned = currentBranches(rows.items().stream().map(ManagerRow::id).toList());
        return query.page().result(rows.items().stream()
                .map(row -> row.view(assigned.getOrDefault(row.id(), List.of()))).toList(), rows.totalElements());
    }

    public Optional<ManagerView> findManager(UUID managerId) {
        return jdbc.sql(MANAGER_FIELDS + ", e.email " + MANAGER_FROM + " AND e.id = :id")
                .param("id", managerId).query(OrganizationReadStore::managerRow).optional()
                .map(row -> row.view(assignedBranches(managerId)));
    }

    public boolean managerExists(UUID managerId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 " + MANAGER_FROM + " AND e.id = :id)")
                .param("id", managerId).query(Boolean.class).single();
    }

    public Page<ManagerAssignment> managerAssignments(UUID managerId, AssignmentQuery query) {
        var params = new MapSqlParameterSource("managerId", managerId);
        var from = new StringBuilder("""
                FROM branch_manager_assignment a JOIN branch b ON b.id = a.branch_id
                WHERE a.manager_id = :managerId
                """);
        filterStatus(from, params, "a.status", query.status());
        return page(BRANCH_FIELDS + ", a.id, a.status, a.assigned_at, a.ended_at ", from.toString(), params,
                query.page(), assignmentSort(query), "a.id", (row, index) -> new ManagerAssignment(uuid(row, "id"),
                        branchSummary(row), row.getString("status"), time(row, "assigned_at"), time(row, "ended_at")));
    }

    public List<BranchSummary> assignedBranches(UUID managerId) {
        return currentBranches(List.of(managerId)).getOrDefault(managerId, List.of());
    }

    public boolean hasBranchScope(UUID managerId, UUID branchId) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM branch_manager_assignment a JOIN branch b ON b.id = a.branch_id
                    WHERE a.manager_id = :managerId AND b.id = :branchId AND
                """ + CURRENT_ASSIGNMENT + ")")
                .param("managerId", managerId).param("branchId", branchId).query(Boolean.class).single();
    }

    private Map<UUID, List<BranchSummary>> currentBranches(List<UUID> managerIds) {
        if (managerIds.isEmpty()) {
            return Map.of();
        }
        var rows = jdbc.sql(BRANCH_FIELDS + """
                , a.manager_id FROM branch_manager_assignment a JOIN branch b ON b.id = a.branch_id
                WHERE a.manager_id IN (:ids) AND
                """ + CURRENT_ASSIGNMENT + " ORDER BY b.branch_code, b.id")
                .param("ids", managerIds).query((row, index) -> new AssignedBranch(
                        uuid(row, "manager_id"), branchSummary(row))).list();
        Map<UUID, List<BranchSummary>> byManager = new HashMap<>();
        rows.forEach(row -> byManager.computeIfAbsent(row.managerId(), id -> new ArrayList<>()).add(row.branch()));
        byManager.replaceAll((id, items) -> List.copyOf(items));
        return byManager;
    }

    private <T> Page<T> page(String select, String from, MapSqlParameterSource params, PageRequest page,
                             String sort, String tieBreaker, RowMapper<T> mapper) {
        long count = jdbc.sql("SELECT count(*) " + from).paramSource(params).query(Long.class).single();
        if (page.offset() >= count) {
            return page.result(List.of(), count);
        }
        params.addValue("limit", page.pageSize()).addValue("offset", page.offset());
        String direction = page.ascending() ? " ASC" : " DESC";
        var rows = jdbc.sql(select + from + " ORDER BY " + sort + direction + " NULLS LAST, " + tieBreaker
                + direction + " LIMIT :limit OFFSET :offset").paramSource(params).query(mapper).list();
        return page.result(rows, count);
    }

    private static void filterStatus(StringBuilder from, MapSqlParameterSource params, String column, String status) {
        if (status != null) {
            from.append(" AND ").append(column).append(" = :status");
            params.addValue("status", status);
        }
    }

    private static String assignmentSort(AssignmentQuery query) {
        return switch (query.sort()) {
            case assignedAt -> "a.assigned_at";
            case endedAt -> "a.ended_at";
        };
    }

    private static BranchView branchView(ResultSet row, int index) throws SQLException {
        var branch = branchSummary(row);
        return new BranchView(branch.branchId(), branch.branchCode(), branch.ifsc(), branch.name(),
                new Location(row.getString("address")), branch.status(), managerSummary(row),
                row.getBigDecimal("branch_funds"), row.getBigDecimal("customer_deposit_position"),
                time(row, "created_at"), time(row, "updated_at"), time(row, "financial_at"));
    }

    private static BranchSummary branchSummary(ResultSet row) throws SQLException {
        return new BranchSummary(uuid(row, "branch_id"), row.getString("branch_code"), row.getString("ifsc"),
                row.getString("branch_name"), row.getString("branch_status"));
    }

    private static ManagerSummary managerSummary(ResultSet row) throws SQLException {
        UUID id = uuid(row, "manager_id");
        return id == null ? null : new ManagerSummary(id, row.getString("employee_number"),
                row.getString("full_name"), row.getString("employee_status"));
    }

    private static ManagerRow managerRow(ResultSet row, int index) throws SQLException {
        return new ManagerRow(uuid(row, "manager_id"), row.getString("login_id"), row.getString("employee_number"),
                row.getString("full_name"), row.getString("email"), row.getString("employee_status"),
                row.getString("account_status"), time(row, "created_at"), time(row, "updated_at"),
                time(row, "deactivation_scheduled_at"));
    }

    private static UUID uuid(ResultSet row, String column) throws SQLException {
        return row.getObject(column, UUID.class);
    }

    private static Instant time(ResultSet row, String column) throws SQLException {
        var value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private record AssignedBranch(UUID managerId, BranchSummary branch) {}

    private record ManagerRow(UUID id, String userId, String employeeNumber, String fullName, String email,
                              String employeeStatus, String accountStatus, Instant createdAt, Instant updatedAt,
                              Instant deactivationDeadline) {
        ManagerView view(List<BranchSummary> branches) {
            return new ManagerView(id, userId, employeeNumber, fullName, email, employeeStatus, accountStatus,
                    createdAt, updatedAt, deactivationDeadline, branches, branches.size());
        }
    }
}
