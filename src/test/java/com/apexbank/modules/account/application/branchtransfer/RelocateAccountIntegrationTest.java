package com.apexbank.modules.account.application.branchtransfer;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.account.infrastructure.persistence.AccountReadStore;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard.Dates;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Status;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Type;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H", "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.account.opening-retention=PT1H", "apexbank.upi.bank-suffix=relocation.test"
})
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RelocateAccountIntegrationTest extends DebitCardFixtures {
    @Autowired private AccountReadStore accounts;
    @Autowired private ReadFinancialDashboard dashboard;

    @Test
    void movesOnlyTheSelectedAccountsDepositsAndKeepsTheOriginalOpeningAndRoutingHistory() {
        var customer = actor(UserRole.CUSTOMER);
        UUID source = createBranchFor(actor(UserRole.MANAGER));
        UUID destination = createBranchFor(actor(UserRole.MANAGER));
        UUID account = account(customer, AccountType.SAVINGS, source);
        UUID other = account(customer, AccountType.CURRENT, source);
        var original = accounts.transferIdentity(account);
        var before = accountState(account);
        var otherBefore = accountState(other);
        BigDecimal centralBefore = ledger("CENTRAL_FUNDING");
        BigDecimal fundsBefore = ledger("BRANCH_FUNDS:" + source);

        var posted = (RelocateAccount.Relocated) relocate(account, source, destination);
        assertThat(accountState(account)).isEqualTo(before);
        assertThat(accountState(other)).isEqualTo(otherBefore);
        assertThat(accounts.locateByAccountNumber(original.accountNumber(), original.ifsc())).isEmpty();
        var current = accounts.transferIdentity(account);
        assertThat(current.ifsc()).isNotEqualTo(original.ifsc());
        assertThat(accounts.locateByAccountNumber(original.accountNumber(), current.ifsc())).contains(account);

        assertThat(deposits(source)).isEqualByComparingTo("20.00");
        assertThat(deposits(destination)).isEqualByComparingTo("20.00");
        assertThat(ledger("CENTRAL_FUNDING")).isEqualByComparingTo(centralBefore);
        assertThat(ledger("BRANCH_FUNDS:" + source)).isEqualByComparingTo(fundsBefore);
        var dates = new Dates(null, null);
        var outgoing = dashboard.branch(admin, source, dates);
        var incoming = dashboard.branch(admin, destination, dates);
        assertThat(outgoing.positions().customerDepositPosition()).isEqualByComparingTo("20.00");
        assertThat(incoming.positions().customerDepositPosition()).isEqualByComparingTo("20.00");
        for (UUID branchId : List.of(source, destination)) {
            var relocations = activity(dates, Type.ACCOUNT_BRANCH_RELOCATION, branchId, Status.SUCCESS);
            assertThat(relocations.totalElements()).isOne();
            assertThat(relocations.items()).singleElement().satisfies(item -> {
                assertThat(item.branchIds()).containsExactlyInAnyOrder(source, destination);
                assertThat(item.amount()).isEqualByComparingTo("20.00");
            });
        }
        assertThat(outgoing.movements()).filteredOn(m -> m.transactionType().name().equals("ACCOUNT_BRANCH_RELOCATION"))
                .singleElement().satisfies(m -> {
                    assertThat(m.direction().name()).isEqualTo("DECREASE");
                    assertThat(m.amount()).isEqualByComparingTo("20.00");
                });
        assertThat(incoming.movements()).filteredOn(m -> m.transactionType().name().equals("ACCOUNT_BRANCH_RELOCATION"))
                .singleElement().satisfies(m -> {
                    assertThat(m.direction().name()).isEqualTo("INCREASE");
                    assertThat(m.amount()).isEqualByComparingTo("20.00");
                });
        assertThat(jdbc.sql("""
                SELECT a.account_code || ' ' || e.entry_type || ' ' || e.amount FROM ledger_entry e
                JOIN ledger_account a ON a.id = e.ledger_account_id WHERE e.financial_transaction_id = :event
                """).param("event", posted.eventId()).query(String.class).list()).containsExactlyInAnyOrder(
                        "CUSTOMER_DEPOSIT_LIABILITY:" + source + " DEBIT 20.00",
                        "CUSTOMER_DEPOSIT_BACKING:" + source + " CREDIT 20.00",
                        "CUSTOMER_DEPOSIT_BACKING:" + destination + " DEBIT 20.00",
                        "CUSTOMER_DEPOSIT_LIABILITY:" + destination + " CREDIT 20.00");
        assertThat(jdbc.sql("""
                SELECT branch_id FROM account_opening_funding WHERE account_id = :account
                """).param("account", account).query(UUID.class).list()).containsExactly(source);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM transaction_account_effect WHERE financial_transaction_id = :event
                """).param("event", posted.eventId()).query(Integer.class).single()).isZero();

        assertThat(relocate(account, destination, source)).isInstanceOf(RelocateAccount.Relocated.class);
        assertThat(accounts.transferIdentity(account)).isEqualTo(original);
        assertThat(accounts.beneficiaryRoutingGeneration(account)).isEqualTo(original.ifsc() + ":2");
        assertThat(deposits(source)).isEqualByComparingTo("40.00");
        assertThat(deposits(destination)).isEqualByComparingTo("0.00");
    }

    @Test
    void zeroBalanceMoveHasEvidenceButNoFinancialEvent() {
        UUID account = zeroBalanceAccount(actor(UserRole.CUSTOMER));
        UUID destination = createBranchFor(actor(UserRole.MANAGER));
        var moved = (RelocateAccount.Relocated) relocate(account, branch, destination);
        assertThat(moved.eventId()).isNull();
        assertThat(jdbc.sql("""
                SELECT amount = 0 AND financial_transaction_id IS NULL AND source_before = source_after
                    AND destination_before = destination_after FROM account_branch_relocation WHERE id = :id
                """).param("id", moved.relocationId()).query(Boolean.class).single()).isTrue();
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM account_branch_relocation WHERE id = :id")
                .param("id", moved.relocationId()).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void rejectsNegativeSourceAndDirectSqlWithoutChangingTheAccount() {
        UUID account = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS);
        UUID destination = createBranchFor(actor(UserRole.MANAGER));
        assertThatThrownBy(() -> jdbc.sql("UPDATE account SET branch_id = :branch WHERE id = :account")
                .param("branch", destination).param("account", account).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.sql("UPDATE branch_financial_position SET customer_deposit_position = 0 WHERE branch_id = :branch")
                    .param("branch", branch).update();
            assertThat(relocate(account, branch, destination)).isInstanceOf(RelocateAccount.Ineligible.class);
            tx.setRollbackOnly();
        });
        assertThat(jdbc.sql("SELECT branch_id FROM account WHERE id = :id").param("id", account)
                .query(UUID.class).single()).isEqualTo(branch);
    }

    @Test
    void supportsTheMaximumStoredBalanceAndRejectsOverflowWithoutRounding() {
        var source = createBranchFor(actor(UserRole.MANAGER));
        var destination = createBranchFor(actor(UserRole.MANAGER));
        var fundedDestination = createBranchFor(actor(UserRole.MANAGER));
        var owner = actor(UserRole.CUSTOMER);
        var account = account(owner, AccountType.SAVINGS, source);
        account(owner, AccountType.CURRENT, fundedDestination);
        var maximum = new BigDecimal("99999999999999999.99");
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            // Seed the numeric boundary inside a rollback-only transaction, without changing final financial history.
            jdbc.sql("UPDATE account SET balance = :balance WHERE id = :account")
                    .param("balance", maximum).param("account", account).update();
            jdbc.sql("UPDATE branch_financial_position SET customer_deposit_position = :balance WHERE branch_id = :branch")
                    .param("balance", maximum).param("branch", source).update();
            jdbc.sql("UPDATE ledger_account SET balance = :balance WHERE account_code IN (:backing, :liability)")
                    .param("balance", maximum).param("backing", "CUSTOMER_DEPOSIT_BACKING:" + source)
                    .param("liability", "CUSTOMER_DEPOSIT_LIABILITY:" + source).update();
            assertThat(relocate(account, source, fundedDestination)).isInstanceOf(RelocateAccount.Ineligible.class);
            assertThat(relocate(account, source, destination)).isInstanceOf(RelocateAccount.Relocated.class);
            assertThat(deposits(destination)).isEqualByComparingTo(maximum);
            assertThat(deposits(source)).isEqualByComparingTo("0.00");
            tx.setRollbackOnly();
        });
    }

    @Test
    void rollsBackTheAccountAndEveryFinancialEffectWhenTheOuterOperationFails() {
        UUID source = createBranchFor(actor(UserRole.MANAGER));
        UUID destination = createBranchFor(actor(UserRole.MANAGER));
        UUID account = account(actor(UserRole.CUSTOMER), AccountType.CURRENT, source);
        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            assertThat(relocate(account, source, destination)).isInstanceOf(RelocateAccount.Relocated.class);
            throw new IllegalStateException("Injected failure after posting");
        })).hasMessage("Injected failure after posting");
        assertThat(jdbc.sql("SELECT branch_id FROM account WHERE id = :id").param("id", account)
                .query(UUID.class).single()).isEqualTo(source);
        assertThat(deposits(source)).isEqualByComparingTo("20.00");
        assertThat(deposits(destination)).isEqualByComparingTo("0.00");
        assertThat(jdbc.sql("SELECT count(*) FROM account_branch_relocation WHERE account_id = :account")
                .param("account", account).query(Integer.class).single()).isZero();
    }

    private List<Object> accountState(UUID account) {
        return jdbc.sql("SELECT balance, account_number, customer_id, updated_at FROM account WHERE id = :account")
                .param("account", account).query((row, index) -> List.<Object>of(row.getBigDecimal("balance"),
                        row.getString("account_number"), row.getObject("customer_id", UUID.class),
                        row.getObject("updated_at", OffsetDateTime.class))).single();
    }

    private BigDecimal deposits(UUID branch) {
        return jdbc.sql("SELECT customer_deposit_position FROM branch_financial_position WHERE branch_id = :branch")
                .param("branch", branch).query(BigDecimal.class).single();
    }

    private BigDecimal ledger(String code) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = :code")
                .param("code", code).query(BigDecimal.class).single();
    }
}
