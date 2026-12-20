package com.apexbank.modules.dashboard.infrastructure;

import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.dashboard.application.CustomerDashboard.AccountSummary;
import com.apexbank.modules.dashboard.application.CustomerDashboard.AmountsDue;
import com.apexbank.modules.dashboard.application.CustomerDashboard.CardSummary;
import com.apexbank.modules.dashboard.application.CustomerDashboard.Due;
import com.apexbank.modules.dashboard.application.CustomerDashboard.LoanSummary;
import com.apexbank.modules.dashboard.application.CustomerDashboard.Product;
import com.apexbank.modules.dashboard.application.CustomerDashboard.UpiSummary;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class CustomerDashboardReadStore {
    private static final String OWNED_ACCOUNTS = """
            WITH owned_accounts AS (
                SELECT id, account_type, right(account_number, 4) AS last_four, balance,
                       CASE WHEN status = 'SUSPENDED' AND suspended_until <= :asOf THEN 'ACTIVE'
                            WHEN status = 'CLOSURE_COOLING' AND closure_cooling_ends_at <= :asOf THEN 'CLOSED'
                            ELSE status END AS effective_status
                FROM account WHERE customer_id = :owner AND status <> 'CLOSED'
            )
            """;
    private static final String OWNED_CARDS = """
            cards AS (
                SELECT id, status, expires_at, last_four, outstanding_amount, credit_balance
                FROM credit_card WHERE customer_id = :owner AND status <> 'CLOSED'
            )
            """;
    private static final String OWNED_LOANS = """
            loans AS (
                SELECT id, outstanding_principal, late_charge_days, overdue_fee
                FROM loan WHERE customer_id = :owner AND status = 'ACTIVE'
            )
            """;
    // Collectible matches billing's remaining principal plus remaining charges after allocations.
    private static final String CARD_DUES = """
            card_dues AS (
                SELECT b.credit_card_id AS product_id, b.id, b.due_date, b.remaining_principal + b.remaining_charges AS amount
                FROM credit_card_billing_cycle b JOIN cards c ON c.id = b.credit_card_id
                WHERE b.billed_at IS NOT NULL AND (b.remaining_principal > 0 OR b.remaining_charges > 0)
            )
            """;
    // The servicing workflow settles an EMI as a unit. Its contractual late fee starts on the stored policy day.
    private static final String LOAN_DUES = """
            loan_dues AS (
                SELECT e.loan_id AS product_id, e.id, e.due_date, e.installment_number,
                       e.amount + CASE WHEN e.due_date + l.late_charge_days <= :today THEN l.overdue_fee ELSE 0 END AS amount
                FROM loan_emi e JOIN loans l ON l.id = e.loan_id
                WHERE e.status IN ('PENDING', 'OVERDUE')
            )
            """;
    private static final String TOTALS = """
            SELECT product_id,
                   coalesce(sum(amount) FILTER (WHERE due_date < :today), 0.00) AS overdue_amount,
                   coalesce(sum(amount) FILTER (WHERE due_date >= :today), 0.00) AS non_overdue_amount
            FROM %s GROUP BY product_id
            """;
    private final JdbcClient jdbc;

    public List<AccountSummary> accounts(UUID owner, Instant asOf) {
        return jdbc.sql(OWNED_ACCOUNTS + """
                SELECT a.id, a.account_type, a.last_four, a.effective_status,
                       CASE WHEN a.effective_status = 'ACTIVE' THEN a.balance END AS available_balance,
                       u.id IS NOT NULL AS primary_for_default_upi
                FROM owned_accounts a
                LEFT JOIN upi u ON u.customer_id = :owner AND u.account_id = a.id
                    AND u.type = 'DEFAULT_PHONE' AND u.status = 'ACTIVE'
                WHERE a.effective_status <> 'CLOSED'
                """).param("owner", owner).param("asOf", asOf.atOffset(ZoneOffset.UTC))
                .query((row, index) -> {
                    UUID id = row.getObject("id", UUID.class);
                    return new AccountSummary(id, AccountType.valueOf(row.getString("account_type")),
                            row.getString("effective_status"), "****" + row.getString("last_four"),
                            row.getBoolean("primary_for_default_upi"), row.getBigDecimal("available_balance"),
                            "/api/v1/accounts/" + id);
                }).list();
    }

    public UpiSummary upi(UUID owner, Instant asOf) {
        return jdbc.sql(OWNED_ACCOUNTS + """
                SELECT (array_agg(a.id) FILTER (WHERE u.type = 'DEFAULT_PHONE' AND a.effective_status <> 'CLOSED'))[1] AS default_account_id,
                       coalesce(bool_or(a.effective_status = 'ACTIVE') FILTER (WHERE u.type = 'DEFAULT_PHONE'), false) AS default_available,
                       count(*) FILTER (WHERE u.type = 'CUSTOM' AND a.effective_status = 'ACTIVE') AS available_custom_count
                FROM upi u JOIN owned_accounts a ON a.id = u.account_id
                WHERE u.customer_id = :owner AND u.status = 'ACTIVE'
                """).param("owner", owner).param("asOf", asOf.atOffset(ZoneOffset.UTC))
                .query((row, index) -> new UpiSummary(row.getObject("default_account_id", UUID.class),
                        row.getBoolean("default_available"), row.getLong("available_custom_count"), "/api/v1/upis")).single();
    }

    public List<CardSummary> cards(UUID owner, Instant asOf, LocalDate today) {
        return jdbc.sql("WITH " + OWNED_CARDS + ", " + CARD_DUES + ", totals AS (" + TOTALS.formatted("card_dues") + ") " + """
                SELECT c.id AS product_id, c.last_four, c.outstanding_amount, c.credit_balance,
                       CASE WHEN c.expires_at <= :asOf THEN 'EXPIRED' ELSE c.status END AS effective_status,
                       coalesce(t.overdue_amount, 0.00) AS overdue_amount, coalesce(t.non_overdue_amount, 0.00) AS non_overdue_amount,
                       b.id, b.due_date, b.amount, b.due_date < :today AS overdue
                FROM cards c LEFT JOIN totals t ON t.product_id = c.id
                LEFT JOIN (
                    SELECT DISTINCT ON (product_id) product_id, id, due_date, amount FROM card_dues
                    ORDER BY product_id, due_date, id
                ) b ON b.product_id = c.id
                ORDER BY c.id
                """).param("owner", owner).param("asOf", asOf.atOffset(ZoneOffset.UTC)).param("today", today)
                .query((row, index) -> {
                    UUID id = row.getObject("product_id", UUID.class);
                    return new CardSummary(id, row.getString("effective_status"), "************" + row.getString("last_four"),
                            row.getBigDecimal("outstanding_amount"), row.getBigDecimal("credit_balance"), amounts(row),
                            due(row, Product.CREDIT_CARD), productPath(Product.CREDIT_CARD, id));
                }).list();
    }

    public List<LoanSummary> loans(UUID owner, LocalDate today) {
        return jdbc.sql("WITH " + OWNED_LOANS + ", " + LOAN_DUES + ", totals AS (" + TOTALS.formatted("loan_dues") + ") " + """
                SELECT l.id AS product_id, l.outstanding_principal,
                       coalesce(t.overdue_amount, 0.00) AS overdue_amount, coalesce(t.non_overdue_amount, 0.00) AS non_overdue_amount,
                       e.id, e.due_date, e.amount, false AS overdue
                FROM loans l LEFT JOIN totals t ON t.product_id = l.id
                LEFT JOIN (
                    SELECT DISTINCT ON (product_id) product_id, id, due_date, amount FROM loan_dues
                    WHERE due_date >= :today ORDER BY product_id, installment_number
                ) e ON e.product_id = l.id
                ORDER BY l.id
                """).param("owner", owner).param("today", today)
                .query((row, index) -> {
                    UUID id = row.getObject("product_id", UUID.class);
                    return new LoanSummary(id, row.getBigDecimal("outstanding_principal"), amounts(row),
                            due(row, Product.LOAN), productPath(Product.LOAN, id));
                }).list();
    }

    public List<Due> nearestDues(UUID owner, LocalDate today) {
        return jdbc.sql("WITH " + OWNED_CARDS + ", " + CARD_DUES + ", " + OWNED_LOANS + ", " + LOAN_DUES + """
                , next_payable_emi AS (
                    SELECT DISTINCT ON (product_id) product_id, id, due_date, amount
                    FROM loan_dues ORDER BY product_id, installment_number
                )
                SELECT product, product_id, id, due_date, amount, due_date < :today AS overdue
                FROM (
                    SELECT 'CREDIT_CARD' AS product, product_id, id, due_date, amount FROM card_dues
                    UNION ALL
                    SELECT 'LOAN', product_id, id, due_date, amount FROM next_payable_emi
                ) obligations
                ORDER BY due_date, product COLLATE "C", product_id, id LIMIT 3
                """).param("owner", owner).param("today", today)
                .query((row, index) -> due(row, Product.valueOf(row.getString("product")))).list();
    }

    private static AmountsDue amounts(ResultSet row) throws SQLException {
        return new AmountsDue(row.getBigDecimal("overdue_amount"), row.getBigDecimal("non_overdue_amount"));
    }

    private static Due due(ResultSet row, Product product) throws SQLException {
        UUID id = row.getObject("id", UUID.class);
        if (id == null) {
            return null;
        }
        UUID productId = row.getObject("product_id", UUID.class);
        String collection = product == Product.CREDIT_CARD ? "/billing-cycles/" : "/emis/";
        return new Due(product, productId, id, row.getObject("due_date", LocalDate.class), row.getBigDecimal("amount"),
                row.getBoolean("overdue"), productPath(product, productId) + collection + id);
    }

    private static String productPath(Product product, UUID id) {
        return (product == Product.CREDIT_CARD ? "/api/v1/credit-cards/" : "/api/v1/loans/") + id;
    }
}
