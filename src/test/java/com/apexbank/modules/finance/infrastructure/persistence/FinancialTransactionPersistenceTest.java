package com.apexbank.modules.finance.infrastructure.persistence;

import java.time.Instant;
import java.util.UUID;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.finance.domain.money.Money;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction;
import com.apexbank.modules.finance.domain.transaction.TransactionParty;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
class FinancialTransactionPersistenceTest {
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void persistsHistoricalPartySnapshotAndRollsBackBothRows() {
        UUID id = UUID.randomUUID();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            persistEventAndParty(id);
            assertThat(jdbc.sql("SELECT display_snapshot FROM transaction_party WHERE financial_transaction_id = :id")
                    .param("id", id).query(String.class).single()).isEqualTo("Central Ledger");
            status.setRollbackOnly();
        });
        assertThat(jdbc.sql("SELECT id FROM financial_transaction WHERE id = :id")
                .param("id", id).query(UUID.class).optional()).isEmpty();
        assertThat(jdbc.sql("SELECT id FROM transaction_party WHERE financial_transaction_id = :id")
                .param("id", id).query(UUID.class).optional()).isEmpty();
    }

    @Test
    void finalizedRowsRejectChangesAndLaterParties() {
        UUID id = UUID.randomUUID();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> persistEventAndParty(id));

        assertThatThrownBy(() -> jdbc.sql("UPDATE financial_transaction SET remark = 'changed' WHERE id = :id")
                .param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM financial_transaction WHERE id = :id")
                .param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM transaction_party WHERE financial_transaction_id = :id")
                .param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO transaction_party VALUES (:party, :tx, 'CENTRAL_LEDGER', 'OTHER', 'Other')
                """).param("party", UUID.randomUUID()).param("tx", id).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(id.toString(), "SUCCESS", "1"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "NaN", "100000000000000000.00"})
    void rejectsInvalidDatabaseAmounts(String amount) {
        assertThatThrownBy(() -> insert(UUID.randomUUID().toString(), "SUCCESS", amount))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void rejectsInvalidStatusAndMissingReference() {
        assertThatThrownBy(() -> insert(UUID.randomUUID().toString(), "PENDING", "1"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(null, "SUCCESS", "1"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private void persistEventAndParty(UUID id) {
        Instant now = Instant.now();
        var event = new FinancialTransaction(id, id.toString(), FinancialTransaction.Type.CENTRAL_FUND_INJECTION,
                FinancialTransaction.Status.FAILED, Money.positive(java.math.BigDecimal.ONE), now, now,
                null, "Fixture outcome");
        entityManager.persist(event);
        entityManager.flush();
        entityManager.persist(new TransactionParty(event, TransactionParty.Type.CENTRAL_LEDGER,
                "CENTRAL_FUNDING", "Central Ledger"));
        entityManager.flush();
    }

    private void insert(String reference, String status, String amount) {
        jdbc.sql("""
                INSERT INTO financial_transaction
                    (id, transaction_reference, transaction_type, status, amount, transaction_at, created_at)
                VALUES (:id, :reference, 'CENTRAL_FUND_INJECTION', :status, CAST(:amount AS numeric), now(), now())
                """).param("id", UUID.randomUUID()).param("reference", reference, java.sql.Types.VARCHAR)
                .param("status", status).param("amount", amount).update();
    }
}
