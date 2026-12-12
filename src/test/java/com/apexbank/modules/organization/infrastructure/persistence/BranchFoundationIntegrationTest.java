package com.apexbank.modules.organization.infrastructure.persistence;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.finance.domain.ledger.BranchFinancialMovement;
import com.apexbank.modules.finance.domain.ledger.BranchFinancialPosition;
import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import com.apexbank.modules.organization.domain.branch.Branch;
import com.apexbank.modules.organization.domain.branch.BranchManagerAssignment;
import com.apexbank.shared.money.Money;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(classes = BranchFoundationIntegrationTest.HistoricalSchemaConfiguration.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "spring.flyway.target=22")
@ActiveProfiles({"test", "v22-branch-fixtures"})
class BranchFoundationIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");

    @Configuration(proxyBeanMethods = false)
    @Profile("v22-branch-fixtures")
    @EnableAutoConfiguration(exclude = DataJpaRepositoriesAutoConfiguration.class)
    @Import(TestcontainersConfiguration.class)
    static class HistoricalSchemaConfiguration {
        @Bean
        PersistenceManagedTypes branchFoundationTypes() {
            // Branch rows are seeded with V22 SQL because the current entity expects V35 IFSC.
            return PersistenceManagedTypes.of(UserAccount.class.getName(), Employee.class.getName(),
                    BranchManagerAssignment.class.getName(), LedgerAccount.class.getName(),
                    BranchFinancialPosition.class.getName(), BranchFinancialMovement.class.getName());
        }
    }

    @Autowired private EntityManager entities;
    @Autowired private JdbcClient jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    void persistsAnActiveBranchAndSeparateZeroPositionsForEachOfAManagersBranches() {
        var manager = employee(UserRole.MANAGER);
        String code = code();
        UUID first = createActiveBranch(" " + code.toLowerCase(java.util.Locale.ROOT) + " ", manager);
        UUID second = createActiveBranch(code(), manager);

        transactions().executeWithoutResult(tx -> {
            var branch = jdbc.sql("SELECT branch_code, current_manager_id, status FROM branch WHERE id = :id")
                    .param("id", first).query().singleRow();
            assertThat(branch).containsEntry("branch_code", code)
                    .containsEntry("current_manager_id", manager.employeeId())
                    .containsEntry("status", Branch.Status.ACTIVE.name());
            for (UUID id : new UUID[]{first, second}) {
                var position = entities.find(BranchFinancialPosition.class, id);
                assertThat(position.branchFunds()).isEqualTo(Money.ZERO);
                assertThat(position.customerDepositPosition()).isEqualTo(Money.ZERO);
                assertThat(position.updatedAt()).isEqualTo(NOW);
            }
        });
        assertThat(jdbc.sql("""
                SELECT count(*) FROM branch_manager_assignment WHERE manager_id = :id AND status = 'ACTIVE'
                """).param("id", manager.employeeId()).query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
                WHERE a.branch_id IN (:first, :second)
                """).param("first", first).param("second", second).query(Long.class).single()).isZero();
    }

    @Test
    void closedBranchRetainsItsCodeAndCannotBeDeletedOrReopened() {
        UUID branch = createClosedBranch(code());
        String originalCode = jdbc.sql("SELECT branch_code FROM branch WHERE id = :id").param("id", branch)
                .query(String.class).single();
        assertThatThrownBy(() -> createClosedBranch(originalCode)).hasStackTraceContaining("branch_branch_code_key");
        rejectsBranchChange("UPDATE branch SET branch_code = 'ALTERED' WHERE id = :id", branch,
                "Branch identity and closure are immutable");
        rejectsBranchChange("UPDATE branch SET status = 'INACTIVE' WHERE id = :id", branch,
                "Branch identity and closure are immutable");
        rejectsBranchChange("DELETE FROM branch WHERE id = :id", branch, "Branch identities are permanent");
    }

    @Test
    void activeBranchesRequireARealManagerAndMatchingAssignment() {
        var manager = employee(UserRole.MANAGER);
        var admin = employee(UserRole.ADMIN);
        var other = employee(UserRole.MANAGER);
        assertThatThrownBy(() -> insertBranch(UUID.randomUUID(), code(), "ACTIVE", null))
                .hasStackTraceContaining("chk_branch_requires_manager");
        assertThatThrownBy(() -> createActiveBranch(code(), admin)).hasStackTraceContaining("fk_branch_manager_role");
        assertThatThrownBy(() -> transactions().executeWithoutResult(tx -> {
            UUID branch = UUID.randomUUID();
            insertBranch(branch, code(), "ACTIVE", manager.employeeId());
            openPosition(branch);
        })).hasStackTraceContaining("fk_branch_current_assignment");
        assertThatThrownBy(() -> transactions().executeWithoutResult(tx -> {
            UUID branch = UUID.randomUUID();
            insertBranch(branch, code(), "ACTIVE", manager.employeeId());
            insertAssignment(branch, other.employeeId());
            openPosition(branch);
        })).hasStackTraceContaining("violates foreign key constraint");
        assertThatThrownBy(() -> insertAssignment(createClosedBranch(code()), admin.employeeId()))
                .hasStackTraceContaining("fk_branch_assignment_manager_role");
    }

    @Test
    void replacementIsAtomicAndHistoricalAssignmentsCanOnlyBeEndedOnce() {
        var old = employee(UserRole.MANAGER);
        var incoming = employee(UserRole.MANAGER);
        UUID branch = createActiveBranch(code(), old);
        UUID previousAssignment = jdbc.sql("SELECT id FROM branch_manager_assignment WHERE branch_id = :branch")
                .param("branch", branch).query(UUID.class).single();
        assertThatThrownBy(() -> insertAssignment(branch, incoming.employeeId()))
                .hasStackTraceContaining("uk_branch_one_active_assignment");
        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE branch_manager_assignment SET status = 'ENDED', ended_at = assigned_at - interval '1 second'
                WHERE id = :id
                """).param("id", previousAssignment).update()).hasStackTraceContaining("chk_branch_assignment_time_range");

        transactions().executeWithoutResult(tx -> {
            BranchManagerAssignment active = entities.find(BranchManagerAssignment.class, previousAssignment);
            active.end(NOW.plusSeconds(1));
            entities.flush();
            jdbc.sql("UPDATE branch SET current_manager_id = :manager WHERE id = :id")
                    .param("manager", incoming.employeeId()).param("id", branch).update();
            insertAssignment(branch, incoming.employeeId());
        });

        assertThat(jdbc.sql("SELECT status FROM branch_manager_assignment WHERE branch_id = :branch ORDER BY status")
                .param("branch", branch).query(String.class).list()).containsExactly("ACTIVE", "ENDED");
        rejectsBranchChange("UPDATE branch_manager_assignment SET status = 'ACTIVE', ended_at = NULL WHERE id = :id",
                previousAssignment, "permits only ending an active assignment");
        rejectsBranchChange("DELETE FROM branch_manager_assignment WHERE id = :id", previousAssignment,
                "assignment history is permanent");
        rejectsBranchChange("DELETE FROM employee WHERE id = :id", old.employeeId(), "fk_branch_assignment_manager_role");
    }

    @Test
    void preventsEmployeeDeactivationWhileAssignedAndPermitsAnAccountSecurityLock() {
        var manager = employee(UserRole.MANAGER);
        UUID branch = createActiveBranch(code(), manager);
        assertThatThrownBy(() -> jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE id = :id")
                .param("id", manager.employeeId()).update()).hasStackTraceContaining("fk_branch_active_manager_lifecycle");
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", manager.userAccountId()).update();
        assertThat(jdbc.sql("SELECT current_manager_id FROM branch WHERE id = :id").param("id", branch)
                .query(UUID.class).single()).isEqualTo(manager.employeeId());
    }

    @Test
    void reassignmentAndCancellationOfAScheduledDeactivationCanCommitTogether() {
        var manager = employee(UserRole.MANAGER);
        jdbc.sql("""
                UPDATE employee SET status = 'DEACTIVATION_SCHEDULED', deactivation_scheduled_at = now() + interval '15 days'
                WHERE id = :id
                """).param("id", manager.employeeId()).update();
        assertThatThrownBy(() -> createActiveBranch(code(), manager))
                .hasStackTraceContaining("fk_branch_active_manager_lifecycle");
        UUID branch = transactions().execute(tx -> {
            UUID id = createActiveBranch(code(), manager);
            jdbc.sql("""
                    UPDATE employee SET status = 'ACTIVE', deactivation_scheduled_at = NULL WHERE id = :id
                    """).param("id", manager.employeeId()).update();
            return id;
        });
        assertThat(jdbc.sql("SELECT current_manager_id FROM branch WHERE id = :id").param("id", branch)
                .query(UUID.class).single()).isEqualTo(manager.employeeId());
    }

    @Test
    void deferredConstraintRollsBackAssignmentAndBranchWhenPositionIsMissing() {
        var manager = employee(UserRole.MANAGER);
        UUID branch = UUID.randomUUID();
        assertThatThrownBy(() -> transactions().executeWithoutResult(tx -> {
            insertBranch(branch, code(), "ACTIVE", manager.employeeId());
            insertAssignment(branch, manager.employeeId());
        })).hasStackTraceContaining("fk_branch_financial_position");
        assertThat(jdbc.sql("SELECT id FROM branch WHERE id = :id").param("id", branch)
                .query(UUID.class).optional()).isEmpty();
        assertThat(jdbc.sql("SELECT id FROM branch_manager_assignment WHERE branch_id = :id").param("id", branch)
                .query(UUID.class).optional()).isEmpty();
    }

    @Test
    void positionUsesTheExactBranchOwnedAssetAndRejectsDuplicateNegativeOrForeignPositions() {
        UUID branch = createClosedBranch(code());
        rejectsBranchChange("UPDATE ledger_account SET balance = -0.01 WHERE branch_id = :id", branch,
                "chk_ledger_branch_funding_account");
        rejectsBranchChange("UPDATE branch_financial_position SET customer_deposit_position = -0.01 WHERE branch_id = :id",
                branch, "customer_deposit_position_check");
        rejectsBranchChange("""
                INSERT INTO branch_financial_position (branch_id, funding_account_id, customer_deposit_position, created_at, updated_at)
                SELECT branch_id, funding_account_id, 0, now(), now() FROM branch_financial_position WHERE branch_id = :id
                """, branch, "branch_financial_position_pkey");
        assertThatThrownBy(() -> transactions().executeWithoutResult(tx -> {
            UUID other = UUID.randomUUID();
            insertBranch(other, code(), "CLOSED", null);
            UUID foreignAccount = insertFundingAccount(other, BigDecimal.ZERO);
            jdbc.sql("UPDATE branch_financial_position SET funding_account_id = :account WHERE branch_id = :branch")
                    .param("account", foreignAccount).param("branch", branch).update();
        })).hasStackTraceContaining("fk_branch_position_funding_account");
        transactions().executeWithoutResult(tx -> {
            jdbc.sql("UPDATE ledger_account SET balance = 99999999999999999.99 WHERE branch_id = :id")
                    .param("id", branch).update();
            jdbc.sql("UPDATE branch_financial_position SET customer_deposit_position = 0.01 WHERE branch_id = :id")
                    .param("id", branch).update();
            var position = entities.find(BranchFinancialPosition.class, branch);
            assertThat(position.branchFunds()).isEqualTo(new Money(new BigDecimal("99999999999999999.99")));
            assertThat(position.customerDepositPosition()).isEqualTo(new Money(new BigDecimal("0.01")));
            tx.setRollbackOnly();
        });
    }

    @Test
    void rejectsInitialDepositsOrFabricatedOpeningFunds() {
        for (boolean deposits : new boolean[]{false, true}) {
            assertThatThrownBy(() -> transactions().executeWithoutResult(tx -> {
                UUID branch = UUID.randomUUID();
                insertBranch(branch, code(), "CLOSED", null);
                if (deposits) {
                    UUID account = insertFundingAccount(branch, BigDecimal.ZERO);
                    jdbc.sql("""
                            INSERT INTO branch_financial_position
                            (branch_id, funding_account_id, customer_deposit_position, created_at, updated_at)
                            VALUES (:branch, :account, 1.00, now(), now())
                            """).param("branch", branch).param("account", account).update();
                } else {
                    insertFundingAccount(branch, BigDecimal.ONE);
                }
            })).hasStackTraceContaining("must open at zero");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE branch_financial_movement SET amount = 0.02 WHERE branch_id = :id",
            "DELETE FROM branch_financial_movement WHERE branch_id = :id"
    })
    void financialMovementsAreImmutable(String statement) {
        UUID branch = createClosedBranch(code());
        assertThatThrownBy(() -> transactions().executeWithoutResult(tx -> {
            // The first valid branch funding event type is scheduled for 15C.
            // Enable a synthetic type only inside this transaction, which rolls back.
            jdbc.sql("ALTER TABLE financial_transaction DROP CONSTRAINT financial_transaction_transaction_type_check")
                    .update();
            UUID event = insertFinancialEvent("FIXTURE", "SUCCESS");
            entities.persist(new BranchFinancialMovement(event, branch, BranchFinancialMovement.PositionType.BRANCH_FUNDS,
                    Money.ZERO, Money.positive(new BigDecimal("0.01"))));
            entities.flush();
            jdbc.sql(statement).param("id", branch).update();
        })).hasStackTraceContaining("Financial history is immutable");
        assertThat(jdbc.sql("SELECT id FROM branch_financial_movement WHERE branch_id = :id").param("id", branch)
                .query(UUID.class).optional()).isEmpty();
    }

    @Test
    void preventsBranchMovementsOnCentralInjectionAndAppendingEffectsToAFinalizedEvent() {
        UUID branch = createClosedBranch(code());
        UUID existing = insertFinancialEvent("CENTRAL_FUND_INJECTION", "FAILED");
        assertThatThrownBy(() -> insertMovement(branch, existing))
                .hasStackTraceContaining("Financial effects must be inserted by the transaction recording the event");
        assertThatThrownBy(() -> transactions().executeWithoutResult(tx -> {
            UUID event = insertFinancialEvent("CENTRAL_FUND_INJECTION", "SUCCESS");
            insertMovement(branch, event);
        })).hasStackTraceContaining("Financial event cannot move a branch position");
    }

    private Identity employee(UserRole role) {
        return transactions().execute(tx -> {
            String label = UUID.randomUUID().toString().substring(0, 20);
            var account = UserAccount.create(label, "test-only-hash", role, NOW);
            entities.persist(account);
            var employee = Employee.create(account, label, "Test Employee", label + "@example.test", NOW);
            entities.persist(employee);
            return new Identity(employee.getId(), account.getId());
        });
    }

    private UUID createActiveBranch(String code, Identity manager) {
        return transactions().execute(tx -> {
            UUID branch = UUID.randomUUID();
            insertBranch(branch, Branch.normalizeCode(code), "ACTIVE", manager.employeeId());
            entities.persist(BranchManagerAssignment.start(branch, manager.employeeId(), NOW));
            openPosition(branch);
            return branch;
        });
    }

    private UUID createClosedBranch(String code) {
        return transactions().execute(tx -> {
            UUID branch = UUID.randomUUID();
            insertBranch(branch, code, "CLOSED", null);
            openPosition(branch);
            return branch;
        });
    }

    private void openPosition(UUID branch) {
        LedgerAccount account = LedgerAccount.openBranchFunds(branch, NOW);
        entities.persist(account);
        entities.persist(BranchFinancialPosition.open(account, NOW));
    }

    private void insertBranch(UUID id, String code, String status, UUID manager) {
        jdbc.sql("""
                INSERT INTO branch (id, branch_code, name, address, current_manager_id, status, created_at, updated_at)
                VALUES (:id, :code, 'Test Branch', 'Test Address', :manager, :status, now(), now())
                """).param("id", id).param("code", code).param("manager", manager).param("status", status).update();
    }

    private void insertAssignment(UUID branch, UUID manager) {
        jdbc.sql("""
                INSERT INTO branch_manager_assignment (id, branch_id, manager_id, assigned_at, status)
                VALUES (:id, :branch, :manager, now(), 'ACTIVE')
                """).param("id", UUID.randomUUID()).param("branch", branch).param("manager", manager).update();
    }

    private UUID insertFundingAccount(UUID branch, BigDecimal balance) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO ledger_account
                (id, branch_id, account_code, account_name, account_type, status, balance, created_at, updated_at)
                VALUES (:id, :branch, :code, 'Branch Funds', 'ASSET', 'ACTIVE', :balance, now(), now())
                """).param("id", id).param("branch", branch).param("code", "BRANCH_FUNDS:" + branch)
                .param("balance", balance).update();
        return id;
    }

    private UUID insertFinancialEvent(String type, String status) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO financial_transaction
                (id, transaction_reference, transaction_type, status, amount, transaction_at, created_at, failure_reason)
                VALUES (:id, :reference, :type, :status, 0.01, now(), now(),
                        CASE WHEN :status = 'FAILED' THEN 'Synthetic fixture' END)
                """).param("id", id).param("reference", id.toString()).param("type", type).param("status", status).update();
        return id;
    }

    private void insertMovement(UUID branch, UUID event) {
        jdbc.sql("""
                INSERT INTO branch_financial_movement
                (id, financial_transaction_id, branch_id, position_type, direction, amount, previous_position, resulting_position)
                VALUES (:id, :event, :branch, 'BRANCH_FUNDS', 'INCREASE', 0.01, 0.00, 0.01)
                """).param("id", UUID.randomUUID()).param("event", event).param("branch", branch).update();
    }

    private void rejectsBranchChange(String statement, UUID id, String message) {
        assertThatThrownBy(() -> jdbc.sql(statement).param("id", id).update()).hasStackTraceContaining(message);
    }

    private TransactionTemplate transactions() {
        return new TransactionTemplate(transactionManager);
    }

    private static String code() {
        return "B-" + UUID.randomUUID().toString().substring(0, 20).toUpperCase(java.util.Locale.ROOT);
    }

    private record Identity(UUID employeeId, UUID userAccountId) {}
}
