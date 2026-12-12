package com.apexbank.modules.account.support;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/** Independent PostgreSQL reconciliation for the account opening end-to-end test. */
public final class OpeningReconciliation {
    private final JdbcClient jdbc;

    public OpeningReconciliation(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public State state(UUID branchId) {
        return jdbc.sql("""
                SELECT (SELECT balance FROM ledger_account WHERE account_code = 'CENTRAL_FUNDING') AS central,
                    (SELECT balance FROM ledger_account WHERE account_code = 'SYSTEM_CAPITAL') AS capital,
                    (SELECT sum(balance) FROM ledger_account WHERE account_type = 'ASSET') AS assets,
                    a.balance AS branch_funds, p.customer_deposit_position AS deposits,
                    (SELECT count(*) FROM account) AS accounts,
                    (SELECT count(*) FROM financial_transaction WHERE status = 'SUCCESS') AS successful_events,
                    (SELECT count(*) FROM ledger_entry) AS ledger_entries,
                    (SELECT count(*) FROM central_ledger_movement) AS central_movements,
                    (SELECT count(*) FROM branch_financial_movement) AS branch_movements,
                    (SELECT count(*) FROM transaction_account_effect) AS account_effects,
                    (SELECT count(*) FROM account_opening_result) AS receipts,
                    (SELECT count(*) FROM audit_log WHERE action = 'ACCOUNT_CREATION') AS opening_audits,
                    (SELECT count(*) FROM upi WHERE type = 'DEFAULT_PHONE' AND status = 'ACTIVE') AS active_phone_upis
                FROM branch_financial_position p JOIN ledger_account a ON a.id = p.funding_account_id
                WHERE p.branch_id = :branch
                """).param("branch", branchId).query((row, n) -> new State(row.getBigDecimal("central"),
                row.getBigDecimal("capital"), row.getBigDecimal("assets"), row.getBigDecimal("branch_funds"),
                row.getBigDecimal("deposits"), row.getLong("accounts"), row.getLong("successful_events"),
                row.getLong("ledger_entries"), row.getLong("central_movements"), row.getLong("branch_movements"),
                row.getLong("account_effects"), row.getLong("receipts"), row.getLong("opening_audits"),
                row.getLong("active_phone_upis"))).single();
    }

    public void verify() {
        assertThat(jdbc.sql("""
                SELECT a.account_code FROM ledger_account a LEFT JOIN ledger_entry e ON e.ledger_account_id = a.id
                GROUP BY a.id HAVING a.balance <> coalesce(sum(
                    CASE WHEN (a.account_type IN ('ASSET', 'EXPENSE')) = (e.entry_type = 'DEBIT')
                    THEN e.amount ELSE -e.amount END
                ), 0)
                """).query(String.class).list()).as("Ledger balances versus signed journal entries").isEmpty();
        assertThat(jdbc.sql("""
                SELECT a.id FROM account a LEFT JOIN transaction_account_effect e ON e.account_id = a.id
                GROUP BY a.id HAVING a.balance <> coalesce(sum(
                    CASE WHEN e.direction = 'CREDIT' THEN e.amount ELSE -e.amount END
                ), 0)
                """).query(UUID.class).list()).as("Account balances versus account effects").isEmpty();
        assertThat(jdbc.sql("""
                SELECT p.branch_id
                FROM branch_financial_position p
                JOIN ledger_account funds ON funds.id = p.funding_account_id
                LEFT JOIN ledger_account backing ON backing.account_code = 'CUSTOMER_DEPOSIT_BACKING:' || p.branch_id
                LEFT JOIN ledger_account liability ON liability.account_code = 'CUSTOMER_DEPOSIT_LIABILITY:' || p.branch_id
                LEFT JOIN (
                    SELECT branch_id, sum(balance) AS total FROM account GROUP BY branch_id
                ) accounts ON accounts.branch_id = p.branch_id
                LEFT JOIN (
                    SELECT branch_id, sum(CASE WHEN direction = 'INCREASE' THEN amount ELSE -amount END) AS total
                    FROM branch_financial_movement WHERE position_type = 'BRANCH_FUNDS' GROUP BY branch_id
                ) operating ON operating.branch_id = p.branch_id
                WHERE p.customer_deposit_position <> coalesce(accounts.total, 0)
                    OR p.customer_deposit_position <> coalesce(backing.balance, 0)
                    OR p.customer_deposit_position <> coalesce(liability.balance, 0)
                    OR funds.balance <> coalesce(operating.total, 0)
                """).query(UUID.class).list()).as("Branch operating funds and customer deposits").isEmpty();
        assertThat(jdbc.sql("""
                SELECT f.id FROM financial_transaction f
                WHERE f.transaction_type = 'ACCOUNT_INITIAL_FUNDING' AND f.status = 'FAILED'
                    AND (EXISTS (SELECT FROM ledger_entry e WHERE e.financial_transaction_id = f.id)
                        OR EXISTS (SELECT FROM central_ledger_movement m WHERE m.financial_transaction_id = f.id)
                        OR EXISTS (SELECT FROM branch_financial_movement m WHERE m.financial_transaction_id = f.id)
                        OR EXISTS (SELECT FROM transaction_account_effect e WHERE e.financial_transaction_id = f.id)
                        OR EXISTS (SELECT FROM account_opening_result r WHERE r.financial_transaction_id = f.id)
                        OR EXISTS (SELECT FROM account_opening_funding o WHERE o.financial_transaction_id = f.id
                               AND o.account_id IS NOT NULL))
                """).query(UUID.class).list()).as("Failed openings with financial effects").isEmpty();

        var openings = jdbc.sql("""
                SELECT f.id, o.branch_id, f.amount FROM financial_transaction f
                JOIN account_opening_funding o ON o.financial_transaction_id = f.id
                WHERE f.transaction_type = 'ACCOUNT_INITIAL_FUNDING' AND f.status = 'SUCCESS'
                """).query((row, n) -> new Event(row.getObject("id", UUID.class),
                row.getObject("branch_id", UUID.class), row.getBigDecimal("amount"))).list();
        for (var opening : openings) {
            verifyOpeningJournal(opening);
        }
    }

    public void verifyTransfers() {
        verify();
        assertThat(jdbc.sql("""
                SELECT financial_transaction_id FROM ledger_entry GROUP BY financial_transaction_id
                HAVING sum(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE -amount END) <> 0
                """).query(UUID.class).list()).as("Every journal balances").isEmpty();
        assertThat(jdbc.sql("""
                SELECT p.branch_id FROM branch_financial_position p
                LEFT JOIN branch_financial_movement m ON m.branch_id = p.branch_id
                    AND m.position_type = 'CUSTOMER_DEPOSIT_POSITION'
                GROUP BY p.branch_id
                HAVING p.customer_deposit_position IS DISTINCT FROM
                    coalesce(sum(CASE WHEN m.direction = 'INCREASE' THEN m.amount ELSE -m.amount END), 0)
                """).query(UUID.class).list()).as("Customer deposit positions versus net branch movements").isEmpty();
        BigDecimal recordedFees = jdbc.sql("""
                SELECT coalesce(sum(fee_amount), 0) FROM financial_transaction
                WHERE transaction_type = 'ACCOUNT_TRANSFER' AND status = 'SUCCESS'
                """).query(BigDecimal.class).single();
        assertThat(jdbc.sql("""
                SELECT balance FROM ledger_account WHERE account_code IN ('TRANSFER_FEE_BACKING', 'FEE_INCOME')
                """).query(BigDecimal.class).list()).hasSize(2)
                .allSatisfy(balance -> assertThat(balance).isEqualByComparingTo(recordedFees));
        assertThat(jdbc.sql("""
                SELECT f.id FROM financial_transaction f
                WHERE f.transaction_type = 'ACCOUNT_TRANSFER' AND (
                    EXISTS (SELECT FROM central_ledger_movement m WHERE m.financial_transaction_id = f.id)
                    OR EXISTS (SELECT FROM branch_financial_movement m
                        WHERE m.financial_transaction_id = f.id AND (m.position_type = 'BRANCH_FUNDS' OR f.status = 'FAILED'))
                    OR (f.status = 'FAILED' AND (
                        EXISTS (SELECT FROM transaction_account_effect e WHERE e.financial_transaction_id = f.id)
                        OR EXISTS (SELECT FROM ledger_entry e WHERE e.financial_transaction_id = f.id)
                    ))
                )
                """).query(UUID.class).list()).as("Failed and operating position effects").isEmpty();
    }

    private void verifyOpeningJournal(Event opening) {
        var journal = jdbc.sql("""
                SELECT e.entry_type, a.account_code, e.amount
                FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
                WHERE e.financial_transaction_id = :id
                """).param("id", opening.id()).query((row, n) -> new Line(row.getString("entry_type"),
                row.getString("account_code"), row.getBigDecimal("amount"))).list();
        String branch = opening.branchId().toString();
        BigDecimal amount = opening.amount();
        assertThat(journal).containsExactlyInAnyOrderElementsOf(List.of(
                new Line("CREDIT", "CENTRAL_FUNDING", amount),
                new Line("DEBIT", "CUSTOMER_DEPOSIT_BACKING:" + branch, amount),
                new Line("DEBIT", "ACCOUNT_OPENING_EXPENSE", amount),
                new Line("CREDIT", "CUSTOMER_DEPOSIT_LIABILITY:" + branch, amount)));
        assertThat(jdbc.sql("""
                SELECT previous_balance - resulting_balance FROM central_ledger_movement
                WHERE financial_transaction_id = :id
                """).param("id", opening.id()).query(BigDecimal.class).single()).isEqualByComparingTo(amount);
    }

    private record Event(UUID id, UUID branchId, BigDecimal amount) {}

    private record Line(String direction, String code, BigDecimal amount) {}

    public record State(BigDecimal central, BigDecimal capital, BigDecimal assets, BigDecimal branchFunds,
                        BigDecimal deposits, long accounts, long successfulEvents, long ledgerEntries,
                        long centralMovements, long branchMovements, long accountEffects, long receipts,
                        long openingAudits, long activePhoneUpis) {}
}
