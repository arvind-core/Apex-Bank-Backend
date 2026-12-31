package com.apexbank.modules.account.application.transfer;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.application.opening.OpenCustomerAccount;
import com.apexbank.modules.account.application.scheduled.ExecuteScheduledPayment;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentRecovery;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentSyncWorker;
import com.apexbank.modules.account.application.scheduled.ScheduledPayments;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentReadStore;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore.DesiredState;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.account.domain.ScheduledPayment;
import com.apexbank.modules.account.domain.ScheduledPayment.Party;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentRepository;
import com.apexbank.modules.account.support.OpeningReconciliation;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.finance.application.central.TransferFunds.Method;
import com.apexbank.modules.finance.application.central.TransferFunds.Receipt;
import com.apexbank.modules.organization.application.branch.CreateBranch;
import com.apexbank.modules.upi.application.initialization.DefaultUpiReservationService;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard.Dates;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialActivity;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Status;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Type;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
    "apexbank.account.opening-retention=PT1H",
    "apexbank.finance.central-ledger.injection-retention=PT1H",
    "apexbank.organization.branch-creation-retention=PT1H",
    "apexbank.upi.bank-suffix=transfer.test"
})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountTransferIntegrationTest {
    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired private JdbcClient jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private PostgreSQLContainer postgres;
    @Autowired private EntityManager entities;
    @Autowired private CustomerIdentityService customers;
    @Autowired private DefaultUpiReservationService upis;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private OpenCustomerAccount open;
    @Autowired private CreateBranch createBranch;
    @Autowired private InjectCentralFunds inject;
    @Autowired private ExecuteAccountTransfer transfers;
    @Autowired private AccountExpiry accountExpiry;
    @Autowired private ExecuteScheduledPayment scheduledExecution;
    @Autowired private ScheduledPaymentRepository scheduledPayments;
    @Autowired private ScheduledPayments scheduledPaymentCommands;
    @Autowired private ScheduledPaymentSyncStore scheduleSync;
    @Autowired private ScheduledPaymentReadStore scheduledRead;
    @Autowired private ReadFinancialDashboard dashboard;
    @Autowired private ReadFinancialActivity financialActivity;
    private UUID branch;
    private UUID anotherBranch;
    private Principal admin;
    private int phone;

    @BeforeAll
    void setup() {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                    otp_resend_cooldown_seconds, initial_branch_funding, initial_savings_account_funding,
                    initial_current_account_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 5.00, 25.00, 25.00, now(), now())
                """).update();
        admin = createUser(UserRole.ADMIN);
        UUID manager = new TransactionTemplate(transactions).execute(tx -> {
            var employee = Employee.create(persistUser(UserRole.MANAGER), "TRANSFER-MGR", "Fixture Manager",
                    "manager@transfer.test", Instant.now());
            entities.persist(employee);
            return employee.getId();
        });
        inject.inject(admin, key(), new BigDecimal("5000.00"), "Transfer test funding");
        branch = createBranch.create(admin, key(), "TRANSFER-A", "Transfer A", "Branch A Address", manager).branchId();
        anotherBranch = createBranch.create(admin, key(), "TRANSFER-B", "Transfer B", "Branch B Address", manager).branchId();
    }

    @BeforeEach
    void policy() {
        jdbc.sql("""
                UPDATE bank_configuration SET transfer_minimum = .01, transfer_maximum = 100,
                    transfer_daily_maximum = 100, transfer_daily_count = NULL, transfer_otp_threshold = 100,
                    account_ifsc_maximum = NULL, account_ifsc_fee = 0, upi_fee = 0
                """).update();
    }

    @Test
    void sameBranchTransfersDeductAndCreditWithoutBranchMovement() {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, branch);
        var reconciliation = new OpeningReconciliation(jdbc);
        var before = reconciliation.state(branch);
        var outcome = transfer(sender, source, destination, "5.25", key());

        assertThat(outcome.status()).isEqualTo("SUCCESS");
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        NotificationAssertions.expect(jdbc, NotificationType.TRANSACTION_SUCCESS,
                NotificationAssertions.transaction(jdbc, outcome.transactionReference()), sender.userId(), recipient.userId());
        assertThat(outcome.feeAmount()).isEqualByComparingTo("0.00");
        assertThat(balance(source)).isEqualByComparingTo("19.75");
        assertThat(balance(destination)).isEqualByComparingTo("30.25");
        var after = reconciliation.state(branch);
        assertThat(after.ledgerEntries()).isEqualTo(before.ledgerEntries() + 2);
        assertThat(after.branchMovements()).isEqualTo(before.branchMovements());
        assertThat(after.deposits()).isEqualByComparingTo(before.deposits());
        assertThat(after.branchFunds()).isEqualByComparingTo(before.branchFunds());
        assertThat(after.central()).isEqualByComparingTo(before.central());
        assertThat(activity(branch, Status.SUCCESS).items())
                .filteredOn(item -> item.transactionReference().equals(outcome.transactionReference()))
                .singleElement().satisfies(item -> assertThat(item.branchIds()).containsExactly(branch));
        reconciliation.verify();
    }

    @Test
    void crossBranchTransferMovesOnlyDepositsAndBalancesTheJournal() {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, anotherBranch);
        var reconciliation = new OpeningReconciliation(jdbc);
        var before = reconciliation.state(branch);
        var other = reconciliation.state(anotherBranch);
        var dates = new Dates(null, null);
        var bankBefore = dashboard.bank(admin, dates);
        var sourceBefore = dashboard.branch(admin, branch, dates);
        var destinationBefore = dashboard.branch(admin, anotherBranch, dates);
        var receipt = transfer(sender, source, destination, "7.01", key());
        assertThat(receipt.status()).isEqualTo("SUCCESS");
        var after = reconciliation.state(branch);
        var otherAfter = reconciliation.state(anotherBranch);
        assertThat(after.branchMovements()).isEqualTo(before.branchMovements() + 2);
        assertThat(after.ledgerEntries()).isEqualTo(before.ledgerEntries() + 4);
        assertThat(after.deposits()).isEqualByComparingTo(before.deposits().subtract(new BigDecimal("7.01")));
        assertThat(otherAfter.deposits()).isEqualByComparingTo(other.deposits().add(new BigDecimal("7.01")));
        assertThat(after.branchFunds()).isEqualByComparingTo(before.branchFunds());
        assertThat(otherAfter.branchFunds()).isEqualByComparingTo(other.branchFunds());
        assertThat(after.central()).isEqualByComparingTo(before.central());
        var bankAfter = dashboard.bank(admin, dates);
        var sourceAfter = dashboard.branch(admin, branch, dates);
        var destinationAfter = dashboard.branch(admin, anotherBranch, dates);
        var amount = new BigDecimal("7.01");
        assertThat(bankAfter.branchTotals().customerDepositPosition())
                .isEqualByComparingTo(bankBefore.branchTotals().customerDepositPosition());
        assertThat(sourceAfter.positions().customerDepositPosition())
                .isEqualByComparingTo(sourceBefore.positions().customerDepositPosition().subtract(amount));
        assertThat(destinationAfter.positions().customerDepositPosition())
                .isEqualByComparingTo(destinationBefore.positions().customerDepositPosition().add(amount));
        for (String direction : List.of("INCREASE", "DECREASE")) {
            assertThat(transferMovements(bankAfter, direction))
                    .isEqualByComparingTo(transferMovements(bankBefore, direction).add(amount));
        }
        for (UUID branchId : List.of(branch, anotherBranch)) {
            assertThat(activity(branchId, Status.SUCCESS).items())
                    .filteredOn(item -> item.transactionReference().equals(receipt.transactionReference()))
                    .singleElement().satisfies(item -> {
                        assertThat(item.branchIds()).containsExactlyInAnyOrder(branch, anotherBranch);
                        assertThat(item.amount()).isEqualByComparingTo("7.01");
                    });
        }
        reconciliation.verify();
    }

    private static BigDecimal transferMovements(ReadFinancialDashboard.BankSummary bank, String direction) {
        return bank.movements().stream()
                .filter(m -> m.transactionType().name().equals("ACCOUNT_TRANSFER") && m.direction().name().equals(direction))
                .map(ReadFinancialDashboard.Movement::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private ReadFinancialActivity.Page activity(UUID branchId, Status status) {
        return financialActivity.list(admin, new ReadFinancialActivity.Query(new Dates(null, null), Type.ACCOUNT_TRANSFER,
                branchId, status, 0, 100, ReadFinancialActivity.Sort.DESCENDING));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void postsFeeBackingAndIncomeWithoutUsingBranchFundsOrCentralFunding(boolean crossBranch) {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID targetBranch = crossBranch ? anotherBranch : branch;
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, targetBranch);
        jdbc.sql("UPDATE bank_configuration SET account_ifsc_fee = .75").update();
        var reconciliation = new OpeningReconciliation(jdbc);
        var before = reconciliation.state(branch);
        var otherBefore = reconciliation.state(targetBranch);
        var incomeBefore = ledgerBalance("FEE_INCOME");
        var backingBefore = ledgerBalance("TRANSFER_FEE_BACKING");
        String key = key();
        var receipt = transfer(sender, source, destination, "5", key);
        assertThat(receipt.status()).isEqualTo("SUCCESS");
        assertThat(receipt.feeAmount()).isEqualByComparingTo(".75");
        assertThat(balance(source)).isEqualByComparingTo("19.25");
        assertThat(balance(destination)).isEqualByComparingTo("30");
        var after = reconciliation.state(branch);
        assertThat(after.deposits()).isEqualByComparingTo(before.deposits().subtract(new BigDecimal(crossBranch ? "5.75" : ".75")));
        if (crossBranch) {
            assertThat(reconciliation.state(targetBranch).deposits())
                    .isEqualByComparingTo(otherBefore.deposits().add(new BigDecimal("5")));
        }
        assertThat(after.branchMovements()).isEqualTo(before.branchMovements() + (crossBranch ? 2 : 1));
        assertThat(after.ledgerEntries()).isEqualTo(before.ledgerEntries() + (crossBranch ? 6 : 5));
        assertThat(after.central()).isEqualByComparingTo(before.central());
        assertThat(after.capital()).isEqualByComparingTo(before.capital());
        assertThat(after.assets()).isEqualByComparingTo(before.assets());
        assertThat(after.branchFunds()).isEqualByComparingTo(before.branchFunds());
        assertThat(reconciliation.state(targetBranch).branchFunds()).isEqualByComparingTo(otherBefore.branchFunds());
        assertThat(ledgerBalance("FEE_INCOME")).isEqualByComparingTo(incomeBefore.add(new BigDecimal(".75")));
        assertThat(ledgerBalance("TRANSFER_FEE_BACKING")).isEqualByComparingTo(backingBefore.add(new BigDecimal(".75")));
        jdbc.sql("UPDATE bank_configuration SET account_ifsc_fee = 1.00").update();
        assertThat(transfer(sender, source, destination, "5.00", key)).isEqualTo(receipt);
        var failed = transfer(sender, source, destination, "19.25", key());
        assertThat(failed.failureReason()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(failed.feeAmount()).isEqualByComparingTo("0");
        assertThat(reconciliation.state(branch)).isEqualTo(after);
        reconciliation.verify();
    }

    @Test
    void finalFailureReplaysAndNeverCreatesEffects() {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, anotherBranch);
        var reconciliation = new OpeningReconciliation(jdbc);
        var before = reconciliation.state(branch);
        String key = key();
        var failed = transfer(sender, source, destination, "26.00", key);
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.failureReason()).isEqualTo("INSUFFICIENT_FUNDS");
        UUID event = NotificationAssertions.transaction(jdbc, failed.transactionReference());
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        NotificationAssertions.expectEmail(jdbc, event, NotificationType.TRANSACTION_FAILED, event, sender.userId());
        assertThat(transfer(sender, source, destination, "26.00", key)).isEqualTo(failed);
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        NotificationAssertions.expectEmail(jdbc, event, NotificationType.TRANSACTION_FAILED, event, sender.userId());
        rejects("IDEMPOTENCY_CONFLICT", () -> transfer(sender, source, destination, "25.00", key));
        assertThat(reconciliation.state(branch)).isEqualTo(before);
        assertThat(activity(anotherBranch, Status.FAILED).items())
                .filteredOn(item -> item.transactionReference().equals(failed.transactionReference()))
                .singleElement().satisfies(item -> {
                    assertThat(item.branchIds()).containsExactlyInAnyOrder(branch, anotherBranch);
                    assertThat(item.amount()).isEqualByComparingTo("26.00");
                });
        assertThat(activity(anotherBranch, Status.SUCCESS).items())
                .noneMatch(item -> item.transactionReference().equals(failed.transactionReference()));
        reconciliation.verify();
    }

    @Test
    void validatesPolicyOwnershipAndExactAmountWithoutRecordingFailedEffects() {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, anotherBranch);
        jdbc.sql("UPDATE bank_configuration SET transfer_minimum = NULL").update();
        rejects("TRANSFER_POLICY_UNAVAILABLE", () -> transfer(sender, source, destination, "1", key()));
        policy();
        jdbc.sql("UPDATE bank_configuration SET account_ifsc_maximum = 5").update();
        rejects("TRANSFER_LIMIT_EXCEEDED", () -> transfer(sender, source, destination, "5.01", key()));
        for (String invalid : List.of("-1", "0", "0.001", "100000000000000000")) {
            rejects("INVALID_TRANSFER_AMOUNT", () -> transfer(sender, source, destination, invalid, key()));
        }
        rejects("SAME_ACCOUNT_TRANSFER", () -> transfer(sender, source, source, "1.00", key()));
        rejects("SOURCE_ACCOUNT_NOT_FOUND", () -> transfer(recipient, source, destination, "1.00", key()));
        jdbc.sql("UPDATE bank_configuration SET transfer_otp_threshold = 1").update();
        rejects("TRANSFER_AUTHENTICATION_REQUIRED", () -> transfer(sender, source, destination, "1.01", key()));
        assertThat(transfer(sender, source, destination, "1.00", key()).status()).isEqualTo("SUCCESS");
    }

    @Test
    void serializesConcurrentSpendingAndSharesLimitsAcrossCustomerAccounts() throws Exception {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), secondSource = open(sender, AccountType.CURRENT, branch);
        UUID destination = open(recipient, AccountType.SAVINGS, anotherBranch);
        String key = key();
        var duplicate = together(() -> transfer(sender, source, destination, "20.00", key),
                () -> transfer(sender, source, destination, "20.00", key));
        assertThat(duplicate.getFirst()).isEqualTo(duplicate.getLast());
        assertThat(balance(source)).isEqualByComparingTo("5.00");
        var spending = together(() -> transfer(sender, source, destination, "4.00", key()).status(),
                () -> transfer(sender, source, destination, "4.00", key()).status());
        assertThat(spending).containsExactlyInAnyOrder("SUCCESS", "FAILED");
        jdbc.sql("UPDATE bank_configuration SET transfer_daily_maximum = 25, transfer_daily_count = 3").update();
        var aggregate = together(() -> submit(sender, source, destination, Method.ACCOUNT_IFSC),
                () -> submit(sender, secondSource, source, Method.OWN_ACCOUNT));
        assertThat(aggregate).containsExactlyInAnyOrder("SUCCESS", "TRANSFER_LIMIT_EXCEEDED");
        new OpeningReconciliation(jdbc).verify();
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void finalClosureAndTransfersSerializeInBothOrders(boolean closesFirst, boolean incoming) throws Exception {
        Principal owner = createUser(UserRole.CUSTOMER);
        Principal counterparty = createUser(UserRole.CUSTOMER);
        UUID closing = open(owner, AccountType.SAVINGS, branch);
        UUID other = open(counterparty, AccountType.SAVINGS, anotherBranch);
        assertThat(transfer(owner, closing, other, "25.00", key()).status()).isEqualTo("SUCCESS");
        Cooling due = markDueForClosure(closing);

        String key = key();
        String error = incoming ? "DESTINATION_ACCOUNT_NOT_FOUND" : "SOURCE_ACCOUNT_NOT_ELIGIBLE";
        Runnable attempt = incoming ? () -> transfer(counterparty, other, closing, "1.00", key)
                : () -> transfer(owner, closing, other, "1.00", key);
        Runnable reject = () -> rejects(error, attempt);
        Runnable finalizeClosure = () ->
                accountExpiry.expire(due.account(), Account.Status.CLOSURE_COOLING, due.deadline(), due.generation());

        var reconciliation = new OpeningReconciliation(jdbc);
        var before = reconciliation.state(branch);
        var leaderPid = new CompletableFuture<Integer>();
        var waitingPid = new CompletableFuture<Integer>();
        var release = new CountDownLatch(1);
        try (var connection = observerDataSource().getConnection(); var pool = Executors.newFixedThreadPool(2)) {
            var observer = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            observer.sql("SET statement_timeout = '3s'").update();
            var first = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                int pid = backendPid();
                if (closesFirst) {
                    finalizeClosure.run();
                } else {
                    reject.run();
                    tx.setRollbackOnly();
                }
                leaderPid.complete(pid);
                awaitRelease(release);
            }));
            try {
                int blocker = leaderPid.get(8, TimeUnit.SECONDS);
                var second = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                    waitingPid.complete(backendPid());
                    if (closesFirst) {
                        reject.run();
                        tx.setRollbackOnly();
                    } else {
                        finalizeClosure.run();
                    }
                }));
                int waiter = waitingPid.get(8, TimeUnit.SECONDS);
                awaitAccountLock(() -> observer.sql("SELECT :blocker = ANY(pg_blocking_pids(:waiter))")
                        .param("blocker", blocker).param("waiter", waiter).query(Boolean.class).single());
                assertThat(accountStatus(observer, closing)).isEqualTo("CLOSURE_COOLING");
                assertThat(accountBalance(observer, closing)).isEqualByComparingTo("0.00");
                assertThat(accountBalance(observer, other)).isEqualByComparingTo("50.00");
                release.countDown();
                second.get(8, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            first.get(8, TimeUnit.SECONDS);
        }

        finalizeClosure.run();
        reject.run();
        assertThat(accountStatus(jdbc, closing)).isEqualTo("CLOSED");
        assertThat(balance(closing)).isEqualByComparingTo("0.00");
        assertThat(balance(other)).isEqualByComparingTo("50.00");
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_log
                WHERE action = 'ACCOUNT_CLOSURE_COMPLETED' AND entity_type = 'ACCOUNT' AND entity_id = :id
                """).param("id", closing.toString()).query(Long.class).single()).isOne();
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expectAuditEmail(jdbc, "ACCOUNT_CLOSURE_COMPLETED",
                NotificationType.ACCOUNT_CLOSURE_COMPLETED, closing, owner.userId());
        finalizeClosure.run();
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expectAuditEmail(jdbc, "ACCOUNT_CLOSURE_COMPLETED",
                NotificationType.ACCOUNT_CLOSURE_COMPLETED, closing, owner.userId());
        var after = reconciliation.state(branch);
        assertThat(after.successfulEvents()).isEqualTo(before.successfulEvents());
        assertThat(after.ledgerEntries()).isEqualTo(before.ledgerEntries());
        assertThat(after.accountEffects()).isEqualTo(before.accountEffects());
        assertThat(after.branchMovements()).isEqualTo(before.branchMovements());
        reconciliation.verifyTransfers();
    }

    @Test
    void dueScheduledCreditWaitingBehindFinalClosureIsRejectedOnce() throws Exception {
        Principal sender = createUser(UserRole.CUSTOMER);
        Principal recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, anotherBranch);
        UUID closing = open(recipient, AccountType.SAVINGS, branch);
        assertThat(transfer(recipient, closing, source, "25.00", key()).status()).isEqualTo("SUCCESS");
        UUID scheduled = insertDueSchedule(sender, source, closing, seedScheduledPin(source), "5.00", "0");
        Cooling due = markDueForClosure(closing);
        var release = new CountDownLatch(1);
        var locked = new CompletableFuture<Integer>();
        try (var connection = observerDataSource().getConnection(); var pool = Executors.newFixedThreadPool(2)) {
            var observer = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            observer.sql("SET statement_timeout = '2s'").update();
            var finalizer = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                int pid = backendPid();
                accountExpiry.expire(due.account(), Account.Status.CLOSURE_COOLING, due.deadline(), due.generation());
                locked.complete(pid);
                awaitRelease(release);
            }));
            try {
                int blocker = locked.get(8, TimeUnit.SECONDS);
                var worker = pool.submit(() -> scheduledExecution.execute(scheduled));
                awaitAccountLock(() -> observer.sql("""
                        SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND :blocker = ANY(pg_blocking_pids(pid)))
                        """).param("blocker", blocker).query(Boolean.class).single());
                assertThat(accountStatus(observer, closing)).isEqualTo("CLOSURE_COOLING");
                release.countDown();
                worker.get(8, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            finalizer.get(8, TimeUnit.SECONDS);
        }

        scheduledExecution.execute(scheduled);
        assertThat(scheduledAuditReason(scheduled)).isEqualTo("RECIPIENT_ADDRESS_CHANGED");
        assertThat(accountStatus(jdbc, closing)).isEqualTo("CLOSED");
        assertThat(balance(closing)).isEqualByComparingTo("0.00");
        assertThat(balance(source)).isEqualByComparingTo("50.00");
        assertThat(jdbc.sql("""
                SELECT count(*) FROM financial_transaction f
                JOIN transaction_party p ON p.financial_transaction_id = f.id
                WHERE p.account_id = :source AND f.payment_method = 'UPI'
                """).param("source", source).query(Long.class).single()).isZero();
        new OpeningReconciliation(jdbc).verifyTransfers();
    }

    private Cooling markDueForClosure(UUID closing) {
        return jdbc.sql("""
                UPDATE account SET status = 'CLOSURE_COOLING', closure_cooling_ends_at = clock_timestamp()
                WHERE id = :id
                RETURNING closure_cooling_ends_at, updated_at
                """).param("id", closing).query((row, index) -> new Cooling(closing,
                        row.getObject("closure_cooling_ends_at", OffsetDateTime.class).toInstant(),
                        row.getObject("updated_at", OffsetDateTime.class).toInstant())).single();
    }

    private PGSimpleDataSource observerDataSource() {
        var dataSource = new PGSimpleDataSource();
        dataSource.setUrl(postgres.getJdbcUrl());
        dataSource.setUser(postgres.getUsername());
        dataSource.setPassword(postgres.getPassword());
        return dataSource;
    }

    @Test
    void oppositeDirectionTransfersUseTheSameLockOrder() throws Exception {
        Principal left = createUser(UserRole.CUSTOMER), right = createUser(UserRole.CUSTOMER);
        UUID first = open(left, AccountType.CURRENT, branch), second = open(right, AccountType.CURRENT, anotherBranch);
        var result = together(() -> transfer(left, first, second, "3.00", key()).status(),
                () -> transfer(right, second, first, "4.00", key()).status());
        assertThat(result).containsExactly("SUCCESS", "SUCCESS");
        assertThat(balance(first)).isEqualByComparingTo("26.00");
        assertThat(balance(second)).isEqualByComparingTo("24.00");
        new OpeningReconciliation(jdbc).verify();
    }

    @Test
    void failedAuditRollsBackThePostingAndTheKey() {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, anotherBranch);
        var reconciliation = new OpeningReconciliation(jdbc);
        var before = reconciliation.state(branch);
        String key = key();
        jdbc.sql("""
                CREATE FUNCTION fixture_reject_transfer_audit() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.action = 'IMMEDIATE_TRANSFER' THEN
                        RAISE EXCEPTION 'test rejection of transfer audit';
                    END IF;
                    RETURN NEW;
                END;
                $$
                """).update();
        jdbc.sql("""
                CREATE TRIGGER reject_transfer_audit BEFORE INSERT ON audit_log
                FOR EACH ROW EXECUTE FUNCTION fixture_reject_transfer_audit()
                """).update();
        try {
            assertThatThrownBy(() -> transfer(sender, source, destination, "5.00", key)).isInstanceOf(RuntimeException.class);
        } finally {
            jdbc.sql("DROP TRIGGER reject_transfer_audit ON audit_log").update();
            jdbc.sql("DROP FUNCTION fixture_reject_transfer_audit()").update();
        }
        assertThat(reconciliation.state(branch)).isEqualTo(before);
        assertThat(balance(source)).isEqualByComparingTo("25");
        assertThat(balance(destination)).isEqualByComparingTo("25");
        assertThat(transfer(sender, source, destination, "5.00", key).status()).isEqualTo("SUCCESS");
        reconciliation.verify();
    }

    @Test
    void transferAndOpeningShareBranchLocksAndRejectInactiveAccounts() throws Exception {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        Principal newOwner = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.CURRENT, branch), destination = open(recipient, AccountType.SAVINGS, anotherBranch);
        var results = together(() -> transfer(sender, source, destination, "3.00", key()).status(),
                () -> open(newOwner, AccountType.SAVINGS, anotherBranch).toString());
        assertThat(results.getFirst()).isEqualTo("SUCCESS");
        assertThat(balance(UUID.fromString(results.getLast()))).isEqualByComparingTo("25.00");
        jdbc.sql("""
                UPDATE account SET status = 'SUSPENDED', suspended_until = now() + interval '1 day'
                WHERE id = :id
                """).param("id", destination).update();
        rejects("DESTINATION_ACCOUNT_NOT_FOUND", () -> transfer(sender, source, destination, "1.00", key()));
        rejects("SOURCE_ACCOUNT_NOT_ELIGIBLE", () -> transfer(recipient, destination, source, "1.00", key()));
        assertThatThrownBy(() -> jdbc.sql("UPDATE account SET balance = balance + 1 WHERE id = :id")
                .param("id", source).update()).hasMessageContaining("Customer balance change requires a matching account effect");
        new OpeningReconciliation(jdbc).verify();
    }

    @Test
    void ifscIsUniqueGeneratedAndImmutable() {
        String first = jdbc.sql("SELECT ifsc FROM branch WHERE id = :id").param("id", branch).query(String.class).single();
        String second = jdbc.sql("SELECT ifsc FROM branch WHERE id = :id").param("id", anotherBranch).query(String.class).single();
        assertThat(first).matches("APEX0[0-9]{6}").isNotEqualTo(second);
        assertThat(second).matches("APEX0[0-9]{6}");
        assertThatThrownBy(() -> jdbc.sql("UPDATE branch SET ifsc = 'APEX0999999' WHERE id = :id")
                .param("id", branch).update()).hasMessageContaining("Branch IFSC is immutable");
    }

    @Test
    void scheduledPaymentSettlesOnceAtTheLowerFeeAndRetainsAnInsufficientFundsEvent() throws Exception {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, anotherBranch);
        UUID pinRevision = seedScheduledPin(source);
        var first = insertDueSchedule(sender, source, destination, pinRevision, "5.00", "1.00");
        jdbc.sql("UPDATE bank_configuration SET upi_fee = .75").update();

        var sync = org.mockito.Mockito.mock(ScheduledPaymentSyncWorker.class);
        org.mockito.Mockito.when(sync.synchronizeNext(org.mockito.ArgumentMatchers.any()))
                .thenReturn(ScheduledPaymentSyncWorker.Outcome.IDLE);
        var recovery = new ScheduledPaymentRecovery(scheduledRead, scheduledExecution, sync, scheduleSync);
        try (var queue = WakeFixture.forExistingWork(transactions, jdbc, java.time.Clock.systemUTC(),
                (job, slot) -> recovery.recover(() -> 120_000), "SCHEDULED_PAYMENT_RECOVERY")) {
            assertThat(queue.repair("SCHEDULED_PAYMENT_RECOVERY")).isTrue();
            var recoveryWake = queue.messages.getFirst();
            together(() -> executeSchedule(first), () -> {
                queue.deliver(recoveryWake, 150_000);
                return first;
            });
            queue.deliver(recoveryWake, 150_000);
        }
        scheduledExecution.execute(first);

        assertThat(balance(source)).isEqualByComparingTo("19.25");
        assertThat(balance(destination)).isEqualByComparingTo("30.00");
        assertThat(scheduledAuditReason(first)).isEqualTo("SCHEDULED_PAYMENT_SUCCEEDED");
        var unfunded = insertDueSchedule(sender, source, destination, pinRevision, "20.00", "1.00");
        scheduledExecution.execute(unfunded);
        assertThat(scheduledAuditReason(unfunded)).isEqualTo("INSUFFICIENT_FUNDS");
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.SCHEDULE_SUCCEEDED, first, sender.userId());
        NotificationAssertions.expect(jdbc, NotificationType.SCHEDULE_FAILED, unfunded, sender.userId());
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        var scheduledTransfers = jdbc.sql("""
                SELECT f.status, f.id FROM financial_transaction f
                JOIN transaction_party p ON p.financial_transaction_id = f.id AND p.transfer_role = 'SOURCE'
                WHERE p.account_id = :source AND f.payment_method = 'UPI'
                """).param("source", source).query((row, index) -> java.util.Map.entry(
                        row.getString("status"), row.getObject("id", UUID.class))).list();
        assertThat(scheduledTransfers).hasSize(2);
        for (var entry : scheduledTransfers) {
            UUID event = entry.getValue();
            if (entry.getKey().equals("SUCCESS")) {
                NotificationAssertions.expectEmail(jdbc, event, NotificationType.TRANSACTION_SUCCESS,
                        event, recipient.userId());
            } else {
                NotificationAssertions.expectEmail(jdbc, event, NotificationType.TRANSACTION_FAILED, event);
            }
        }
        assertThat(jdbc.sql("""
                SELECT status || ':' || fee_amount::text FROM financial_transaction
                JOIN transaction_party p ON p.financial_transaction_id = financial_transaction.id
                WHERE payment_method = 'UPI' AND p.account_id = :source AND p.transfer_role = 'SOURCE'
                """).param("source", source).query(String.class).list())
                .containsExactlyInAnyOrder("SUCCESS:0.75", "FAILED:0.00");
        assertThat(balance(source)).isEqualByComparingTo("19.25");
        assertThat(balance(destination)).isEqualByComparingTo("30.00");
        new OpeningReconciliation(jdbc).verify();
    }

    @Test
    void scheduledPolicyRejectionsCommitRemovalWithoutCreatingFinancialHistory() {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, anotherBranch);
        UUID pinRevision = seedScheduledPin(source);
        var higherFee = insertDueSchedule(sender, source, destination, pinRevision, "5.00", "0.50");
        jdbc.sql("UPDATE bank_configuration SET upi_fee = .75").update();
        scheduledExecution.execute(higherFee);
        assertThat(scheduledAuditReason(higherFee)).isEqualTo("AUTHORIZED_FEE_EXCEEDED");

        jdbc.sql("UPDATE bank_configuration SET transfer_daily_count = 1").update();
        assertThat(transfer(sender, source, destination, "1.00", key()).status()).isEqualTo("SUCCESS");
        var dailyLimit = insertDueSchedule(sender, source, destination, pinRevision, "5.00", "1.00");
        scheduledExecution.execute(dailyLimit);
        assertThat(scheduledAuditReason(dailyLimit)).isEqualTo("TRANSFER_LIMIT_EXCEEDED");
        assertThat(jdbc.sql("""
                SELECT count(*) FROM financial_transaction JOIN transaction_party p ON p.financial_transaction_id = financial_transaction.id
                WHERE payment_method = 'UPI' AND p.account_id = :source
                """).param("source", source).query(Long.class).single()).isZero();
    }

    @Test
    void scheduledPaymentChecksEarliestTimeDeadlineCredentialRevisionAndCurrentOtpPolicy() {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, branch);
        UUID revision = seedScheduledPin(source);
        UUID future = insertSchedule(sender, source, destination, revision, "5.00", "0", 600);
        var expired = insertSchedule(sender, source, destination, revision, "5.00", "0", -601);
        var changedPin = insertDueSchedule(sender, source, destination, revision, "5.00", "0");
        jdbc.sql("UPDATE customer_upi_pin SET revision = :new WHERE revision = :old")
                .param("new", UUID.randomUUID()).param("old", revision).update();
        var currentPin = jdbc.sql("SELECT revision FROM customer_upi_pin WHERE customer_id = (SELECT customer_id FROM account WHERE id = :id)")
                .param("id", source).query(UUID.class).single();
        var newOtpPolicy = insertDueSchedule(sender, source, destination, currentPin, "5.00", "0");
        jdbc.sql("UPDATE bank_configuration SET transfer_otp_threshold = 1").update();

        scheduledExecution.execute(future);
        assertThat(jdbc.sql("SELECT status FROM scheduled_payment WHERE id = :id").param("id", future)
                .query(String.class).single()).isEqualTo("SCHEDULED");
        assertThat(scheduledAuditReason(executeSchedule(expired))).isEqualTo("SCHEDULE_EXPIRED");
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.SCHEDULE_MISSED, expired, sender.userId());
        assertThat(scheduledAuditReason(executeSchedule(changedPin))).isEqualTo("SOURCE_AUTHORIZATION_INVALIDATED");
        assertThat(scheduledAuditReason(executeSchedule(newOtpPolicy))).isEqualTo("SCHEDULED_AUTHORIZATION_INSUFFICIENT");
        assertThat(balance(source)).isEqualByComparingTo("25.00");
        assertThat(balance(destination)).isEqualByComparingTo("25.00");
    }

    @Test
    void cancellationPreservesTheActiveRegistrationLeaseAndFencesItsOutcome() {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, branch);
        UUID id = insertSchedule(sender, source, destination, seedScheduledPin(source), "5.00", "0", 600);
        var registration = scheduleSync.claimPayment(id).orElseThrow();
        assertThat(registration.desiredState()).isEqualTo(DesiredState.PRESENT);
        rejects("SCHEDULE_NOT_FOUND", () -> scheduledPaymentCommands.cancel(recipient, id));

        scheduledPaymentCommands.cancel(sender, id);

        assertThat(scheduleSync.canSynchronize(registration)).isFalse();
        assertThat(scheduleSync.claimPayment(id)).isEmpty();
        assertThat(scheduleSync.markSynchronized(registration)).isFalse();
        assertThat(scheduleSync.markFailed(registration, "AWS_SCHEDULER_REQUEST_FAILED", 5)).isFalse();
        scheduleSync.requeueAbsence(id);
        scheduleSync.release(registration);
        var deletion = scheduleSync.claimPayment(id).orElseThrow();
        assertThat(deletion.desiredState()).isEqualTo(DesiredState.ABSENT);
        assertThat(deletion.revision()).isGreaterThan(registration.revision());
        assertThat(scheduleSync.markSynchronized(deletion)).isTrue();
        scheduledExecution.execute(id);
        assertThat(balance(source)).isEqualByComparingTo("25.00");
    }

    @Test
    void concurrentExecutionAndCancellationHaveOneTerminalResult() throws Exception {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, branch);
        UUID id = insertDueSchedule(sender, source, destination, seedScheduledPin(source), "5.00", "0");

        together(() -> executeSchedule(id), () -> {
            try {
                scheduledPaymentCommands.cancel(sender, id);
            } catch (ApexBankException cancelledTooLate) {
                assertThat(cancelledTooLate.getErrorCode()).isEqualTo("SCHEDULE_NOT_FOUND");
            }
            return id;
        });

        var action = jdbc.sql("SELECT action FROM audit_log WHERE entity_type = 'SCHEDULED_PAYMENT' AND entity_id = :id")
                .param("id", id.toString()).query(String.class).single();
        assertThat(action).isIn("SCHEDULED_PAYMENT_CANCELLED", "SCHEDULED_PAYMENT_SUCCEEDED");
        assertThat(balance(source)).isEqualByComparingTo(action.equals("SCHEDULED_PAYMENT_SUCCEEDED") ? "20.00" : "25.00");
        assertThat(scheduleSync.claimPayment(id).orElseThrow().desiredState()).isEqualTo(DesiredState.ABSENT);
    }

    @Test
    void verifiesV42GuardAndBackfillsV43OnAnExistingInstruction() {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, branch);
        UUID id = insertSchedule(sender, source, destination, seedScheduledPin(source), "5.00", "0", 600);
        assertThatThrownBy(() -> jdbc.sql("UPDATE scheduled_payment SET amount = 6 WHERE id = :id")
                .param("id", id).update()).hasMessageContaining("Invalid scheduled payment update");

        String schema = "schedule_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        var upgrade = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .baselineVersion("42").target("43").load();
        try {
            upgrade.baseline();
            // Clone the V42 table shape without V43's trigger and install V43 over a populated fixture.
            jdbc.sql("CREATE TABLE " + schema + ".scheduled_payment (LIKE public.scheduled_payment INCLUDING ALL)").update();
            jdbc.sql("INSERT INTO " + schema + ".scheduled_payment SELECT * FROM public.scheduled_payment WHERE id = :id")
                    .param("id", id).update();
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(1);
            upgrade.validate();
            assertThat(jdbc.sql("""
                    SELECT desired_state || ':' || revision
                    FROM %s.scheduled_payment_sync sync
                    JOIN %s.scheduled_payment payment ON payment.id = sync.scheduled_payment_id
                    WHERE payment.id = :id AND payment.scheduled_at = sync.scheduled_at
                      AND payment.execution_deadline = sync.execution_deadline
                    """.formatted(schema, schema)).param("id", id).query(String.class).single()).isEqualTo("PRESENT:1");
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("DELETE FROM " + schema + ".scheduled_payment WHERE id = :id").param("id", id).update();
                assertThat(jdbc.sql("SELECT desired_state FROM " + schema + ".scheduled_payment_sync WHERE scheduled_payment_id = :id")
                        .param("id", id).query(String.class).single()).isEqualTo("ABSENT");
                tx.setRollbackOnly();
            });
            assertThat(jdbc.sql("SELECT desired_state FROM " + schema + ".scheduled_payment_sync WHERE scheduled_payment_id = :id")
                    .param("id", id).query(String.class).single()).isEqualTo("PRESENT");
            var recoveryUpgrade = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                    .target("44").load();
            assertThat(recoveryUpgrade.migrate().migrationsExecuted).isOne();
            recoveryUpgrade.validate();
            assertThat(jdbc.sql("""
                    SELECT desired_state = 'PRESENT' AND revision = 1 AND execution_retry_at IS NULL
                    FROM %s.scheduled_payment_sync WHERE scheduled_payment_id = :id
                    """.formatted(schema)).param("id", id).query(Boolean.class).single()).isTrue();
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void executionDeferralLetsLaterRecoveryCandidatesThrough(boolean expired) {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, branch);
        UUID revision = seedScheduledPin(source);
        int earlierOffset = expired ? -720 : -120;
        UUID earlier = insertSchedule(sender, source, destination, revision, "5.00", "0", earlierOffset);
        UUID later = insertSchedule(sender, source, destination, revision, "5.00", "0", earlierOffset + 5);
        try {
            assertThat(scheduledRead.findRecoveryCandidates(expired, 1)).containsExactly(earlier);
            scheduleSync.deferRecovery(earlier);
            NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
            NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
            assertThat(jdbc.sql("SELECT count(*) FROM notification WHERE reference_id = :schedule")
                    .param("schedule", earlier).query(Long.class).single()).isZero();
            assertThat(scheduledRead.findRecoveryCandidates(expired, 10)).contains(later).doesNotContain(earlier);
            jdbc.sql("""
                    UPDATE scheduled_payment_sync SET execution_retry_at = clock_timestamp() - INTERVAL '1 second'
                    WHERE scheduled_payment_id = :id
                    """).param("id", earlier).update();
            assertThat(scheduledRead.findRecoveryCandidates(expired, 2)).containsExactly(later, earlier);
            scheduledExecution.execute(earlier);
            assertThat(scheduleSync.claimPayment(earlier).orElseThrow().desiredState()).isEqualTo(DesiredState.ABSENT);
        } finally {
            jdbc.sql("DELETE FROM scheduled_payment WHERE id IN (:earlier, :later)")
                    .param("earlier", earlier).param("later", later).update();
        }
    }

    @Test
    void financialPostingAndAuditRollBackWhenTerminalDeletionFails() {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, branch);
        UUID id = insertDueSchedule(sender, source, destination, seedScheduledPin(source), "5.00", "0");
        jdbc.sql("""
                CREATE FUNCTION fail_test_schedule_deletion() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'test-only terminal write failure' USING ERRCODE = '40001'; END;
                $$
                """).update();
        try {
            jdbc.sql("""
                    CREATE TRIGGER fail_test_schedule_deletion BEFORE DELETE ON scheduled_payment
                    FOR EACH ROW WHEN (OLD.id = '%s') EXECUTE FUNCTION fail_test_schedule_deletion()
                    """.formatted(id)).update();
            assertThatThrownBy(() -> scheduledExecution.execute(id)).isInstanceOf(RuntimeException.class);
            assertThat(balance(source)).isEqualByComparingTo("25.00");
            assertThat(balance(destination)).isEqualByComparingTo("25.00");
            assertThat(jdbc.sql("SELECT status FROM scheduled_payment WHERE id = :id").param("id", id)
                    .query(String.class).single()).isEqualTo("SCHEDULED");
            assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :id").param("id", id.toString())
                    .query(Long.class).single()).isZero();
        } finally {
            jdbc.sql("DROP FUNCTION fail_test_schedule_deletion() CASCADE").update();
        }
        var sync = org.mockito.Mockito.mock(ScheduledPaymentSyncWorker.class);
        org.mockito.Mockito.when(sync.synchronizeNext(org.mockito.ArgumentMatchers.any()))
                .thenReturn(ScheduledPaymentSyncWorker.Outcome.IDLE);
        var recovery = new ScheduledPaymentRecovery(scheduledRead, scheduledExecution, sync, scheduleSync);
        WakeFixture.dispatchDue(transactions, jdbc, java.time.Clock.systemUTC(), "SCHEDULED_PAYMENT_RECOVERY",
                () -> recovery.recover(() -> 120_000));
        scheduledExecution.execute(id);
        assertThat(scheduledAuditReason(id)).isEqualTo("SCHEDULED_PAYMENT_SUCCEEDED");
        assertThat(balance(source)).isEqualByComparingTo("20.00");
    }

    private UUID seedScheduledPin(UUID source) {
        UUID revision = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO customer_upi_pin (customer_id, revision, pin_hash, updated_at)
                SELECT customer_id, :revision, '$argon2id$fixture', clock_timestamp() FROM account WHERE id = :source
                """).param("revision", revision).param("source", source).update();
        return revision;
    }

    private UUID insertDueSchedule(Principal sender, UUID source, UUID receiver, UUID pinRevision, String amount, String fee) {
        return insertSchedule(sender, source, receiver, pinRevision, amount, fee, -60);
    }

    private UUID insertSchedule(Principal sender, UUID source, UUID receiver, UUID pinRevision,
                                String amount, String fee, int offsetSeconds) {
        return new TransactionTemplate(transactions).execute(tx -> {
            Instant due = jdbc.sql("SELECT clock_timestamp() + :offset * interval '1 second'")
                    .param("offset", offsetSeconds).query(OffsetDateTime.class)
                    .single().toInstant();
            long authRevision = jdbc.sql("SELECT auth_revision FROM user_account WHERE id = :user")
                    .param("user", sender.userId()).query(Long.class).single();
            return scheduledPayments.saveAndFlush(ScheduledPayment.create(sender.userId(),
                    scheduledParty(source), scheduledParty(receiver), null, new Money(new BigDecimal(amount)),
                    new Money(new BigDecimal(fee)), null, pinRevision, authRevision, false, due, due.minusSeconds(60)))
                    .getId();
        });
    }

    private Party scheduledParty(UUID account) {
        return jdbc.sql("SELECT id, customer_id, upi_address FROM upi WHERE account_id = :account AND type = 'DEFAULT_PHONE'")
                .param("account", account).query((row, index) -> new Party(row.getObject("customer_id", UUID.class),
                        account, row.getObject("id", UUID.class), row.getString("upi_address"))).single();
    }

    private UUID executeSchedule(UUID schedule) {
        scheduledExecution.execute(schedule);
        return schedule;
    }

    private String scheduledAuditReason(UUID schedule) {
        assertThat(jdbc.sql("SELECT count(*) FROM scheduled_payment WHERE id = :id")
                .param("id", schedule).query(Long.class).single()).isZero();
        return jdbc.sql("""
                SELECT coalesce(reason, action) FROM audit_log
                WHERE entity_type = 'SCHEDULED_PAYMENT' AND entity_id = :id AND actor_role IS NULL AND user_account_id IS NULL
                """).param("id", schedule.toString()).query(String.class).single();
    }

    private String submit(Principal sender, UUID source, UUID destination, Method method) {
        try {
            return transfers.execute(sender, source, destination, method, BigDecimal.ONE, null, key()).status();
        } catch (ApexBankException rejected) {
            return rejected.getErrorCode();
        }
    }

    private static void rejects(String error, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ApexBankException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo(error));
    }

    private Receipt transfer(Principal sender, UUID source, UUID destination, String amount, String key) {
        return transfers.execute(sender, source, destination, Method.ACCOUNT_IFSC, new BigDecimal(amount), "Fixture transfer", key);
    }

    private UUID open(Principal owner, AccountType type, UUID branch) {
        return open.open(owner, key(), type, branch).accountId();
    }

    private BigDecimal balance(UUID account) {
        return accountBalance(jdbc, account);
    }

    private static BigDecimal accountBalance(JdbcClient connection, UUID account) {
        return connection.sql("SELECT balance FROM account WHERE id = :id")
                .param("id", account).query(BigDecimal.class).single();
    }

    private BigDecimal ledgerBalance(String code) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = :code")
                .param("code", code).query(BigDecimal.class).single();
    }

    private Principal createUser(UserRole role) {
        return new TransactionTemplate(transactions).execute(tx -> {
            var user = persistUser(role);
            if (role == UserRole.CUSTOMER) {
                entities.flush();
                UUID customer = customers.create(user.getId(), new CustomerIdentityService.Profile("Fixture Customer",
                        LocalDate.of(1998, 1, 1), user.getLoginId() + "@transfer.test", Long.toString(8_200_000_000L + ++phone),
                        new CustomerIdentityService.Address("Fixture Address", null, "Pune", "Maharashtra", "411001", "IN"), null),
                        false, false);
                upis.reserve(customer);
            } else {
                entities.persist(Employee.create(user, "TRANSFER-ADMIN", "Fixture Admin", "admin@transfer.test", Instant.now()));
            }
            return new Principal(user.getId(), role.name());
        });
    }

    private UserAccount persistUser(UserRole role) {
        var user = UserAccount.create("transfer-" + key().substring(0, 18), "fixture-hash", role, Instant.now());
        entities.persist(user);
        return user;
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static <T> List<T> together(Callable<T> first, Callable<T> second) throws Exception {
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var left = executor.submit(() -> { start.await(); return first.call(); });
            var right = executor.submit(() -> { start.await(); return second.call(); });
            start.countDown();
            return List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
        }
    }

    private static String accountStatus(JdbcClient connection, UUID account) {
        return connection.sql("SELECT status FROM account WHERE id = :id")
                .param("id", account).query(String.class).single();
    }

    private int backendPid() {
        jdbc.sql("SET LOCAL statement_timeout = '8s'").update();
        return jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single();
    }

    private static void awaitAccountLock(BooleanSupplier blocked) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (System.nanoTime() < deadline) {
            if (blocked.getAsBoolean()) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(15));
        }
        throw new AssertionError("PostgreSQL did not report the expected account lock wait");
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(8, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting to release the account lock");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while holding the fixture account lock", interrupted);
        }
    }

    private record Cooling(UUID account, Instant deadline, Instant generation) {}

    private record Principal(UUID userId, String role) implements AuthenticatedIdentity {
        @Override
        public String getName() {
            return userId.toString();
        }
    }
}
