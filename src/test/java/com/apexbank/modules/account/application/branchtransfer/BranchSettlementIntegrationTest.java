package com.apexbank.modules.account.application.branchtransfer;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard.Dates;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Status;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Type;
import com.apexbank.modules.finance.application.central.DepositRelocationPosting.Consolidated;
import com.apexbank.modules.organization.application.decommission.BranchDecommissioning;
import com.apexbank.modules.organization.application.decommission.BranchDecommissionExecution;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.modules.organization.application.management.ReplaceBranchManager;
import com.apexbank.modules.organization.application.decommission.BranchDecommissioning.Accepted;
import com.apexbank.modules.organization.application.query.OrganizationQueries.PageRequest;
import com.apexbank.modules.organization.application.query.ReadManagerCustomers;
import com.apexbank.modules.organization.application.query.ReadManagerCustomers.ActivityQuery;
import com.apexbank.shared.exception.ApexBankException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H", "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.account.opening-retention=PT1H", "apexbank.upi.bank-suffix=settlement.test"
})
@Import({TestcontainersConfiguration.class, BranchSettlementIntegrationTest.Time.class})
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BranchSettlementIntegrationTest extends DebitCardFixtures {
    @Autowired private BranchDecommissioning decommission;
    @Autowired private RelocateAccount relocation;
    @Autowired private MutableClock clock;
    @Autowired private BranchDecommissionExecution execution;
    @Autowired private ManagerBranchAccess branches;
    @Autowired private ReadManagerCustomers customerReads;
    @Autowired private ReplaceBranchManager replacements;
    @Autowired private ReadFinancialDashboard dashboard;

    @BeforeEach
    void configureGracePeriod() {
        jdbc.sql("UPDATE bank_configuration SET manager_deactivation_grace_days = 30 WHERE id = 1").update();
    }

    @Test
    void reconcilesTwoDistinctEventsInOneTransactionAndMovesAllLiveBalances() {
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(branchManager);
        var owner = actor(UserRole.CUSTOMER);
        UUID active = account(owner, AccountType.SAVINGS, source);
        UUID suspended = account(owner, AccountType.CURRENT, source);
        jdbc.sql("""
                UPDATE account SET status = 'SUSPENDED', suspended_until = updated_at + interval '10 days' WHERE id = :account
                """).param("account", suspended).update();
        UUID destinationAccount = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS, destination);
        String activeState = snapshot(active);
        String suspendedState = snapshot(suspended);
        BigDecimal before = balance("CENTRAL_FUNDING");
        BigDecimal receivables = balance("LOAN_RECEIVABLES");
        BigDecimal capital = balance("SYSTEM_CAPITAL");
        var allDates = new Dates(null, null);
        var bankBefore = dashboard.bank(admin, allDates);

        var request = schedule(source, destination);
        var result = new TransactionTemplate(transactions).execute(tx -> move(request));
        assertThat(result.accountCount()).isEqualTo(2);
        assertThat(result.fundsEventId()).isNotNull().isNotEqualTo(result.depositsEventId());
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(before.add(new BigDecimal("5.00")));
        assertThat(balance("SYSTEM_CAPITAL")).isEqualByComparingTo(capital);
        assertThat(balance("LOAN_RECEIVABLES")).isEqualByComparingTo(receivables);
        assertThat(balance("BRANCH_FUNDS:" + source)).isEqualByComparingTo("0.00");
        assertThat(balance("BRANCH_FUNDS:" + destination)).isEqualByComparingTo("5.00");
        assertThat(balance("CUSTOMER_DEPOSIT_BACKING:" + source)).isEqualByComparingTo("0.00");
        assertThat(balance("CUSTOMER_DEPOSIT_LIABILITY:" + source)).isEqualByComparingTo("0.00");
        assertThat(balance("CUSTOMER_DEPOSIT_BACKING:" + destination)).isEqualByComparingTo("60.00");
        assertThat(balance("CUSTOMER_DEPOSIT_LIABILITY:" + destination)).isEqualByComparingTo("60.00");
        var bankAfter = dashboard.bank(admin, allDates);
        assertThat(bankAfter.centralLedgerBalance()).isEqualByComparingTo(before.add(new BigDecimal("5.00")));
        assertThat(bankAfter.branchCounts().closed()).isEqualTo(bankBefore.branchCounts().closed() + 1);
        assertThat(bankAfter.branchTotals().branchFunds())
                .isEqualByComparingTo(bankBefore.branchTotals().branchFunds().subtract(new BigDecimal("5.00")));
        assertThat(bankAfter.branchTotals().customerDepositPosition())
                .isEqualByComparingTo(bankBefore.branchTotals().customerDepositPosition());
        var closed = dashboard.branch(admin, source, allDates);
        assertThat(closed.status()).isEqualTo("CLOSED");
        assertThat(closed.positions().branchFunds()).isEqualByComparingTo("0.00");
        assertThat(closed.positions().customerDepositPosition()).isEqualByComparingTo("0.00");
        assertThat(closed.activity().initialBranchAllocations().amount()).isEqualByComparingTo("5.00");
        assertThat(closed.activity().returnedFunds().count()).isOne();
        assertThat(closed.activity().returnedFunds().amount()).isEqualByComparingTo("5.00");
        var returns = activity(allDates, Type.BRANCH_FUNDS_RETURN, source, Status.SUCCESS);
        assertThat(returns.totalElements()).isEqualTo(closed.activity().returnedFunds().count());
        assertThat(returns.items()).singleElement().satisfies(item -> {
            assertThat(item.amount()).isEqualByComparingTo(closed.activity().returnedFunds().amount());
            assertThat(item.decommissionOperationId()).isEqualTo(request.operationId());
            assertThat(item.decommissionSourceBranchId()).isEqualTo(source);
        });
        var bankReturns = activity(allDates, Type.BRANCH_FUNDS_RETURN, null, Status.SUCCESS);
        assertThat(bankReturns.totalElements()).isEqualTo(bankAfter.activity().returnedFunds().count());
        assertThat(bankReturns.items().stream().map(item -> item.amount()).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo(bankAfter.activity().returnedFunds().amount());
        for (UUID branchId : List.of(source, destination)) {
            var consolidations = activity(allDates, Type.BRANCH_DEPOSIT_CONSOLIDATION, branchId, Status.SUCCESS);
            assertThat(consolidations.totalElements()).isOne();
            assertThat(consolidations.items()).singleElement().satisfies(item -> {
                assertThat(item.branchIds()).containsExactlyInAnyOrder(source, destination);
                assertThat(item.amount()).isEqualByComparingTo("40.00");
                assertThat(item.decommissionOperationId()).isEqualTo(request.operationId());
            });
        }
        assertThat(closed.movements()).filteredOn(m -> m.transactionType().name().equals("BRANCH_DEPOSIT_CONSOLIDATION"))
                .singleElement().satisfies(m -> {
                    assertThat(m.direction().name()).isEqualTo("DECREASE");
                    assertThat(m.amount()).isEqualByComparingTo("40.00");
                });
        assertThat(dashboard.branch(admin, destination, allDates).movements())
                .filteredOn(m -> m.transactionType().name().equals("BRANCH_DEPOSIT_CONSOLIDATION"))
                .singleElement().satisfies(m -> {
                    assertThat(m.direction().name()).isEqualTo("INCREASE");
                    assertThat(m.amount()).isEqualByComparingTo("40.00");
                });
        assertThat(snapshot(active)).isEqualTo(activeState);
        assertThat(snapshot(suspended)).isEqualTo(suspendedState);
        assertThat(currentBranch(active)).isEqualTo(destination);
        assertThat(currentBranch(suspended)).isEqualTo(destination);
        assertThat(currentBranch(destinationAccount)).isEqualTo(destination);
        assertThat(jdbc.sql("""
                SELECT count(DISTINCT recording_transaction_id) FROM financial_transaction WHERE id IN (:funds, :deposits)
                """).param("funds", result.fundsEventId()).param("deposits", result.depositsEventId())
                .query(Integer.class).single()).isOne();
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entry WHERE financial_transaction_id = :id")
                .param("id", result.depositsEventId()).query(Integer.class).single()).isEqualTo(4);
        assertThat(jdbc.sql("SELECT count(*) FROM transaction_account_effect WHERE financial_transaction_id = :id")
                .param("id", result.depositsEventId()).query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM account_opening_funding WHERE branch_id = :source")
                .param("source", source).query(Integer.class).single()).isEqualTo(2);
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM branch_decommission_account WHERE operation_id = :id")
                .param("id", request.operationId()).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void zeroDepositPhaseMovesAZeroBalanceAccountWithoutJournalLines() {
        UUID destination = createBranchFor(branchManager);
        UUID source = createBranchFor(branchManager);
        UUID account = zeroAccount(source);
        var request = schedule(source, destination);
        var result = new TransactionTemplate(transactions).execute(tx -> move(request));
        assertThat(result.accountCount()).isOne();
        assertThat(result.fundsEventId()).isNotNull();
        assertThat(result.depositsEventId()).isNull();
        assertThat(dashboard.branch(admin, source, new Dates(null, null)).movements())
                .noneMatch(m -> m.transactionType().name().equals("BRANCH_DEPOSIT_CONSOLIDATION"));
        assertThat(currentBranch(account)).isEqualTo(destination);
        assertThat(jdbc.sql("""
                SELECT balance FROM branch_decommission_account WHERE operation_id = :id AND account_id = :account
                """).param("id", request.operationId()).param("account", account).query(BigDecimal.class).single())
                .isEqualByComparingTo("0.00");
    }

    @Test
    void rollbackAfterAccountMovesRestoresBothPostingsAndTheRoute() {
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(branchManager);
        UUID account = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS, source);
        BigDecimal central = balance("CENTRAL_FUNDING");
        var request = schedule(source, destination);
        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            var moved = move(request);
            assertThat(moved.depositsEventId()).isNotNull();
            throw new IllegalStateException("Injected failure after account movement");
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("Injected failure");
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(central);
        assertThat(balance("BRANCH_FUNDS:" + source)).isEqualByComparingTo("5");
        assertThat(balance("CUSTOMER_DEPOSIT_BACKING:" + source)).isEqualByComparingTo("20");
        assertThat(currentBranch(account)).isEqualTo(source);
        assertThat(decommission.status(admin, source, request.operationId()).status()).isEqualTo("SCHEDULED");
        assertThat(new TransactionTemplate(transactions).execute(tx -> move(request)).depositsEventId()).isNotNull();
        assertThat(currentBranch(account)).isEqualTo(destination);
    }

    @Test
    void depositPostingFailureRollsBackAnEarlierFundsReturn() {
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(branchManager);
        UUID account = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS, source);
        BigDecimal central = balance("CENTRAL_FUNDING");
        var request = schedule(source, destination);
        jdbc.sql("""
                CREATE FUNCTION fail_consolidation_deposits() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    IF NOT EXISTS (SELECT FROM financial_transaction WHERE transaction_type = 'BRANCH_FUNDS_RETURN'
                            AND recording_transaction_id = pg_current_xact_id()) THEN
                        RAISE EXCEPTION 'Funds return must precede the deposits';
                    END IF;
                    RAISE EXCEPTION 'Injected deposit posting failure' USING ERRCODE = '23514';
                END;
                $$;
                CREATE TRIGGER fail_consolidation_deposits BEFORE INSERT ON financial_transaction
                    FOR EACH ROW WHEN (NEW.transaction_type = 'BRANCH_DEPOSIT_CONSOLIDATION')
                    EXECUTE FUNCTION fail_consolidation_deposits();
                """).update();
        try {
            assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(tx -> move(request)))
                    .hasStackTraceContaining("Injected deposit posting failure");
            assertThat(currentBranch(account)).isEqualTo(source);
            assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(central);
            assertThat(balance("BRANCH_FUNDS:" + source)).isEqualByComparingTo("5");
            assertThat(balance("CUSTOMER_DEPOSIT_BACKING:" + source)).isEqualByComparingTo("20");
        } finally {
            jdbc.sql("DROP TRIGGER fail_consolidation_deposits ON financial_transaction").update();
            jdbc.sql("DROP FUNCTION fail_consolidation_deposits()").update();
        }
        execution.process(request.scheduledAt(), () -> 60_000);
        assertThat(decommission.status(admin, source, request.operationId()).status()).isEqualTo("COMPLETED");
    }

    @Test
    void unavailableBackingAbortsTheEntireSettlement() {
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(branchManager);
        UUID account = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS, source);
        var request = schedule(source, destination);
        jdbc.sql("UPDATE ledger_account SET status = 'INACTIVE' WHERE account_code = :code")
                .param("code", "CUSTOMER_DEPOSIT_BACKING:" + source).update();
        BigDecimal central = balance("CENTRAL_FUNDING");
        assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(tx -> move(request)))
                .isInstanceOf(ApexBankException.class);
        assertThat(currentBranch(account)).isEqualTo(source);
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(central);
        assertThat(balance("BRANCH_FUNDS:" + source)).isEqualByComparingTo("5");
        assertThat(decommission.status(admin, source, request.operationId()).attempts()).isZero();
        execution.process(request.scheduledAt(), () -> 60_000);
        assertThat(decommission.status(admin, source, request.operationId()).status()).isEqualTo("BLOCKED");
    }

    @Test
    void workerDefersMissedWindowsAndCompletesOnceWithoutRemovingAnotherAssignment() {
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(branchManager);
        UUID account = account(actor(UserRole.CUSTOMER), AccountType.CURRENT, source);
        UUID cooling = zeroAccount(source);
        UUID closed = zeroAccount(source);
        jdbc.sql("""
                UPDATE account SET status = 'CLOSURE_COOLING', closure_cooling_ends_at = updated_at + interval '3 days'
                WHERE id = :id
                """).param("id", cooling).update();
        jdbc.sql("UPDATE account SET status = 'CLOSED', closed_at = updated_at WHERE id = :id")
                .param("id", closed).update();
        var page = new PageRequest(0, 20, false);
        var activity = new ActivityQuery(null, account, null, null, null, page);
        assertThat(customerReads.activity(branchManager, source, activity).totalElements()).isOne();
        String coolingBefore = snapshot(cooling);
        var request = schedule(source, destination);
        clock.now = request.scheduledAt().plus(Duration.ofHours(2));
        execution.process(request.scheduledAt(), () -> 60_000);
        var deferred = decommission.status(admin, source, request.operationId());
        assertThat(deferred.status()).isEqualTo("SCHEDULED");
        assertThat(deferred.attempts()).isZero();
        assertThat(deferred.scheduledAt()).isEqualTo(request.scheduledAt().plus(Duration.ofDays(1)));

        clock.now = deferred.scheduledAt();
        execution.process(request.scheduledAt(), () -> 60_000);
        execution.process(deferred.scheduledAt(), () -> 6_000);
        assertThat(currentBranch(account)).isEqualTo(source);
        execution.process(deferred.scheduledAt(), () -> 60_000);
        var completed = decommission.status(admin, source, request.operationId());
        execution.process(deferred.scheduledAt(), () -> 60_000);
        assertThat(decommission.status(admin, source, request.operationId())).isEqualTo(completed);
        assertThat(completed.status()).isEqualTo("COMPLETED");
        assertThat(completed.attempts()).isOne();
        assertThat(currentBranch(account)).isEqualTo(destination);
        assertThat(currentBranch(cooling)).isEqualTo(destination);
        assertThat(snapshot(cooling)).isEqualTo(coolingBefore);
        assertThat(currentBranch(closed)).isEqualTo(source);
        assertThat(jdbc.sql("SELECT status = 'CLOSED' AND current_manager_id IS NULL FROM branch WHERE id = :id")
                .param("id", source).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("SELECT status FROM branch_manager_assignment WHERE branch_id = :id")
                .param("id", source).query(String.class).single()).isEqualTo("ENDED");
        assertThat(branches.assignedBranches(branchManager).branches().stream().map(branch -> branch.branchId()))
                .contains(destination).doesNotContain(source);
        assertThatThrownBy(() -> customerReads.activity(branchManager, source, activity))
                .isInstanceOfSatisfying(ApexBankException.class, ex -> assertThat(ex.getErrorCode()).isEqualTo("ACCESS_DENIED"));
        assertThat(customerReads.activity(branchManager, destination, activity).totalElements()).isZero();
    }

    @Test
    void anInterruptedMoveCanRecoverTheLeaseAndTheOutgoingManagerCanBeReassigned() {
        var outgoing = actor(UserRole.MANAGER);
        UUID source = createBranchFor(outgoing);
        UUID destination = createBranchFor(branchManager);
        var request = schedule(source, destination);
        clock.now = request.scheduledAt();
        jdbc.sql("""
                UPDATE branch_decommission SET status = 'PROCESSING', updated_at = scheduled_at, attempts = 1,
                    lease_until = scheduled_at + interval '30 seconds' WHERE id = :id
                """).param("id", request.operationId()).update();
        execution.process(request.scheduledAt(), () -> 60_000);
        assertThat(decommission.status(admin, source, request.operationId()).status()).isEqualTo("PROCESSING");
        clock.now = clock.now.plusSeconds(31);
        execution.process(request.scheduledAt(), () -> 60_000);
        assertThat(decommission.status(admin, source, request.operationId()).attempts()).isEqualTo(2);
        assertThat(decommission.status(admin, source, request.operationId()).status()).isEqualTo("COMPLETED");
        assertThat(employeeState(outgoing.employeeId())).isEqualTo("DEACTIVATION_SCHEDULED");
        replacements.replace(admin, destination, outgoing.employeeId(), "Reassignment before deadline");
        assertThat(employeeState(outgoing.employeeId())).isEqualTo("ACTIVE");
    }

    @Test
    void actorIneligibilityTerminatesTheMoveAndReleasesTheReservation() {
        var requester = actor(UserRole.ADMIN);
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(branchManager);
        var request = decommission.schedule(requester, source, destination, "Consolidation", key());
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", requester.userId()).update();
        clock.now = request.scheduledAt();

        execution.process(request.scheduledAt(), () -> 60_000);

        var blocked = decommission.status(admin, source, request.operationId());
        assertThat(blocked.status()).isEqualTo("BLOCKED");
        assertThat(blocked.outcome()).isEqualTo("REQUESTING_ADMIN_INELIGIBLE");
        assertThat(balance("BRANCH_FUNDS:" + source)).isEqualByComparingTo("5.00");
        var corrected = schedule(source, destination);
        assertThat(corrected.operationId()).isNotEqualTo(request.operationId());
        clock.now = corrected.scheduledAt();
        execution.process(corrected.scheduledAt(), () -> 60_000);
        assertThat(decommission.status(admin, source, corrected.operationId()).status()).isEqualTo("COMPLETED");
    }

    @Test
    void failureBeforeEndingTheAssignmentRollsBackSettlementAndRecoversOnTheNextAttempt() {
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(branchManager);
        UUID account = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS, source);
        var request = schedule(source, destination);
        BigDecimal before = balance("CENTRAL_FUNDING");
        jdbc.sql("""
                CREATE FUNCTION fail_decommission_assignment() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'Injected failure before assignment closure' USING ERRCODE = '23514'; END;
                $$;
                CREATE TRIGGER fail_decommission_assignment BEFORE UPDATE ON branch_manager_assignment
                    FOR EACH ROW WHEN (NEW.status = 'ENDED') EXECUTE FUNCTION fail_decommission_assignment();
                """).update();
        clock.now = request.scheduledAt();
        try {
            assertThatThrownBy(() -> execution.process(request.scheduledAt(), () -> 60_000))
                    .hasStackTraceContaining("Injected failure before assignment closure");
            assertThat(currentBranch(account)).isEqualTo(source);
            assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(before);
            assertThat(decommission.status(admin, source, request.operationId()).attempts()).isOne();
        } finally {
            jdbc.sql("DROP TRIGGER fail_decommission_assignment ON branch_manager_assignment").update();
            jdbc.sql("DROP FUNCTION fail_decommission_assignment()").update();
        }
        clock.now = clock.now.plusSeconds(31);
        execution.process(request.scheduledAt(), () -> 60_000);
        assertThat(currentBranch(account)).isEqualTo(destination);
        assertThat(decommission.status(admin, source, request.operationId()).status()).isEqualTo("COMPLETED");
    }

    @Test
    void aContendedAccountDefersAllMovementUntilARecoverableAttempt() throws Exception {
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(branchManager);
        UUID account = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS, source);
        var request = schedule(source, destination);
        BigDecimal before = balance("CENTRAL_FUNDING");
        clock.now = request.scheduledAt();
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var thread = Executors.newSingleThreadExecutor()) {
            var mutation = thread.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("""
                        UPDATE account SET status = 'SUSPENDED', suspended_until = updated_at + interval '2 days'
                        WHERE id = :id
                        """).param("id", account).update();
                locked.countDown();
                try {
                    assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }));
            try {
                assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                execution.process(request.scheduledAt(), () -> 60_000);
                assertThat(decommission.status(admin, source, request.operationId()).status()).isEqualTo("PROCESSING");
                assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(before);
                assertThat(currentBranch(account)).isEqualTo(source);
            } finally {
                release.countDown();
            }
            mutation.get(10, TimeUnit.SECONDS);
        }
        String suspended = snapshot(account);
        clock.now = clock.now.plusSeconds(31);
        execution.process(request.scheduledAt(), () -> 60_000);
        assertThat(decommission.status(admin, source, request.operationId()).status()).isEqualTo("COMPLETED");
        assertThat(snapshot(account)).isEqualTo(suspended);
        assertThat(currentBranch(account)).isEqualTo(destination);
    }

    private String employeeState(UUID id) {
        return jdbc.sql("SELECT status FROM employee WHERE id = :id").param("id", id).query(String.class).single();
    }

    private Accepted schedule(UUID source, UUID destination) {
        return decommission.schedule(admin, source, destination, "Simulated consolidation", key());
    }

    private Consolidated move(Accepted request) {
        clock.now = request.scheduledAt();
        jdbc.sql("SELECT id FROM branch WHERE id IN (:branches) ORDER BY id FOR NO KEY UPDATE")
                .param("branches", List.of(request.sourceBranchId(), request.destinationBranchId())).query(UUID.class).list();
        jdbc.sql("""
                UPDATE branch_decommission SET status = 'PROCESSING', updated_at = scheduled_at,
                    lease_until = scheduled_at + interval '30 seconds', attempts = attempts + 1
                WHERE id = :id
                """).param("id", request.operationId()).update();
        var cohort = relocation.lockLiveAccounts(request.sourceBranchId());
        var settled = relocation.consolidate(request.operationId(), cohort, name(request.sourceBranchId()),
                request.destinationBranchId(), name(request.destinationBranchId()));
        jdbc.sql("""
                UPDATE branch_manager_assignment SET status = 'ENDED', ended_at = assigned_at
                WHERE branch_id = :id AND status = 'ACTIVE'
                """).param("id", request.sourceBranchId()).update();
        jdbc.sql("UPDATE branch SET status = 'CLOSED', current_manager_id = NULL WHERE id = :id")
                .param("id", request.sourceBranchId()).update();
        jdbc.sql("""
                UPDATE branch_decommission SET status = 'COMPLETED', lease_until = NULL,
                    funds_return_event_id = :funds, deposit_relocation_event_id = :deposits
                WHERE id = :id
                """).param("id", request.operationId()).param("funds", settled.fundsEventId())
                .param("deposits", settled.depositsEventId()).update();
        return settled;
    }

    private BigDecimal balance(String code) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = :code")
                .param("code", code).query(BigDecimal.class).single();
    }

    private String snapshot(UUID account) {
        return jdbc.sql("""
                SELECT (to_jsonb(a) - ARRAY['branch_id', 'branch_routing_revision'])::text FROM account a WHERE id = :id
                """).param("id", account).query(String.class).single();
    }

    private UUID currentBranch(UUID account) {
        return jdbc.sql("SELECT branch_id FROM account WHERE id = :id").param("id", account).query(UUID.class).single();
    }

    private String name(UUID branch) {
        return jdbc.sql("SELECT name FROM branch WHERE id = :id").param("id", branch).query(String.class).single();
    }

    private UUID zeroAccount(UUID source) {
        var owner = actor(UserRole.CUSTOMER);
        return jdbc.sql("""
                INSERT INTO account (id, customer_id, branch_id, account_type, balance, status, created_at, updated_at)
                SELECT gen_random_uuid(), id, :source, 'SAVINGS', 0, 'ACTIVE', now(), now()
                FROM customer WHERE user_account_id = :owner RETURNING id
                """).param("source", source).param("owner", owner.userId()).query(UUID.class).single();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Time {
        @Bean @Primary MutableClock settlementClock() { return new MutableClock(); }
    }

    static class MutableClock extends Clock {
        private Instant now = Instant.parse("2028-01-01T20:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
