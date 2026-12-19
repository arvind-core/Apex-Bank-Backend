package com.apexbank.modules.account.infrastructure.persistence;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.finance.application.central.AllocateInitialBranchFunds;
import com.apexbank.modules.finance.domain.ledger.CentralLedgerMovement;
import com.apexbank.modules.finance.domain.ledger.EntrySide;
import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import com.apexbank.modules.finance.domain.ledger.LedgerEntry;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction;
import com.apexbank.modules.finance.domain.transaction.TransactionParty;
import com.apexbank.modules.organization.domain.branch.BranchManagerAssignment;
import com.apexbank.shared.money.Money;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Locale;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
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

@SpringBootTest(properties = "spring.datasource.hikari.pool-name=account-persistence-tests")
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class AccountPersistenceIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-12-12T00:00:00Z");
    private static final AtomicInteger PHONE_SUFFIX = new AtomicInteger();

    @Autowired private DataSource dataSource;
    @Autowired private EntityManager entities;
    @Autowired private JdbcClient jdbc;
    @Autowired private BankConfigurationService configuration;
    @Autowired private AllocateInitialBranchFunds branchFunding;
    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    void persistsTwoAccountTypesAtDifferentBranchesWithGeneratedStringNumbers() {
        UUID customer = insertCustomer();
        UUID firstBranch = insertBranch();
        UUID secondBranch = insertBranch();

        Account savings = open(customer, firstBranch, AccountType.SAVINGS);
        Account current = open(customer, secondBranch, AccountType.CURRENT);

        assertThat(savings.getAccountNumber()).matches("0[0-9]{11}").isNotEqualTo(current.getAccountNumber());
        assertThat(current.getAccountNumber()).matches("0[0-9]{11}");
        assertThat(savings.getBranchId()).isEqualTo(firstBranch);
        assertThat(current.getBranchId()).isEqualTo(secondBranch);
        assertThat(current.getCustomerId()).isEqualTo(customer);
        assertThat(current.getStatus()).isEqualTo(Account.Status.ACTIVE);
        assertThat(current.balance()).isEqualTo(Money.ZERO);
        assertThat(current.getCreatedAt()).isEqualTo(NOW);
    }

    @Test
    void concurrentTransactionsGetDistinctNumbers() throws Exception {
        int count = 6;
        UUID branch = insertBranch();
        List<UUID> customers = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            customers.add(insertCustomer());
        }
        var ready = new CountDownLatch(count);
        var start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(count)) {
            var pending = new ArrayList<Future<String>>();
            for (UUID customer : customers) {
                pending.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for concurrent account inserts");
                    }
                    return open(customer, branch, AccountType.SAVINGS).getAccountNumber();
                }));
            }
            boolean readyInTime = ready.await(10, TimeUnit.SECONDS);
            start.countDown();
            assertThat(readyInTime).isTrue();
            List<String> numbers = new ArrayList<>();
            for (Future<String> result : pending) {
                numbers.add(result.get(15, TimeUnit.SECONDS));
            }
            assertThat(numbers).doesNotHaveDuplicates().allMatch(number -> number.matches("[0-9]{12}"));
        }
    }

    @Test
    void requiresExistingCustomerAndBranch() {
        UUID customer = insertCustomer();
        UUID branch = insertBranch();
        assertThatThrownBy(() -> open(UUID.randomUUID(), branch, AccountType.SAVINGS))
                .hasStackTraceContaining("account_customer_id_fkey");
        assertThatThrownBy(() -> open(customer, UUID.randomUUID(), AccountType.SAVINGS))
                .hasStackTraceContaining("account_branch_id_fkey");
    }

    @Test
    void activeSuspendedAndCoolingAccountsOccupyTheTypeSlotUntilFinalClosure() {
        UUID customer = insertCustomer();
        UUID branch = insertBranch();
        Account account = open(customer, branch, AccountType.SAVINGS);

        rejectsDuplicate(customer, branch);
        change(account, "status = 'SUSPENDED', suspended_until = created_at + interval '1 day'");
        rejectsDuplicate(customer, branch);
        change(account, "status = 'CLOSURE_COOLING', suspended_until = NULL, "
                + "closure_cooling_ends_at = created_at + interval '1 day'");
        rejectsDuplicate(customer, branch);
        change(account, "status = 'CLOSED', closure_cooling_ends_at = NULL, closed_at = updated_at");

        Account replacement = open(customer, branch, AccountType.SAVINGS);
        assertThat(replacement.getAccountNumber()).isNotEqualTo(account.getAccountNumber());
        assertThat(jdbc.sql("SELECT status FROM account WHERE id = :id").param("id", account.getId())
                .query(String.class).single()).isEqualTo("CLOSED");
        rejects(account, "status = 'ACTIVE', closed_at = NULL", "Final account closure is immutable");
        rejects(account, "closed_at = closed_at + interval '1 day'", "Final account closure is immutable");
        assertThatThrownBy(() -> jdbc.sql("UPDATE account SET account_number = :number WHERE id = :id")
                .param("number", account.getAccountNumber()).param("id", replacement.getId()).update())
                .hasStackTraceContaining("Customer account identity is immutable");
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO account
                    (id, account_number, customer_id, branch_id, account_type, balance, status, created_at, updated_at)
                VALUES (:id, :number, :customer, :branch, 'CURRENT', 0, 'ACTIVE', now(), now())
                """).param("id", UUID.randomUUID()).param("number", account.getAccountNumber())
                .param("customer", customer).param("branch", branch).update())
                .hasStackTraceContaining("account_account_number_key");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "id = gen_random_uuid()", "account_number = '123456789012'", "customer_id = gen_random_uuid()",
            "account_type = 'CURRENT'", "created_at = created_at - interval '1 day'"
    })
    void accountIdentityAndOwnershipCannotBeRewritten(String assignment) {
        Account account = open(insertCustomer(), insertBranch(), AccountType.SAVINGS);
        rejects(account, assignment, "Customer account identity is immutable");
    }

    @Test
    void requiresRelocationEvidenceAndProtectsPermanentRecords() {
        Account account = open(insertCustomer(), insertBranch(), AccountType.CURRENT);
        UUID branch = insertBranch();
        assertThatThrownBy(() -> jdbc.sql("UPDATE account SET branch_id = :branch WHERE id = :id")
                .param("branch", branch).param("id", account.getId()).update())
                .hasStackTraceContaining("Account branch change requires reconciled relocation evidence");
        assertThat(jdbc.sql("SELECT account_number FROM account WHERE id = :id AND branch_id = :branch")
                .param("branch", account.getBranchId()).param("id", account.getId()).query(String.class).single())
                .isEqualTo(account.getAccountNumber());
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM account WHERE id = :id").param("id", account.getId()).update())
                .hasStackTraceContaining("Customer account records are permanent");
        assertThatThrownBy(() -> jdbc.sql("TRUNCATE account").update())
                .hasStackTraceContaining("cannot truncate a table referenced in a foreign key constraint");
        assertThatThrownBy(() -> jdbc.sql("TRUNCATE account CASCADE").update())
                .hasStackTraceContaining("Customer account records are permanent");
    }

    @Test
    void validatesNumberProductBalanceAndLifecycleInPostgreSQL() {
        UUID customer = insertCustomer();
        UUID branch = insertBranch();
        assertThatThrownBy(() -> insertAccount(customer, branch, "１２３４５６７８９０１２", "SAVINGS"))
                .hasStackTraceContaining("chk_account_number");
        assertThatThrownBy(() -> insertAccount(customer, branch, "123456789012", "CREDIT"))
                .hasStackTraceContaining("chk_account_type");
        Account account = open(customer, branch, AccountType.SAVINGS);
        rejects(account, "balance = -0.01", "chk_account_balance");
        rejects(account, "balance = 'NaN'", "chk_account_balance");
        rejects(account, "balance = 'Infinity'", "numeric field overflow");
        rejects(account, "balance = 100000000000000000.00", "numeric field overflow");
        rejects(account, "status = 'UNKNOWN'", "chk_account_status");
        rejects(account, "status = 'SUSPENDED'", "chk_account_lifecycle");
        rejects(account, "status = 'CLOSURE_COOLING'", "chk_account_lifecycle");
        rejects(account, "status = 'CLOSED'", "chk_account_lifecycle");
        rejects(account, "suspended_until = created_at + interval '1 day'", "chk_account_lifecycle");
        rejects(account, "status = 'SUSPENDED', suspended_until = 'infinity'", "chk_account_timestamp_order");
        rejects(account, "updated_at = created_at - interval '1 second'", "chk_account_timestamp_order");
    }

    @Test
    void numberAllocatorStopsAtTheLastTwelveDigitNumber() {
        UUID customer = insertCustomer();
        UUID branch = insertBranch();
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> {
            // RESTART is transactional, so failure restores the original sequence state.
            jdbc.sql("ALTER SEQUENCE customer_account_number_seq RESTART WITH 999999999999").update();
            assertThat(open(customer, branch, AccountType.SAVINGS).getAccountNumber()).isEqualTo("999999999999");
            open(customer, branch, AccountType.CURRENT);
        })).hasStackTraceContaining("reached maximum value of sequence");
        assertThat(open(customer, branch, AccountType.SAVINGS).getAccountNumber()).startsWith("0");
    }

    @Test
    void storesIndependentExactPositivePolicyAmountsWithoutRounding() {
        transaction().executeWithoutResult(status -> {
            jdbc.sql("""
                    INSERT INTO bank_configuration
                        (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                         otp_resend_cooldown_seconds, created_at, updated_at)
                    VALUES (1, 6, 120, 3, 60, 10, now(), now()) ON CONFLICT (id) DO NOTHING
                    """).update();
            jdbc.sql("UPDATE bank_configuration SET initial_savings_account_funding = 0.0100 WHERE id = 1").update();
            assertThat(configuration.getAccountOpeningFunding().savings()).contains(Money.positive(new BigDecimal("0.01")));
            assertThat(configuration.getAccountOpeningFunding().current()).isEmpty();
            entities.clear();
            jdbc.sql("UPDATE bank_configuration SET initial_current_account_funding = 99999999999999999.99 WHERE id = 1")
                    .update();
            assertThat(configuration.getAccountOpeningFunding().current())
                    .contains(Money.positive(new BigDecimal("99999999999999999.99")));
            status.setRollbackOnly();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-0.001", "1.001", "100000000000000000.00", "'NaN'", "'Infinity'"})
    void persistenceRejectsInvalidFundingWithoutRounding(String amount) {
        for (String column : List.of("initial_savings_account_funding", "initial_current_account_funding")) {
            assertThatThrownBy(() -> jdbc.sql("""
                    INSERT INTO bank_configuration
                        (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                         otp_resend_cooldown_seconds, created_at, updated_at, %s)
                    VALUES (1, 6, 120, 3, 60, 10, now(), now(), %s)
                    ON CONFLICT (id) DO UPDATE SET %s = EXCLUDED.%s
                    """.formatted(column, amount, column, column)).update())
                    .hasStackTraceContaining("chk_" + column);
        }
    }

    @Test
    void upgradesPopulatedAccountSchemaWithoutChangingFinancialHistoryOrExistingIdentities() {
        String schema = "account_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        var flyway = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            flyway.target("29").load().migrate();
            String history = "SELECT version, checksum FROM " + schema
                    + ".flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank";
            var migrationChecksums = jdbc.sql(history).query().listOfRows();
            assertThat(migrationChecksums).hasSize(29);

            transaction().executeWithoutResult(status -> {
                jdbc.sql("SET LOCAL search_path TO " + schema).update();
                UUID customer = insertCustomer();
                insertBranch();
                Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
                var manager = UserAccount.create("upgrade-manager", "fixture-hash", UserRole.MANAGER, now);
                entities.persist(manager);
                var employee = Employee.create(manager, "UPGRADE-MANAGER", "Upgrade Manager",
                        "upgrade-manager@example.test", now);
                entities.persist(employee);
                entities.flush();
                jdbc.sql("""
                        INSERT INTO upi (id, customer_id, upi_address, type, status, created_at, updated_at)
                        SELECT gen_random_uuid(), id, phone_number || '@bank.test', 'DEFAULT_PHONE', 'RESERVED', now(), now()
                        FROM customer WHERE id = :id
                        """).param("id", customer).update();
                jdbc.sql("""
                        INSERT INTO bank_configuration
                            (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                             otp_resend_cooldown_seconds, initial_branch_funding, manager_deactivation_grace_days,
                             created_at, updated_at)
                        VALUES (1, 7, 120, 3, 60, 10, 25.00, 21, now(), now())
                        """).update();
                recordExistingCapitalInjection();
                recordExistingFundedBranch(employee.getId());
            });
            var originalRecords = upgradeSnapshot(schema);

            var current = flyway.target("34").load();
            assertThat(current.migrate().migrationsExecuted).isEqualTo(5);
            current.validate();
            assertThat(current.info().current().getVersion().getVersion()).isEqualTo("34");
            assertThat(jdbc.sql(history).query().listOfRows().subList(0, 29)).isEqualTo(migrationChecksums);
            assertThat(upgradeSnapshot(schema)).isEqualTo(originalRecords);
            for (String table : List.of("account", "transaction_account_effect", "account_opening_funding",
                    "account_opening_result", "account_closure_request")) {
                assertThat(jdbc.sql("SELECT count(*) FROM " + schema + "." + table)
                        .query(Long.class).single()).isZero();
            }
            assertThat(jdbc.sql("""
                    SELECT balance FROM %s.ledger_account WHERE account_code = 'ACCOUNT_OPENING_EXPENSE'
                    """.formatted(schema)).query(BigDecimal.class).single()).isEqualByComparingTo(BigDecimal.ZERO);
            assertThat(jdbc.sql("""
                    SELECT count(*) FROM %s.bank_configuration
                    WHERE otp_length = 7 AND initial_branch_funding = 25.00 AND manager_deactivation_grace_days = 21
                      AND initial_savings_account_funding IS NULL AND initial_current_account_funding IS NULL
                      AND account_closure_request_validity_hours IS NULL AND account_closure_cooling_days = 90
                    """.formatted(schema)).query(Long.class).single()).isOne();

            var v34Checksums = jdbc.sql(history).query().listOfRows();
            var transferSchema = flyway.target("36").load();
            assertThat(transferSchema.migrate().migrationsExecuted).isEqualTo(2);
            transferSchema.validate();
            assertThat(transferSchema.info().current().getVersion().getVersion()).isEqualTo("36");
            assertThat(jdbc.sql(history).query().listOfRows().subList(0, 34)).isEqualTo(v34Checksums);
            assertThat(upgradeSnapshot(schema)).isEqualTo(originalRecords);
            assertThat(jdbc.sql("SELECT ifsc FROM " + schema + ".branch ORDER BY created_at, id")
                    .query(String.class).list()).containsExactly("APEX0000001", "APEX0000002");
            assertThat(jdbc.sql("SELECT balance FROM " + schema + ".ledger_account"
                    + " WHERE account_code IN ('TRANSFER_FEE_BACKING', 'FEE_INCOME')")
                    .query(BigDecimal.class).list()).hasSize(2).allMatch(balance -> balance.signum() == 0);

            var beneficiarySchema = flyway.target("38").load();
            assertThat(beneficiarySchema.migrate().migrationsExecuted).isEqualTo(2);
            var v38Checksums = jdbc.sql(history).query().listOfRows();
            String upiSnapshot = "SELECT to_jsonb(u) - 'custom_primary' AS snapshot FROM " + schema
                    + ".upi u ORDER BY id";
            transaction().executeWithoutResult(status -> {
                jdbc.sql("SET LOCAL search_path TO " + schema).update();
                jdbc.sql("""
                        INSERT INTO account (id, customer_id, branch_id, account_type, status, balance, created_at, updated_at)
                        SELECT gen_random_uuid(), u.customer_id, b.id, 'SAVINGS', 'ACTIVE', 0, now(), now()
                        FROM upi u CROSS JOIN (SELECT id FROM branch ORDER BY id LIMIT 1) b
                        """).update();
                jdbc.sql("""
                        UPDATE upi u SET status = 'ACTIVE', account_id = a.id, updated_at = now()
                        FROM account a WHERE a.customer_id = u.customer_id
                        """).update();
                UUID reservedCustomer = insertCustomer();
                jdbc.sql("""
                        INSERT INTO upi (id, customer_id, upi_address, type, status, created_at, updated_at)
                        SELECT gen_random_uuid(), id, phone_number || '@bank.test', 'DEFAULT_PHONE', 'RESERVED', now(), now()
                        FROM customer WHERE id = :id
                        """).param("id", reservedCustomer).update();
            });
            var mappedUpi = jdbc.sql(upiSnapshot).query().listOfRows();
            var customUpiSchema = flyway.target("39").load();
            assertThat(customUpiSchema.migrate().migrationsExecuted).isOne();
            customUpiSchema.validate();
            assertThat(jdbc.sql(history).query().listOfRows().subList(0, 38)).isEqualTo(v38Checksums);
            assertThat(jdbc.sql(upiSnapshot).query().listOfRows()).isEqualTo(mappedUpi);
            assertThat(jdbc.sql("SELECT custom_primary FROM " + schema + ".upi").query(Boolean.class).list())
                    .containsExactly(false, false);
            assertThat(jdbc.sql("SELECT max_custom_upis_per_account FROM " + schema + ".bank_configuration")
                    .query(Integer.class).single()).isEqualTo(3);

            flyway.target("67").load().migrate();
            var beforeRelocation = upgradeSnapshot(schema);
            var beforeAccounts = jdbc.sql("SELECT to_jsonb(a)::text FROM " + schema + ".account a ORDER BY a.id")
                    .query(String.class).list();
            var relocation = flyway.target("68").load();
            assertThat(relocation.migrate().migrationsExecuted).isOne();
            relocation.validate();
            assertThat(upgradeSnapshot(schema)).isEqualTo(beforeRelocation);
            assertThat(jdbc.sql("SELECT (to_jsonb(a) - 'branch_routing_revision')::text FROM " + schema + ".account a ORDER BY a.id")
                    .query(String.class).list()).isEqualTo(beforeAccounts);
            assertThat(jdbc.sql("SELECT branch_routing_revision FROM " + schema + ".account").query(Long.class).list())
                    .containsExactly(0L);
            var beforeExecution = upgradeSnapshot(schema);
            var execution = flyway.target("69").load();
            assertThat(execution.migrate().migrationsExecuted).isOne();
            execution.validate();
            assertThat(upgradeSnapshot(schema)).isEqualTo(beforeExecution);
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".account_branch_relocation")
                    .query(Integer.class).single()).isZero();
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private List<List<String>> upgradeSnapshot(String schema) {
        return List.of("user_account", "employee", "customer", "upi", "branch", "branch_manager_assignment",
                        "branch_financial_position", "branch_initial_funding", "branch_financial_movement",
                        "financial_transaction", "transaction_party", "ledger_entry", "ledger_account",
                        "central_ledger_movement").stream()
                .map(table -> jdbc.sql("""
                        SELECT (to_jsonb(t) - CASE WHEN jsonb_exists(to_jsonb(t), 'party_type')
                            THEN ARRAY['account_id', 'customer_id', 'transfer_role'] ELSE ARRAY[]::TEXT[] END
                            - ARRAY['funding_account_code', 'balance_change_transaction_id', 'fee_amount',
                                     'deposit_change_transaction_id', 'ifsc'])::text AS snapshot FROM
                        """ + " " + schema + "." + table + " t"
                        + ("ledger_account".equals(table) ? " WHERE account_code NOT IN ('ACCOUNT_OPENING_EXPENSE', 'TRANSFER_FEE_BACKING', 'FEE_INCOME')" : "")
                        + " ORDER BY snapshot").query(String.class).list()).toList();
    }

    private void recordExistingCapitalInjection() {
        Instant time = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Money amount = Money.positive(new BigDecimal("123.45"));
        UUID id = UUID.randomUUID();
        var event = new FinancialTransaction(id, "FT-" + id, FinancialTransaction.Type.CENTRAL_FUND_INJECTION,
                FinancialTransaction.Status.SUCCESS, amount, time, time, "Upgrade fixture", null);
        entities.persist(event);
        entities.flush();
        entities.persist(new TransactionParty(event, TransactionParty.Type.CENTRAL_LEDGER,
                LedgerAccount.CENTRAL_FUNDING, "Central Ledger"));
        for (String code : List.of(LedgerAccount.CENTRAL_FUNDING, LedgerAccount.SYSTEM_CAPITAL)) {
            UUID ledgerId = jdbc.sql("SELECT id FROM ledger_account WHERE account_code = :code")
                    .param("code", code).query(UUID.class).single();
            EntrySide side = code.equals(LedgerAccount.CENTRAL_FUNDING) ? EntrySide.DEBIT : EntrySide.CREDIT;
            entities.find(LedgerAccount.class, ledgerId).applyPosting(side, amount, time);
            entities.persist(new LedgerEntry(id, ledgerId, side, amount, time));
        }
        entities.persist(new CentralLedgerMovement(id, Money.ZERO, amount));
        entities.flush();
    }

    private void recordExistingFundedBranch(UUID managerId) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UUID branch = UUID.randomUUID();
        String name = "V29 Funded Branch";
        String address = "Upgrade Fixture Road";
        jdbc.sql("""
                INSERT INTO branch (id, branch_code, name, address, current_manager_id, status, created_at, updated_at)
                VALUES (:id, 'UPGRADE-V29', :name, :address, :manager, 'ACTIVE', :time, :time)
                """).param("id", branch).param("name", name).param("address", address)
                .param("manager", managerId).param("time", java.time.OffsetDateTime.ofInstant(now, java.time.ZoneOffset.UTC)).update();
        var assignment = BranchManagerAssignment.start(branch, managerId, now);
        entities.persist(assignment);
        entities.flush();
        var posting = branchFunding.allocate(branch, name, Money.positive(new BigDecimal("5.67")), now);
        jdbc.sql("""
                INSERT INTO branch_initial_funding
                    (branch_id, financial_transaction_id, assignment_id, branch_name, branch_address)
                VALUES (:branch, :event, :assignment, :name, :address)
                """).param("branch", branch).param("event", posting.eventId()).param("assignment", assignment.getId())
                .param("name", name).param("address", address).update();
    }

    private void rejectsDuplicate(UUID customer, UUID branch) {
        assertThatThrownBy(() -> open(customer, branch, AccountType.SAVINGS))
                .hasStackTraceContaining("uk_account_one_non_closed_per_type");
    }

    private void rejects(Account account, String assignment, String reason) {
        assertThatThrownBy(() -> change(account, assignment)).hasStackTraceContaining(reason);
    }

    private void change(Account account, String assignment) {
        jdbc.sql("UPDATE account SET " + assignment + " WHERE id = :id").param("id", account.getId()).update();
    }

    private Account open(UUID customer, UUID branch, AccountType type) {
        return transaction().execute(status -> {
            Account account = Account.open(customer, branch, type, NOW);
            entities.persist(account);
            entities.flush();
            return account;
        });
    }

    private void insertAccount(UUID customer, UUID branch, String number, String type) {
        jdbc.sql("""
                INSERT INTO account
                    (id, account_number, customer_id, branch_id, account_type, balance, status, created_at, updated_at)
                VALUES (:id, :number, :customer, :branch, :type, 0, 'ACTIVE', now(), now())
                """).param("id", UUID.randomUUID()).param("number", number).param("customer", customer)
                .param("branch", branch).param("type", type).update();
    }

    private UUID insertCustomer() {
        UUID identity = UUID.randomUUID();
        UUID customer = UUID.randomUUID();
        transaction().executeWithoutResult(status -> {
            jdbc.sql("""
                    INSERT INTO user_account (id, login_id, password_hash, role, status, created_at, updated_at)
                    VALUES (:id, :login, 'fixture-hash', 'CUSTOMER', 'ACTIVE', now(), now())
                    """).param("id", identity).param("login", "acct-" + identity).update();
            jdbc.sql("""
                    INSERT INTO customer (id, user_account_id, full_name, date_of_birth, email, phone_number,
                        address_line1, city, state, postal_code, country, created_at, updated_at)
                    VALUES (:id, :identity, 'Fixture Customer', DATE '1990-01-01', :email, :phone,
                        'Fixture Address', 'Pune', 'Maharashtra', '411001', 'IN', now(), now())
                    """).param("id", customer).param("identity", identity).param("email", customer + "@example.test")
                    .param("phone", Long.toString(7_000_000_000L + PHONE_SUFFIX.incrementAndGet())).update();
        });
        return customer;
    }

    private UUID insertBranch() {
        UUID branch = UUID.randomUUID();
        UUID funding = UUID.randomUUID();
        transaction().executeWithoutResult(status -> {
            jdbc.sql("""
                    INSERT INTO branch (id, branch_code, name, address, status, created_at, updated_at)
                    VALUES (:id, :code, 'Fixture Branch', 'Fixture Address', 'INACTIVE', now(), now())
                    """).param("id", branch).param("code", "A" + branch.toString().substring(0, 18).toUpperCase(Locale.ROOT))
                    .update();
            jdbc.sql("""
                    INSERT INTO ledger_account (id, branch_id, account_code, account_name, account_type,
                        status, balance, created_at, updated_at)
                    VALUES (:id, :branch, :code, 'Branch Funds', 'ASSET', 'ACTIVE', 0, now(), now())
                    """).param("id", funding).param("branch", branch).param("code", "BRANCH_FUNDS:" + branch).update();
            jdbc.sql("""
                    INSERT INTO branch_financial_position
                        (branch_id, funding_account_id, customer_deposit_position, created_at, updated_at)
                    VALUES (:branch, :funding, 0, now(), now())
                    """).param("branch", branch).param("funding", funding).update();
        });
        return branch;
    }

    private TransactionTemplate transaction() {
        return new TransactionTemplate(transactionManager);
    }
}
