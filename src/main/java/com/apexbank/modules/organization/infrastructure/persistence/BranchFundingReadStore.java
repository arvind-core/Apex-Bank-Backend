package com.apexbank.modules.organization.infrastructure.persistence;

import com.apexbank.modules.organization.application.funding.BranchFundingViews.Page;
import com.apexbank.modules.organization.application.funding.BranchFundingViews.Query;
import com.apexbank.modules.organization.application.funding.BranchFundingViews.Request;
import com.apexbank.modules.organization.domain.funding.BranchFundingRequest.Status;
import com.apexbank.shared.config.ApexBankProperties;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class BranchFundingReadStore {
    private static final String SELECT = """
            SELECT r.id, r.branch_id, r.requested_amount, r.reason, r.status, r.request_policy_version,
                   r.created_at, r.approved_amount, r.decision_reason, r.decided_at, r.decision_policy_version,
                   r.manager_id, r.decided_by, f.transaction_reference
            FROM branch_funding_request r LEFT JOIN financial_transaction f ON f.id = r.event_id
            """;
    private static final String FILTERS = """
             WHERE (CAST(:branch AS uuid) IS NULL OR r.branch_id = :branch)
               AND (CAST(:status AS varchar) IS NULL OR r.status = :status)
               AND (CAST(:fromTime AS timestamptz) IS NULL OR r.created_at >= :fromTime)
               AND (CAST(:toTime AS timestamptz) IS NULL OR r.created_at < :toTime)
            """;
    private final JdbcClient jdbc;
    private final ApexBankProperties properties;

    public Optional<Request> find(UUID branchId, UUID requestId, boolean admin) {
        return jdbc.sql(SELECT + """
                WHERE r.id = :id AND (CAST(:branch AS uuid) IS NULL OR r.branch_id = :branch)
                """).param("id", requestId).param("branch", branchId)
                .query((row, index) -> map(row, admin)).optional();
    }

    public Page list(UUID branchId, Query query, boolean admin) {
        var zone = properties.businessTimeZone();
        OffsetDateTime from = query.from() == null ? null : query.from().atStartOfDay(zone).toOffsetDateTime();
        OffsetDateTime to = query.to() == null ? null : query.to().plusDays(1).atStartOfDay(zone).toOffsetDateTime();
        String status = query.status() == null ? null : query.status().name();
        long total = filters("SELECT count(*) FROM branch_funding_request r" + FILTERS, branchId, status, from, to)
                .query(Long.class).single();
        String order = query.ascending() ? " ORDER BY r.created_at ASC, r.id ASC" : " ORDER BY r.created_at DESC, r.id DESC";
        var items = filters(SELECT + FILTERS + order + " LIMIT :limit OFFSET :offset", branchId, status, from, to)
                .param("limit", query.pageSize()).param("offset", (long) query.page() * query.pageSize())
                .query((row, index) -> map(row, admin)).list();
        long pages = total == 0 ? 0 : (total - 1) / query.pageSize() + 1;
        return new Page(items, query.page(), query.pageSize(), total, pages);
    }

    public Optional<UUID> branchOf(UUID requestId) {
        return jdbc.sql("SELECT branch_id FROM branch_funding_request WHERE id = :id")
                .param("id", requestId).query(UUID.class).optional();
    }

    public boolean hasPending(UUID branchId) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM branch_funding_request WHERE branch_id = :branch AND status = 'PENDING')
                """).param("branch", branchId).query(Boolean.class).single();
    }

    public boolean usedCreateKey(UUID managerId, String digest) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM branch_funding_request WHERE manager_id = :manager AND create_key_digest = :digest)
                """).param("manager", managerId).param("digest", digest).query(Boolean.class).single();
    }

    private JdbcClient.StatementSpec filters(String sql, UUID branch, String status, OffsetDateTime from, OffsetDateTime to) {
        return jdbc.sql(sql).param("branch", branch).param("status", status).param("fromTime", from).param("toTime", to);
    }

    private static Request map(ResultSet row, boolean admin) throws SQLException {
        return new Request(row.getObject("id", UUID.class), row.getObject("branch_id", UUID.class),
                row.getBigDecimal("requested_amount"), "INR", row.getString("reason"), Status.valueOf(row.getString("status")),
                row.getLong("request_policy_version"), time(row, "created_at"), row.getBigDecimal("approved_amount"),
                row.getString("decision_reason"), time(row, "decided_at"), row.getObject("decision_policy_version", Long.class),
                admin ? row.getObject("manager_id", UUID.class) : null, admin ? row.getObject("decided_by", UUID.class) : null,
                row.getString("transaction_reference"));
    }

    private static Instant time(ResultSet row, String column) throws SQLException {
        var time = row.getObject(column, OffsetDateTime.class);
        return time == null ? null : time.toInstant();
    }
}
