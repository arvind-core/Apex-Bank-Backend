package com.apexbank.modules.finance.application.central;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.finance.domain.money.Money;
import com.apexbank.shared.exception.ApexBankException;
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

@SpringBootTest(properties = "spring.application.name=central-posting-it")
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class CentralLedgerPostingTest {
    @Autowired
    private CentralLedgerPosting posting;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private PlatformTransactionManager manager;

    @Test
    void commitsBalancedEffectsAndRejectsLaterEntries() {
        BigDecimal before = balance("CENTRAL_FUNDING");
        var posted = commit("8.73");
        assertThat(posted.previousBalance().value()).isEqualByComparingTo(before);
        assertThat(posted.resultingBalance().value()).isEqualByComparingTo(before.add(new BigDecimal("8.73")));
        assertThat(jdbc.sql("""
                SELECT a.account_code || ':' || e.entry_type FROM ledger_entry e
                JOIN ledger_account a ON a.id = e.ledger_account_id
                WHERE financial_transaction_id = :id ORDER BY a.account_code
                """).param("id", posted.transactionId()).query(String.class).list())
                .containsExactly("CENTRAL_FUNDING:DEBIT", "SYSTEM_CAPITAL:CREDIT");
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO ledger_entry (id, financial_transaction_id, ledger_account_id, entry_type, amount, entry_at)
                SELECT :entry, :tx, id, 'DEBIT', 1, now() FROM ledger_account WHERE account_code = 'CENTRAL_FUNDING'
                """).param("entry", UUID.randomUUID()).param("tx", posted.transactionId()).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertReconciled();
    }

    @Test
    void surroundingRollbackRemovesEveryEffect() {
        BigDecimal before = balance("CENTRAL_FUNDING");
        var posted = new TransactionTemplate(manager).execute(status -> {
            var result = posting.post(instruction("2.01"));
            assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(before.add(new BigDecimal("2.01")));
            status.setRollbackOnly();
            return result;
        });
        assertThat(jdbc.sql("SELECT id FROM financial_transaction WHERE id = :id")
                .param("id", posted.transactionId()).query(UUID.class).optional()).isEmpty();
        assertThat(jdbc.sql("SELECT financial_transaction_id FROM central_ledger_movement WHERE financial_transaction_id = :id")
                .param("id", posted.transactionId()).query(UUID.class).optional()).isEmpty();
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(before);
        assertReconciled();
    }

    @Test
    void rejectsOverflowAndIneligibleAccountsWithoutChangingPositions() {
        BigDecimal before = balance("CENTRAL_FUNDING");
        BigDecimal room = new BigDecimal("99999999999999999.99").subtract(before);
        assertThatThrownBy(() -> new TransactionTemplate(manager).executeWithoutResult(status -> {
            posting.post(instruction(room.toPlainString()));
            posting.post(instruction("0.01"));
        })).isInstanceOf(ApexBankException.class).hasMessageContaining("supported limits");
        assertThatThrownBy(() -> new TransactionTemplate(manager).executeWithoutResult(status -> {
            jdbc.sql("UPDATE ledger_account SET status = 'INACTIVE' WHERE account_code = 'SYSTEM_CAPITAL'").update();
            posting.post(instruction("1.00"));
        })).isInstanceOf(ApexBankException.class).hasMessageContaining("financial position is unavailable");
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(before);
        assertReconciled();
    }

    @Test
    void overlappingPostingsDoNotLoseUpdates() throws Exception {
        BigDecimal before = balance("CENTRAL_FUNDING");
        var start = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return commit("2.25");
            });
            var second = workers.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return commit("3.75");
            });
            start.countDown();
            var one = first.get(15, TimeUnit.SECONDS);
            var two = second.get(15, TimeUnit.SECONDS);
            assertThat(one.transactionId()).isNotEqualTo(two.transactionId());
            assertThat(one.previousBalance().equals(two.resultingBalance())
                    || two.previousBalance().equals(one.resultingBalance())).isTrue();
        }
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(before.add(new BigDecimal("6.00")));
        assertReconciled();
    }

    private CentralLedgerPosting.PostedInjection commit(String amount) {
        return new TransactionTemplate(manager).execute(status -> posting.post(instruction(amount)));
    }

    private static CentralLedgerPosting.CapitalInjection instruction(String amount) {
        return new CentralLedgerPosting.CapitalInjection(Money.positive(new BigDecimal(amount)), "Posting fixture");
    }

    private BigDecimal balance(String code) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = :code")
                .param("code", code).query(BigDecimal.class).single();
    }

    private void assertReconciled() {
        assertThat(jdbc.sql("""
                SELECT count(*) FROM ledger_account a
                WHERE a.balance <> (SELECT coalesce(sum(CASE
                    WHEN (a.account_type = 'ASSET' AND e.entry_type = 'DEBIT')
                    OR (a.account_type = 'EQUITY' AND e.entry_type = 'CREDIT') THEN e.amount
                    ELSE -e.amount END), 0) FROM ledger_entry e WHERE e.ledger_account_id = a.id)
                """).query(Long.class).single()).isZero();
    }
}
