package com.apexbank.modules.finance.application.dashboard;

import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard.Dates;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard.Window;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Status;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Type;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ReadFinancialActivity {
    // Use the same relation for branch filtering and for display. Its input is either
    // the date/status/type candidates or the already bounded page.
    private static final String PARTICIPANTS = """
            SELECT e.id AS event_id, m.branch_id
            FROM %1$s e JOIN branch_financial_movement m ON m.financial_transaction_id = e.id
            UNION ALL
            SELECT e.id, a.branch_id
            FROM %1$s e JOIN ledger_entry j ON j.financial_transaction_id = e.id
            JOIN ledger_account a ON a.id = j.ledger_account_id AND a.account_type = 'LIABILITY'
                AND a.branch_id IS NOT NULL
            WHERE e.transaction_type = 'ACCOUNT_TRANSFER' AND e.status = 'SUCCESS'
            UNION ALL
            SELECT e.id, b.id
            FROM %1$s e JOIN transaction_party t ON t.financial_transaction_id = e.id AND t.transfer_role IS NOT NULL
            JOIN branch b ON b.ifsc = t.account_ifsc_snapshot
            WHERE e.transaction_type = 'ACCOUNT_TRANSFER' AND e.status = 'FAILED'
            UNION ALL
            SELECT e.id, x.branch_id
            FROM %1$s e JOIN loan_payment r ON r.financial_transaction_id = e.id
            CROSS JOIN LATERAL (VALUES (r.source_branch_id), (r.servicing_branch_id)) x(branch_id)
            UNION ALL
            SELECT e.id, o.branch_id
            FROM %1$s e JOIN account_opening_funding o ON o.financial_transaction_id = e.id
            UNION ALL
            SELECT e.id, r.branch_id
            FROM %1$s e JOIN branch_funding_attempt a ON a.financial_transaction_id = e.id
            JOIN branch_funding_request r ON r.id = a.request_id
            """;
    private static final String BRANCH_FILTER = """
            WHERE c.id IN (SELECT event_id FROM (
            """ + PARTICIPANTS.formatted("candidates") + ") evidence WHERE branch_id = :branch)";
    private static final String PAGE_DETAILS = """
            , branches AS (
                SELECT event_id, array_agg(DISTINCT branch_id ORDER BY branch_id) AS branch_ids
                FROM (
            """ + PARTICIPANTS.formatted("selected") + """
                ) evidence GROUP BY event_id
            )
            SELECT f.transaction_reference, p.transaction_type, p.status, p.transaction_at, f.amount,
                   b.branch_ids, r.servicing_branch_id, a.request_id AS funding_request_id,
                   d.id AS decommission_operation_id, d.source_branch_id AS decommission_source_branch_id
            FROM selected p
            JOIN financial_transaction f ON f.id = p.id
            LEFT JOIN branches b ON b.event_id = p.id
            LEFT JOIN loan_payment r ON r.financial_transaction_id = p.id
            LEFT JOIN branch_funding_attempt a ON a.financial_transaction_id = p.id
            LEFT JOIN branch_decommission_settlement funds ON funds.funds_event_id = p.id
            LEFT JOIN branch_decommission_settlement deposits ON deposits.deposits_event_id = p.id
            LEFT JOIN branch_decommission d ON d.id = coalesce(funds.operation_id, deposits.operation_id)
            """;

    private final CurrentIdentityService identities;
    private final JdbcClient jdbc;
    private final Clock clock;

    public Page list(AuthenticatedIdentity actor, Query query) {
        identities.requireEligibleAdmin(actor);
        Instant asOf = clock.instant();
        Window window = query.dates().resolve(asOf);
        var params = new MapSqlParameterSource("start", window.start()).addValue("end", window.end())
                .addValue("status", query.status().name());
        var source = new StringBuilder("""
                WITH candidates AS (
                    SELECT f.id, f.transaction_type, f.status, f.transaction_at
                    FROM financial_transaction f
                    WHERE f.status = :status AND f.transaction_at >= :start AND f.transaction_at < :end
                """);
        if (query.type() != null) {
            source.append(" AND f.transaction_type = :type");
            params.addValue("type", query.type().name());
        }
        source.append("), matched AS (SELECT c.id, c.transaction_type, c.status, c.transaction_at FROM candidates c ");
        if (query.branchId() != null) {
            requireBranch(query.branchId());
            source.append(BRANCH_FILTER);
            params.addValue("branch", query.branchId());
        }
        source.append(") ");
        String scope = source.toString();
        long total = jdbc.sql(scope + "SELECT count(*) FROM matched").paramSource(params).query(Long.class).single();
        long offset = (long) query.page() * query.pageSize();
        List<Item> items = offset >= total ? List.of() : page(scope, params, query, offset);
        long pages = total == 0 ? 0 : (total - 1) / query.pageSize() + 1;
        return new Page(asOf, window, items, query.page(), query.pageSize(), total, pages);
    }

    private void requireBranch(UUID branch) {
        if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM branch WHERE id = :branch)")
                .param("branch", branch).query(Boolean.class).single()) {
            throw new ApexBankException("BRANCH_NOT_FOUND", HttpStatus.NOT_FOUND, "Branch not found.");
        }
    }

    private List<Item> page(String scope, MapSqlParameterSource params, Query query, long offset) {
        params.addValue("limit", query.pageSize()).addValue("offset", offset);
        String sort = query.sort() == Sort.ASCENDING ? " ASC" : " DESC";
        String sql = scope + """
                , selected AS MATERIALIZED (
                    SELECT id, transaction_type, status, transaction_at FROM matched
                    ORDER BY transaction_at
                """ + sort + ", id" + sort + " LIMIT :limit OFFSET :offset)" + PAGE_DETAILS
                + " ORDER BY p.transaction_at" + sort + ", p.id" + sort;
        return jdbc.sql(sql).paramSource(params).query((row, index) -> item(row)).list();
    }

    private static Item item(ResultSet row) throws SQLException {
        Type type = Type.valueOf(row.getString("transaction_type"));
        List<UUID> branches = branches(row);
        var kind = switch (type) {
            case CENTRAL_FUND_INJECTION, BRANCH_INITIAL_FUNDING, BRANCH_FUNDING_APPROVAL, BRANCH_FUNDS_RETURN,
                    BRANCH_DEPOSIT_CONSOLIDATION, ACCOUNT_BRANCH_RELOCATION -> Kind.ADMINISTRATIVE_ACCOUNTING;
            case ACCOUNT_INITIAL_FUNDING, ACCOUNT_TRANSFER, DEBIT_CARD_PURCHASE, CREDIT_CARD_PURCHASE,
                    CREDIT_CARD_PAYMENT, CREDIT_CARD_ASSESSMENT, CREDIT_CARD_REWARD_EARN, CREDIT_CARD_REWARD_REDEEM,
                    CREDIT_CARD_REWARD_EXPIRY, CREDIT_CARD_CREDIT_SETTLEMENT, LOAN_DISBURSEMENT, LOAN_PAYMENT ->
                    Kind.CUSTOMER_ACTIVITY;
        };
        var attribution = branches.isEmpty() ? switch (type) {
            case CENTRAL_FUND_INJECTION, CREDIT_CARD_PURCHASE, CREDIT_CARD_ASSESSMENT, CREDIT_CARD_REWARD_EARN,
                    CREDIT_CARD_REWARD_REDEEM, CREDIT_CARD_REWARD_EXPIRY -> Attribution.BANK_ONLY;
            default -> Attribution.UNAVAILABLE;
        } : Attribution.BRANCH;
        return new Item(row.getString("transaction_reference"), type,
                row.getObject("transaction_at", OffsetDateTime.class).toInstant(), "INR", row.getBigDecimal("amount"),
                Status.valueOf(row.getString("status")), kind, attribution, branches,
                row.getObject("servicing_branch_id", UUID.class), row.getObject("funding_request_id", UUID.class),
                row.getObject("decommission_operation_id", UUID.class), row.getObject("decommission_source_branch_id", UUID.class));
    }

    private static List<UUID> branches(ResultSet row) throws SQLException {
        var array = row.getArray("branch_ids");
        if (array == null) {
            return List.of();
        }
        try {
            return Arrays.stream((Object[]) array.getArray()).map(UUID.class::cast).toList();
        } finally {
            array.free();
        }
    }

    public enum Sort { ASCENDING, DESCENDING }
    public enum Kind { ADMINISTRATIVE_ACCOUNTING, CUSTOMER_ACTIVITY }
    public enum Attribution { BRANCH, BANK_ONLY, UNAVAILABLE }

    public record Query(Dates dates, Type type, UUID branchId, Status status, int page, int pageSize, Sort sort) {
        public Query {
            if (page < 0 || page > 1000 || pageSize < 1 || pageSize > 100) {
                throw invalid();
            }
        }

        public static ApexBankException invalid() {
            return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid financial activity filters.");
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Item(String transactionReference, Type transactionType, Instant transactionAt, String currency,
                       BigDecimal amount, Status status, Kind kind, Attribution branchAttribution, List<UUID> branchIds,
                       UUID servicingBranchId, UUID fundingRequestId, UUID decommissionOperationId,
                       UUID decommissionSourceBranchId) {}

    public record Page(Instant asOf, Window window, List<Item> items, int page, int pageSize, long totalElements,
                       long totalPages) {}
}
