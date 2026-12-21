package com.apexbank.modules.organization.infrastructure.persistence;

import com.apexbank.modules.organization.application.query.ManagerDashboardViews.WorkItem;
import com.apexbank.modules.organization.application.query.ManagerDashboardViews.WorkType;
import com.apexbank.modules.organization.application.query.OrganizationQueries.PageRequest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class ManagerWorkQueueReadStore {
    // Status, expiry and route belong to each decision workflow. Approval-only product checks
    // stay in the write path because the Manager can still reject these requests.
    private static final String PENDING = """
            WITH active_accounts AS (
                SELECT id, customer_id, account_type FROM account
                WHERE branch_id = :branch AND (status = 'ACTIVE' OR (status = 'SUSPENDED' AND suspended_until <= :now))
            ), pending(type, id, customer_id, status, created_at, valid_till) AS (
                SELECT 'ACCOUNT_CLOSURE', r.id, r.customer_id, r.status, r.created_at, r.valid_till
                FROM account_closure_request r JOIN account a ON a.id = r.account_id AND a.customer_id = r.customer_id
                WHERE a.branch_id = :branch AND r.status = 'PENDING'
                UNION ALL
                SELECT 'BRANCH_TRANSFER', r.id, r.customer_id, r.status, r.created_at, r.valid_till
                FROM branch_transfer_request r
                WHERE (r.source_branch_id = :branch AND r.status = 'PENDING_CURRENT_BRANCH_APPROVAL')
                   OR (r.destination_branch_id = :branch AND r.status = 'PENDING_DESTINATION_BRANCH_APPROVAL')
                UNION ALL
                SELECT 'CREDIT_CARD_APPLICATION', r.id, r.customer_id, r.status, r.created_at, r.valid_till
                FROM credit_card_application r WHERE r.branch_id = :branch AND r.status = 'APPLICATION'
                UNION ALL
                SELECT 'CREDIT_CARD_LIMIT', r.id, r.customer_id, r.status, r.created_at, r.valid_till
                FROM card_limit_request r JOIN credit_card c ON c.id = r.credit_card_id AND c.customer_id = r.customer_id
                WHERE coalesce(r.reviewed_branch_id, r.live_review_branch_id, r.submitted_branch_id) = :branch
                  AND coalesce(c.limit_review_branch_id, c.issuance_branch_id) = :branch AND r.status = 'PENDING'
                UNION ALL
                SELECT 'DEBIT_CARD_LIMIT', r.id, r.customer_id, r.status, r.created_at, r.valid_till
                FROM card_limit_request r JOIN active_accounts a ON a.id = r.account_id AND a.customer_id = r.customer_id
                JOIN debit_card c ON c.id = r.debit_card_id AND c.account_id = a.id
                JOIN bank_configuration cfg ON cfg.id = 1
                WHERE r.status = 'PENDING' AND c.status = 'ACTIVE' AND c.expires_at > :now
                  AND CASE a.account_type WHEN 'SAVINGS' THEN cfg.debit_card_policy ->> 'savingsEligible' = 'true'
                          WHEN 'CURRENT' THEN cfg.debit_card_policy ->> 'currentEligible' = 'true' END
                UNION ALL
                SELECT 'LOAN_APPLICATION', r.id, r.customer_id, r.status, r.created_at, coalesce(r.offer_valid_till, r.valid_till)
                FROM loan_application r WHERE coalesce(r.review_branch_id, r.branch_id) = :branch AND r.status = 'PENDING_REVIEW'
                UNION ALL
                SELECT 'PROFILE_CHANGE', r.id, r.customer_id, r.status, r.created_at, r.valid_till
                FROM customer_profile_change_request r JOIN customer c ON c.id = r.customer_id
                JOIN user_account u ON u.id = c.user_account_id AND u.role = 'CUSTOMER' AND u.status = 'ACTIVE'
                WHERE r.branch_id = :branch AND r.status = 'PENDING' AND r.created_at <= :now
                  AND EXISTS (SELECT FROM active_accounts a WHERE a.customer_id = r.customer_id)
                  AND NOT EXISTS (SELECT FROM employee e WHERE e.user_account_id = u.id)
            )
            """;
    private static final String ROWS = """
             FROM pending WHERE valid_till > CASE WHEN type = 'ACCOUNT_CLOSURE' THEN :closureCutoff ELSE :now END
            """;
    private static final String SELECT = "SELECT type, id, customer_id, status, created_at, valid_till";
    private static final String ORDER = " ORDER BY created_at, type, id";

    private final JdbcClient jdbc;

    public Map<WorkType, Long> counts(UUID branch, Instant now, Instant closureCutoff) {
        var counts = new EnumMap<WorkType, Long>(WorkType.class);
        for (WorkType type : WorkType.values()) {
            counts.put(type, 0L);
        }
        bind("SELECT type, count(*) AS total" + ROWS + " GROUP BY type", branch, now, closureCutoff)
                .query((row, index) -> Map.entry(WorkType.valueOf(row.getString("type")), row.getLong("total")))
                .list().forEach(entry -> counts.put(entry.getKey(), entry.getValue()));
        return Collections.unmodifiableMap(counts);
    }

    public List<WorkItem> items(UUID branch, Instant now, Instant closureCutoff, WorkType type, PageRequest page) {
        return map(bind(SELECT + ROWS + " AND (CAST(:type AS text) IS NULL OR type = :type)"
                + ORDER + " LIMIT :limit OFFSET :offset", branch, now, closureCutoff).param("type", type == null ? null : type.name())
                .param("limit", page.pageSize()).param("offset", page.offset()), branch);
    }

    public List<WorkItem> forCustomer(UUID branch, UUID customer, Instant now, Instant closureCutoff) {
        return map(bind(SELECT + ROWS + " AND customer_id = :customer" + ORDER, branch, now, closureCutoff)
                .param("customer", customer), branch);
    }

    private List<WorkItem> map(JdbcClient.StatementSpec query, UUID branch) {
        return query.query((row, index) -> {
            WorkType type = WorkType.valueOf(row.getString("type"));
            UUID id = row.getObject("id", UUID.class);
            return new WorkItem(type, id, branch, row.getObject("customer_id", UUID.class), row.getString("status"),
                    row.getObject("created_at", OffsetDateTime.class).toInstant(),
                    row.getObject("valid_till", OffsetDateTime.class).toInstant(), type.detailPath(branch, id));
        }).list();
    }

    private JdbcClient.StatementSpec bind(String sql, UUID branch, Instant now, Instant closureCutoff) {
        return jdbc.sql(PENDING + sql).param("branch", branch).param("now", now.atOffset(ZoneOffset.UTC))
                .param("closureCutoff", closureCutoff.atOffset(ZoneOffset.UTC));
    }
}
