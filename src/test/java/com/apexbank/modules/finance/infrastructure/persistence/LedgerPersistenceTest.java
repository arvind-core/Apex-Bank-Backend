package com.apexbank.modules.finance.infrastructure.persistence;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.finance.domain.ledger.EntrySide;
import com.apexbank.modules.finance.domain.ledger.LedgerEntry;
import com.apexbank.shared.money.Money;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class LedgerPersistenceTest {
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void seedsExactlyTheZeroBalanceSystemPositionsWithoutEntries() {
        assertThat(jdbc.sql("SELECT account_code FROM ledger_account WHERE balance = 0 ORDER BY account_code")
                .query(String.class).list()).containsExactly("ACCOUNT_OPENING_EXPENSE", "CARD_PURCHASE_BACKING", "CENTRAL_FUNDING",
                        "CREDIT_CARD_RECEIVABLES", "CREDIT_CARD_REPAYMENT_BACKING", "CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY",
                        "FEE_INCOME", "INTEREST_INCOME", "LOAN_FEE_BACKING", "LOAN_INTEREST_INCOME", "LOAN_RECEIVABLES",
                        "MERCHANT_SETTLEMENT_CLEARING", "REWARDS_EXPENSE", "REWARDS_LIABILITY",
                        "SYSTEM_CAPITAL", "TRANSFER_FEE_BACKING");
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_account").query(Long.class).single()).isEqualTo(16);
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entry").query(Long.class).single()).isZero();
    }

    @Test
    void rejectsNegativeCentralBalanceAndDuplicateOrChangedAccountCode() {
        assertThatThrownBy(() -> jdbc.sql("UPDATE ledger_account SET balance = -0.01 WHERE account_code = 'CENTRAL_FUNDING'")
                .update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE ledger_account SET account_code = 'OTHER' WHERE account_code = 'CENTRAL_FUNDING'
                """).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO ledger_account
                SELECT :id, account_code, account_name, account_type, status, balance, created_at, updated_at
                FROM ledger_account WHERE account_code = 'CENTRAL_FUNDING'
                """).param("id", UUID.randomUUID()).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void immutableBalancedEntriesCanBeFlushedAndRolledBack() {
        UUID event = UUID.randomUUID();
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            insertEvent(event);
            Instant now = Instant.now();
            Money amount = Money.positive(BigDecimal.ONE);
            entityManager.persist(new LedgerEntry(event, account("CENTRAL_FUNDING"), EntrySide.DEBIT, amount, now));
            entityManager.persist(new LedgerEntry(event, account("SYSTEM_CAPITAL"), EntrySide.CREDIT, amount, now));
            entityManager.flush();
            jdbc.sql("SET CONSTRAINTS balanced_financial_transaction, balanced_ledger_entry IMMEDIATE").update();
            assertThat(jdbc.sql("SELECT count(*) FROM ledger_entry WHERE financial_transaction_id = :id")
                    .param("id", event).query(Long.class).single()).isEqualTo(2);
            assertThatThrownBy(() -> jdbc.sql("DELETE FROM ledger_entry WHERE financial_transaction_id = :id")
                    .param("id", event).update()).isInstanceOf(DataIntegrityViolationException.class);
            tx.setRollbackOnly();
        });
        assertThat(jdbc.sql("SELECT id FROM financial_transaction WHERE id = :id")
                .param("id", event).query(UUID.class).optional()).isEmpty();
    }

    @Test
    void rejectsCommitOfSuccessfulEventWithoutBalancedEntries() {
        UUID event = UUID.randomUUID();
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> insertEvent(event)))
                .hasRootCauseInstanceOf(java.sql.SQLException.class)
                .hasStackTraceContaining("Invalid ledger totals for financial outcome");
        assertThat(jdbc.sql("SELECT id FROM financial_transaction WHERE id = :id")
                .param("id", event).query(UUID.class).optional()).isEmpty();
    }

    @Test
    void rejectsInvalidEntrySideAmountAndUnknownAccount() {
        UUID central = account("CENTRAL_FUNDING");
        rejectsEntry(central, "INCREASE", BigDecimal.ONE);
        rejectsEntry(central, "DEBIT", BigDecimal.ZERO);
        rejectsEntry(UUID.randomUUID(), "DEBIT", BigDecimal.ONE);
    }

    private void rejectsEntry(UUID account, String side, BigDecimal amount) {
        var template = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> template.executeWithoutResult(tx -> {
            UUID event = UUID.randomUUID();
            insertEvent(event);
            jdbc.sql("INSERT INTO ledger_entry VALUES (:id, :tx, :account, :side, :amount, now())")
                    .param("id", UUID.randomUUID()).param("tx", event).param("account", account)
                    .param("side", side).param("amount", amount).update();
        })).isInstanceOf(DataIntegrityViolationException.class);
    }

    private void insertEvent(UUID event) {
        jdbc.sql("""
                INSERT INTO financial_transaction
                    (id, transaction_reference, transaction_type, status, amount, transaction_at, created_at)
                VALUES (:id, :reference, 'CENTRAL_FUND_INJECTION', 'SUCCESS', 1.00, now(), now())
                """).param("id", event).param("reference", event.toString()).update();
    }

    private UUID account(String code) {
        return jdbc.sql("SELECT id FROM ledger_account WHERE account_code = :code")
                .param("code", code).query(UUID.class).single();
    }
}
