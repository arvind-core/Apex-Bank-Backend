package com.apexbank.modules.organization.infrastructure.persistence;

import com.apexbank.modules.organization.application.query.ManagerCustomerViews.*;
import com.apexbank.modules.organization.application.query.OrganizationQueries.PageRequest;
import com.apexbank.modules.organization.application.query.OrganizationViews.Page;
import com.apexbank.modules.organization.application.query.ReadManagerCustomers.ActivityQuery;
import com.apexbank.modules.organization.application.query.ReadManagerCustomers.ActivityType;
import com.apexbank.shared.config.ApexBankProperties;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class ManagerCustomerReadStore {
    private static final String CURRENT_ACCOUNTS = """
            WITH current_accounts AS (
                SELECT id, customer_id, account_type, right(account_number, 4) AS last_four,
                       CASE WHEN status = 'SUSPENDED' AND suspended_until <= :now THEN 'ACTIVE'
                            ELSE status END AS effective_status
                FROM account
                WHERE branch_id = :branch AND status <> 'CLOSED'
                  AND (status <> 'CLOSURE_COOLING' OR closure_cooling_ends_at > :now)
                  AND (CAST(:customer AS uuid) IS NULL OR customer_id = :customer)
            )
            """;
    private static final String CUSTOMERS = CURRENT_ACCOUNTS + """
            , scoped_customers AS (
                SELECT customer_id, count(*) AS account_count,
                       count(*) FILTER (WHERE effective_status = 'ACTIVE') AS active_account_count
                FROM current_accounts GROUP BY customer_id
            )
            """;
    private static final String CUSTOMER_ROWS = """
            FROM scoped_customers a JOIN customer c ON c.id = a.customer_id
            JOIN user_account u ON u.id = c.user_account_id
            """;
    private static final String PROFILE = """
            SELECT c.id, c.full_name, u.login_id, u.status, a.account_count, a.active_account_count
            """;
    private static final String SEARCH = """
            WHERE (CAST(:search AS text) IS NULL OR c.full_name ILIKE :prefix ESCAPE '!' OR u.login_id = :search)
            """;

    // Posting guards reconcile each effect to the deposit-liability line on the same side.
    // That immutable journal account identifies the branch even after relocation or closure.
    // A same-branch transfer has two liability lines even when no branch movement is recorded.
    private static final String ACTIVITY_ROWS = """
            FROM transaction_account_effect e
            JOIN financial_transaction f ON f.id = e.financial_transaction_id
            JOIN account a ON a.id = e.account_id
            JOIN transaction_party p ON p.financial_transaction_id = f.id AND p.party_type = 'ACCOUNT'
                AND p.party_reference = e.account_id::text
            WHERE f.status = 'SUCCESS' AND f.transaction_type IN (:types)
              AND EXISTS (
                  SELECT FROM ledger_entry j JOIN ledger_account l ON l.id = j.ledger_account_id
                  WHERE l.account_code = :liability AND j.financial_transaction_id = f.id
                    AND j.entry_type = e.direction AND j.amount = e.amount
              )
              AND (CAST(:customer AS uuid) IS NULL OR a.customer_id = :customer)
              AND (CAST(:account AS uuid) IS NULL OR a.id = :account)
              AND (CAST(:start AS timestamptz) IS NULL OR f.transaction_at >= :start)
              AND (CAST(:end AS timestamptz) IS NULL OR f.transaction_at < :end)
            """;
    private static final List<String> ACTIVITY_TYPES = Arrays.stream(ActivityType.values()).map(Enum::name).toList();

    private final JdbcClient jdbc;
    private final ApexBankProperties properties;

    public Page<Customer> customers(UUID branch, String search, PageRequest page, Instant now) {
        String prefix = search == null ? null : search.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        String rows = CUSTOMER_ROWS + SEARCH;
        long total = search(CUSTOMERS + "SELECT count(*) " + rows, branch, search, prefix, now).query(Long.class).single();
        String direction = page.ascending() ? " ASC" : " DESC";
        var items = search(CUSTOMERS + PROFILE + rows + " ORDER BY lower(c.full_name)" + direction
                        + ", c.id" + direction + " LIMIT :limit OFFSET :offset", branch, search, prefix, now)
                .param("limit", page.pageSize()).param("offset", page.offset())
                .query((row, index) -> profile(row)).list();
        return page.result(items, total);
    }

    public Optional<Customer> customer(UUID branch, UUID customer, Instant now) {
        return scope(CUSTOMERS + PROFILE + CUSTOMER_ROWS, branch, customer, now)
                .query((row, index) -> profile(row)).optional();
    }

    public List<Account> accounts(UUID branch, UUID customer, Instant now) {
        return scope(CURRENT_ACCOUNTS + "SELECT id, account_type, effective_status, last_four FROM current_accounts ORDER BY id",
                branch, customer, now).query((row, index) -> new Account(row.getObject("id", UUID.class),
                        row.getString("account_type"), row.getString("effective_status"),
                        "****" + row.getString("last_four"))).list();
    }

    public List<PendingReference> pendingReferences(UUID branch, UUID customer, Instant now) {
        // Ownership matches the existing review routes. The caller has already established discovery scope.
        return scope(CURRENT_ACCOUNTS + """
                , pending(type, id, status, created_at, path) AS (
                    SELECT 'ACCOUNT_CLOSURE', r.id, r.status, r.created_at, 'account-closure-requests'
                    FROM account_closure_request r JOIN current_accounts a ON a.id = r.account_id
                    WHERE r.customer_id = :customer AND r.status = 'PENDING' AND r.valid_till > :now
                    UNION ALL
                    SELECT 'BRANCH_TRANSFER', r.id, r.status, r.created_at, 'branch-transfer-requests'
                    FROM branch_transfer_request r
                    WHERE r.customer_id = :customer AND r.valid_till > :now
                      AND ((r.source_branch_id = :branch AND r.status = 'PENDING_CURRENT_BRANCH_APPROVAL')
                        OR (r.destination_branch_id = :branch AND r.status = 'PENDING_DESTINATION_BRANCH_APPROVAL'))
                    UNION ALL
                    SELECT 'PROFILE_CHANGE', id, status, created_at, 'profile-change-requests'
                    FROM customer_profile_change_request
                    WHERE customer_id = :customer AND branch_id = :branch AND status = 'PENDING' AND valid_till > :now
                    UNION ALL
                    SELECT 'LOAN_APPLICATION', id, status, created_at, 'loan-applications'
                    FROM loan_application
                    WHERE customer_id = :customer AND coalesce(review_branch_id, branch_id) = :branch
                      AND status = 'PENDING_REVIEW' AND coalesce(offer_valid_till, valid_till) > :now
                    UNION ALL
                    SELECT 'CREDIT_CARD_APPLICATION', id, status, created_at, 'credit-card-applications'
                    FROM credit_card_application
                    WHERE customer_id = :customer AND branch_id = :branch AND status = 'APPLICATION' AND valid_till > :now
                    UNION ALL
                    SELECT 'DEBIT_CARD_LIMIT', r.id, r.status, r.created_at, 'debit-card-limit-requests'
                    FROM card_limit_request r JOIN current_accounts a ON a.id = r.account_id
                    WHERE r.customer_id = :customer AND r.debit_card_id IS NOT NULL AND r.status = 'PENDING' AND r.valid_till > :now
                    UNION ALL
                    SELECT 'CREDIT_CARD_LIMIT', id, status, created_at, 'card-limit-requests'
                    FROM card_limit_request
                    WHERE customer_id = :customer AND credit_card_id IS NOT NULL AND status = 'PENDING' AND valid_till > :now
                      AND coalesce(reviewed_branch_id, live_review_branch_id, submitted_branch_id) = :branch
                )
                SELECT type, id, status, path FROM pending ORDER BY created_at, type, id
                """, branch, customer, now).query((row, index) -> {
            UUID id = row.getObject("id", UUID.class);
            return new PendingReference(row.getString("type"), id, row.getString("status"),
                    "/api/v1/manager/branches/" + branch + "/" + row.getString("path") + "/" + id);
        }).list();
    }

    public Page<Activity> activity(UUID branch, ActivityQuery query) {
        var page = query.page();
        long total = activity("SELECT count(*) " + ACTIVITY_ROWS, branch, query).query(Long.class).single();
        String direction = page.ascending() ? " ASC" : " DESC";
        var items = activity("""
                SELECT e.id, f.transaction_reference, f.transaction_type, a.customer_id, e.account_id,
                       right(p.display_snapshot, 4) AS last_four, e.direction, e.amount, f.transaction_at
                """ + ACTIVITY_ROWS + " ORDER BY f.transaction_at" + direction + ", e.id" + direction
                    + " LIMIT :limit OFFSET :offset", branch, query)
                .param("limit", page.pageSize()).param("offset", page.offset())
                .query((row, index) -> new Activity(row.getObject("id", UUID.class), row.getString("transaction_reference"),
                        row.getString("transaction_type"), row.getObject("customer_id", UUID.class),
                        row.getObject("account_id", UUID.class), "****" + row.getString("last_four"),
                        row.getString("direction"), row.getBigDecimal("amount"),
                        row.getObject("transaction_at", OffsetDateTime.class).toInstant())).list();
        return page.result(items, total);
    }

    private JdbcClient.StatementSpec activity(String sql, UUID branch, ActivityQuery query) {
        var zone = properties.businessTimeZone();
        var start = query.from() == null ? null : query.from().atStartOfDay(zone).toOffsetDateTime();
        var end = query.until() == null ? null : query.until().plusDays(1).atStartOfDay(zone).toOffsetDateTime();
        return jdbc.sql(sql).param("liability", "CUSTOMER_DEPOSIT_LIABILITY:" + branch)
                .param("types", query.type() == null ? ACTIVITY_TYPES : List.of(query.type().name()))
                .param("customer", query.customerId()).param("account", query.accountId())
                .param("start", start).param("end", end);
    }

    private JdbcClient.StatementSpec search(String sql, UUID branch, String search, String prefix, Instant now) {
        return scope(sql, branch, null, now).param("search", search).param("prefix", prefix);
    }

    private JdbcClient.StatementSpec scope(String sql, UUID branch, UUID customer, Instant now) {
        return jdbc.sql(sql).param("branch", branch).param("customer", customer).param("now", now.atOffset(ZoneOffset.UTC));
    }

    private static Customer profile(ResultSet row) throws SQLException {
        return new Customer(row.getObject("id", UUID.class), row.getString("full_name"), row.getString("login_id"),
                row.getLong("account_count"), row.getLong("active_account_count"), row.getString("status"));
    }
}
