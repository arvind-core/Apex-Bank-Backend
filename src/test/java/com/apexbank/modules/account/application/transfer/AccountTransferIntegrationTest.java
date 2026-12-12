package com.apexbank.modules.account.application.transfer;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.opening.OpenCustomerAccount;
import com.apexbank.modules.account.domain.AccountType;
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
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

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
    @Autowired private JdbcClient jdbc;
    @Autowired private EntityManager entities;
    @Autowired private CustomerIdentityService customers;
    @Autowired private DefaultUpiReservationService upis;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private OpenCustomerAccount open;
    @Autowired private CreateBranch createBranch;
    @Autowired private InjectCentralFunds inject;
    @Autowired private ExecuteAccountTransfer transfers;
    private UUID branch;
    private UUID anotherBranch;
    private int phone;

    @BeforeAll
    void setup() {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                    otp_resend_cooldown_seconds, initial_branch_funding, initial_savings_account_funding,
                    initial_current_account_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 5.00, 25.00, 25.00, now(), now())
                """).update();
        Principal admin = createUser(UserRole.ADMIN);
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
                    account_ifsc_maximum = NULL, account_ifsc_fee = 0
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
        assertThat(outcome.feeAmount()).isEqualByComparingTo("0.00");
        assertThat(balance(source)).isEqualByComparingTo("19.75");
        assertThat(balance(destination)).isEqualByComparingTo("30.25");
        var after = reconciliation.state(branch);
        assertThat(after.ledgerEntries()).isEqualTo(before.ledgerEntries() + 2);
        assertThat(after.branchMovements()).isEqualTo(before.branchMovements());
        assertThat(after.deposits()).isEqualByComparingTo(before.deposits());
        assertThat(after.branchFunds()).isEqualByComparingTo(before.branchFunds());
        assertThat(after.central()).isEqualByComparingTo(before.central());
        reconciliation.verify();
    }

    @Test
    void crossBranchTransferMovesOnlyDepositsAndBalancesTheJournal() {
        Principal sender = createUser(UserRole.CUSTOMER), recipient = createUser(UserRole.CUSTOMER);
        UUID source = open(sender, AccountType.SAVINGS, branch), destination = open(recipient, AccountType.SAVINGS, anotherBranch);
        var reconciliation = new OpeningReconciliation(jdbc);
        var before = reconciliation.state(branch);
        var other = reconciliation.state(anotherBranch);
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
        reconciliation.verify();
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
        assertThat(transfer(sender, source, destination, "26.00", key)).isEqualTo(failed);
        rejects("IDEMPOTENCY_CONFLICT", () -> transfer(sender, source, destination, "25.00", key));
        assertThat(reconciliation.state(branch)).isEqualTo(before);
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
        return jdbc.sql("SELECT balance FROM account WHERE id = :id").param("id", account).query(BigDecimal.class).single();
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

    private record Principal(UUID userId, String role) implements AuthenticatedIdentity {
        @Override
        public String getName() {
            return userId.toString();
        }
    }
}
