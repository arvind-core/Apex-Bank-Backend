package com.apexbank.modules.finance.application.central;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.opening.PrepareAccountOpening;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.finance.application.central.FundAccountOpening.Funded;
import com.apexbank.modules.finance.application.central.FundAccountOpening.InsufficientFunds;
import com.apexbank.modules.finance.application.central.FundAccountOpening.Instruction;
import com.apexbank.modules.finance.application.central.FundAccountOpening.NewAccount;
import com.apexbank.modules.finance.application.central.FundAccountOpening.OpenedAccount;
import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import com.apexbank.modules.organization.application.branch.CreateBranch;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none",
        "apexbank.finance.central-ledger.http-enabled=true", "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.organization.branch-creation-retention=PT1H"
})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountOpeningPostingIntegrationTest {
    private static final String HISTORY = "/api/v1/admin/ledger/central/movements";
    private static final String CENTRAL = LedgerAccount.CENTRAL_FUNDING;
    private static final String CAPITAL = LedgerAccount.SYSTEM_CAPITAL;
    private static final String EXPENSE = LedgerAccount.ACCOUNT_OPENING_EXPENSE;

    @Autowired private FundAccountOpening fundOpening;
    @Autowired private PrepareAccountOpening prepareOpening;
    @Autowired private InjectCentralFunds injectFunds;
    @Autowired private CreateBranch createBranch;
    @Autowired private CustomerIdentityService customers;
    @Autowired private JdbcClient jdbc;
    @Autowired private EntityManager entities;
    @Autowired private PlatformTransactionManager manager;
    @Autowired private MockMvc http;
    @Autowired private TokenOperations tokens;
    @Autowired private JsonMapper json;

    private Fixture admin;
    private Fixture managerActor;
    private UUID branch;
    private UUID otherBranch;
    private UUID unusedBranch;
    private int phoneSuffix;

    @DynamicPropertySource
    static void jwtKeys(DynamicPropertyRegistry registry) {
        String access = key();
        String refresh = key();
        registry.add("apexbank.auth.jwt.access-signing-key", () -> access);
        registry.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
    }

    @BeforeAll
    void establishFundedBranches() {
        jdbc.sql("""
                INSERT INTO bank_configuration
                    (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                     otp_resend_cooldown_seconds, initial_branch_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 8.08, now(), now())
                """).update();
        admin = fixture(UserRole.ADMIN);
        managerActor = fixture(UserRole.MANAGER);
        injectFunds.inject(admin.principal(), UUID.randomUUID().toString(), new BigDecimal("500.00"), "Posting fixtures");
        branch = branch("OPEN-A");
        otherBranch = branch("OPEN-B");
        unusedBranch = branch("OPEN-UNUSED");
    }

    @Test
    void recordsOneBalancedOpeningWithAllExactPositionsAndPermanentEffects() {
        var customer = fixture(UserRole.CUSTOMER);
        Money amount = money("17.29");
        BigDecimal centralBefore = balance(CENTRAL);
        BigDecimal expenseBefore = balance(EXPENSE);
        BigDecimal capitalBefore = balance(CAPITAL);
        BigDecimal branchFundsBefore = balance("BRANCH_FUNDS:" + branch);
        BigDecimal depositsBefore = branchDeposits(branch);

        Funded opened = open(customer, branch, AccountType.SAVINGS, amount);
        UUID event = opened.eventId();
        UUID account = opened.account().accountId();

        assertThat(jdbc.sql("""
                SELECT e.entry_type || ':' || a.account_code FROM ledger_entry e
                JOIN ledger_account a ON a.id = e.ledger_account_id
                WHERE e.financial_transaction_id = :id AND e.amount = :amount
                """).param("id", event).param("amount", amount.value()).query(String.class).list())
                .containsExactlyInAnyOrder("CREDIT:" + CENTRAL, "DEBIT:" + LedgerAccount.depositBackingCode(branch),
                        "DEBIT:" + EXPENSE, "CREDIT:" + LedgerAccount.depositLiabilityCode(branch));
        assertThat(count("ledger_entry", event)).isEqualTo(4);
        assertThat(balance(CENTRAL)).isEqualByComparingTo(centralBefore.subtract(amount.value()));
        assertThat(balance(EXPENSE)).isEqualByComparingTo(expenseBefore.add(amount.value()));
        assertThat(balance(CAPITAL)).isEqualByComparingTo(capitalBefore);
        assertThat(balance("BRANCH_FUNDS:" + branch)).isEqualByComparingTo(branchFundsBefore);
        assertThat(branchDeposits(branch)).isEqualByComparingTo(depositsBefore.add(amount.value()));
        assertThat(balance(LedgerAccount.depositBackingCode(branch))).isEqualByComparingTo(branchDeposits(branch));
        assertThat(balance(LedgerAccount.depositLiabilityCode(branch))).isEqualByComparingTo(branchDeposits(branch));
        assertThat(branchDeposits(otherBranch)).isZero();
        assertThat(jdbc.sql("SELECT balance FROM account WHERE id = :id").param("id", account)
                .query(BigDecimal.class).single()).isEqualByComparingTo(amount.value());
        assertThat(jdbc.sql("""
                SELECT a.account_number FROM account a JOIN account_opening_funding o ON o.account_id = a.id
                JOIN financial_transaction f ON f.id = o.financial_transaction_id
                WHERE f.id = :event AND f.transaction_type = 'ACCOUNT_INITIAL_FUNDING' AND f.status = 'SUCCESS'
                    AND f.payment_method IS NULL AND o.customer_id = :customer AND o.branch_id = :branch
                    AND f.recording_transaction_id = a.creation_transaction_id
                """).param("event", event).param("customer", customer.customerId()).param("branch", branch)
                .query(String.class).single()).isEqualTo(opened.account().accountNumber());
        assertThat(jdbc.sql("""
                SELECT resulting_balance FROM transaction_account_effect WHERE financial_transaction_id = :event
                    AND account_id = :account AND direction = 'CREDIT' AND previous_balance = 0 AND amount = :amount
                """).param("event", event).param("account", account).param("amount", amount.value())
                .query(BigDecimal.class).single()).isEqualByComparingTo(amount.value());
        assertThat(jdbc.sql("""
                SELECT resulting_position FROM branch_financial_movement WHERE financial_transaction_id = :event
                    AND branch_id = :branch AND position_type = 'CUSTOMER_DEPOSIT_POSITION' AND direction = 'INCREASE'
                    AND previous_position = :before AND amount = :amount
                """).param("event", event).param("branch", branch).param("before", depositsBefore)
                .param("amount", amount.value()).query(BigDecimal.class).single()).isEqualByComparingTo(branchDeposits(branch));
        assertThat(jdbc.sql("""
                SELECT resulting_balance FROM central_ledger_movement WHERE financial_transaction_id = :event
                    AND previous_balance = :before
                """).param("event", event).param("before", centralBefore).query(BigDecimal.class).single())
                .isEqualByComparingTo(balance(CENTRAL));

        open(customer, branch, AccountType.CURRENT, money("3.01"));
        assertThat(branchDeposits(branch)).isEqualByComparingTo(depositsBefore.add(new BigDecimal("20.30")));
        var accountTotal = jdbc.sql("SELECT sum(balance) FROM account WHERE branch_id = :id")
                .param("id", branch).query(BigDecimal.class).single();
        assertThat(accountTotal).isEqualByComparingTo(branchDeposits(branch));
        assertThat(jdbc.sql("""
                SELECT count(*) FROM (
                    SELECT a.id FROM ledger_account a LEFT JOIN ledger_entry e ON e.ledger_account_id = a.id
                    GROUP BY a.id HAVING a.balance <> coalesce(sum(
                        CASE WHEN (a.account_type IN ('ASSET', 'EXPENSE')) = (e.entry_type = 'DEBIT')
                        THEN e.amount ELSE -e.amount END
                    ), 0)
                ) missing
                """).query(Long.class).single()).isZero();
    }

    @Test
    void insufficientFundsRecordsOnlyTheFinalFailureAndKeepsTheAccountNumberUnused() {
        var customer = fixture(UserRole.CUSTOMER);
        BigDecimal before = balance(CENTRAL);
        Long sequenceBefore = jdbc.sql("SELECT last_value FROM customer_account_number_seq").query(Long.class).single();
        InsufficientFunds failed = insufficient(customer);
        UUID event = failed.eventId();

        assertThat(balance(CENTRAL)).isEqualByComparingTo(before);
        assertThat(branchDeposits(unusedBranch)).isZero();
        assertThat(jdbc.sql("SELECT last_value FROM customer_account_number_seq").query(Long.class).single())
                .isEqualTo(sequenceBefore);
        assertThat(accountCount(customer)).isZero();
        assertThat(jdbc.sql("""
                SELECT count(*) FROM ledger_account WHERE branch_id = :branch AND account_code LIKE 'CUSTOMER_DEPOSIT_%'
                """).param("branch", unusedBranch).query(Long.class).single()).isZero();
        for (String table : List.of("ledger_entry", "central_ledger_movement", "transaction_account_effect",
                "branch_financial_movement")) {
            assertThat(count(table, event)).isZero();
        }
        assertThat(jdbc.sql("""
                SELECT f.failure_reason FROM financial_transaction f JOIN account_opening_funding o
                    ON o.financial_transaction_id = f.id
                WHERE f.id = :id AND f.status = 'FAILED' AND f.amount > :before AND o.account_id IS NULL
                    AND o.customer_id = :customer AND o.branch_id = :branch
                """).param("id", event).param("before", before).param("customer", customer.customerId())
                .param("branch", unusedBranch).query(String.class).single()).isEqualTo("INSUFFICIENT_CENTRAL_LEDGER_FUNDS");
    }

    @Test
    void unexpectedPostingRollbackLeavesNoChangesOrAccountTypeClaim() {
        var customer = fixture(UserRole.CUSTOMER);
        BigDecimal prior = balance(CENTRAL);
        BigDecimal deposits = branchDeposits(branch);
        assertThatThrownBy(() -> new TransactionTemplate(manager).executeWithoutResult(status -> {
            var prepared = prepareOpening.prepare(customer.customerId(), branch, AccountType.SAVINGS);
            fund(customer, branch, money("2.00"), (amount, time) -> {
                prepared.openWithCredit(amount, time);
                throw new IllegalStateException("fixture interrupted after persisting the account");
            });
        })).hasMessage("fixture interrupted after persisting the account");
        assertUnchanged(customer, prior, deposits);
        assertThat(open(customer, branch, AccountType.SAVINGS, money("2.00")).account()).isNotNull();
    }

    @Test
    void preciseExpenseOverflowRollsBackTheAccountAndEveryPosition() {
        var customer = fixture(UserRole.CUSTOMER);
        BigDecimal before = balance(CENTRAL);
        BigDecimal deposits = branchDeposits(branch);
        BigDecimal previousExpense = balance(EXPENSE);
        assertThatThrownBy(() -> new TransactionTemplate(manager).executeWithoutResult(tx -> {
            jdbc.sql("UPDATE ledger_account SET balance = 99999999999999999.99 WHERE account_code = :code")
                    .param("code", EXPENSE).update();
            fund(customer, branch, money("0.01"), prepareOpening.prepare(customer.customerId(), branch, AccountType.SAVINGS));
        })).hasMessage("The financial position would exceed supported limits.");
        assertUnchanged(customer, before, deposits);
        assertThat(balance(EXPENSE)).isEqualByComparingTo(previousExpense);
    }

    @Test
    void rejectsAFundingRecordBoundToAnotherCustomersAccountOrAnotherBranch() {
        var customer = fixture(UserRole.CUSTOMER);
        var other = fixture(UserRole.CUSTOMER);
        assertInvalidOpening(customer, prepareOpening.prepare(other.customerId(), branch, AccountType.SAVINGS));
        assertInvalidOpening(customer, prepareOpening.prepare(customer.customerId(), otherBranch, AccountType.SAVINGS));
        assertThat(accountCount(other)).isZero();
    }

    @Test
    void rejectsFundingAnAccountCreatedInAnotherTransactionAndRejectsDuplicateFunding() {
        var customer = fixture(UserRole.CUSTOMER);
        UUID existing = fixtureAccount(customer);
        var number = jdbc.sql("SELECT account_number FROM account WHERE id = :id")
                .param("id", existing).query(String.class).single();
        BigDecimal before = balance(CENTRAL);
        assertThatThrownBy(() -> new TransactionTemplate(manager).executeWithoutResult(tx ->
                fund(customer, branch, money("2.00"), (amount, time) -> {
                    // Forge the exact effect and ending account balance in a different transaction.
                    jdbc.sql("UPDATE account SET balance = :amount WHERE id = :id")
                            .param("amount", amount.value()).param("id", existing).update();
                    return new OpenedAccount(existing, number);
                }))).hasStackTraceContaining("Incomplete or invalid initial account funding");
        assertThat(balance(CENTRAL)).isEqualByComparingTo(before);
        assertThat(jdbc.sql("SELECT balance FROM account WHERE id = :id").param("id", existing)
                .query(BigDecimal.class).single()).isZero();

        var original = fixture(UserRole.CUSTOMER);
        var opened = open(original, branch, AccountType.SAVINGS, money("2.00"));
        assertThatThrownBy(() -> new TransactionTemplate(manager).executeWithoutResult(tx ->
                fund(original, branch, money("2.00"), (amount, time) -> opened.account())))
                .hasStackTraceContaining("account_opening_funding_account_id_key");
    }

    @ParameterizedTest
    @EnumSource(Corruption.class)
    void rejectsMalformedPostingsBeforeCommit(Corruption corruption) {
        var customer = fixture(UserRole.CUSTOMER);
        fixtureAccount(fixture(UserRole.CUSTOMER));
        BigDecimal before = balance(CENTRAL);
        BigDecimal deposits = branchDeposits(branch);
        assertThatThrownBy(() -> new TransactionTemplate(manager).executeWithoutResult(tx -> {
            jdbc.sql("""
                    CREATE FUNCTION fixture_corrupt_opening() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                    BEGIN
                        %s
                    END;
                    $$
                    """.formatted(corruption.body)).update();
            jdbc.sql("""
                    CREATE TRIGGER fixture_corrupt_opening BEFORE %s
                    FOR EACH ROW EXECUTE FUNCTION fixture_corrupt_opening()
                    """.formatted(corruption.trigger)).update();
            fund(customer, branch, money("5.00"), prepareOpening.prepare(customer.customerId(), branch, AccountType.SAVINGS));
        })).hasStackTraceContaining("Incomplete or invalid initial account funding");
        assertUnchanged(customer, before, deposits);
    }

    @ParameterizedTest
    @ValueSource(strings = {"central", "branch", "account", "ledger"})
    void failedOpeningCannotCarryFinancialEffects(String effect) {
        var customer = fixture(UserRole.CUSTOMER);
        UUID existing = fixtureAccount(customer);
        BigDecimal centralBefore = balance(CENTRAL);
        assertThatThrownBy(() -> new TransactionTemplate(manager).executeWithoutResult(tx -> {
            UUID event = insufficientWithinTransaction(customer).eventId();
            jdbc.sql(switch (effect) {
                case "central" -> """
                        INSERT INTO central_ledger_movement (financial_transaction_id, previous_balance, resulting_balance)
                        VALUES (:event, 1, 0)
                        """;
                case "branch" -> """
                        INSERT INTO branch_financial_movement
                        VALUES (gen_random_uuid(), :event, :branch, 'CUSTOMER_DEPOSIT_POSITION', 'INCREASE', 1, 0, 1)
                        """;
                case "account" -> """
                        INSERT INTO transaction_account_effect
                        VALUES (gen_random_uuid(), :event, :account, 'CREDIT', 1, 0, 1)
                        """;
                case "ledger" -> "UPDATE ledger_account SET balance = balance - 0.01 WHERE account_code = 'CENTRAL_FUNDING'";
                default -> throw new IllegalArgumentException(effect);
            }).param("event", event).param("branch", unusedBranch).param("account", existing).update();
        })).hasStackTraceContaining(switch (effect) {
            case "central" -> "Invalid failed account funding outcome";
            case "branch" -> "Financial event cannot move a branch position";
            case "account" -> "Financial event cannot change a customer account balance";
            case "ledger" -> "Account opening ledger balance change requires a matching entry";
            default -> throw new IllegalArgumentException(effect);
        });
        assertThat(balance(CENTRAL)).isEqualByComparingTo(centralBefore);
    }

    @Test
    void accountEffectsAndOpeningReferencesArePermanentAndCannotBeAppendedLater() {
        Funded opened = open(fixture(UserRole.CUSTOMER), branch, AccountType.SAVINGS, money("2.11"));
        for (String sql : List.of(
                "UPDATE transaction_account_effect SET amount = 0.01 WHERE financial_transaction_id = :id",
                "DELETE FROM transaction_account_effect WHERE financial_transaction_id = :id",
                "TRUNCATE transaction_account_effect",
                "DELETE FROM account_opening_funding WHERE financial_transaction_id = :id",
                "TRUNCATE account_opening_funding CASCADE")) {
            assertThatThrownBy(() -> jdbc.sql(sql).param("id", opened.eventId()).update())
                    .hasStackTraceContaining("Financial history is immutable");
        }
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO transaction_account_effect
                VALUES (gen_random_uuid(), :event, :account, 'CREDIT', 1, 0, 1)
                """).param("event", opened.eventId()).param("account", opened.account().accountId()).update())
                .hasStackTraceContaining("Financial effects must be inserted by the transaction recording the event");
        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE branch_financial_position SET funding_account_id = (
                    SELECT id FROM ledger_account WHERE account_code = :code
                ) WHERE branch_id = :branch
                """).param("code", LedgerAccount.depositBackingCode(branch)).param("branch", branch).update())
                .hasStackTraceContaining("fk_branch_position_funding_account_code");
    }

    @Test
    void adminHistoryIncludesOnlyAuthorizedMovementsAndSupportsTheOpeningTypeFilter() throws Exception {
        var customer = fixture(UserRole.CUSTOMER);
        var success = open(customer, branch, AccountType.SAVINGS, money("4.02"));
        var failure = insufficient(customer);
        var response = http.perform(get(HISTORY).param("type", "ACCOUNT_INITIAL_FUNDING")
                        .header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].movementType").value("ACCOUNT_INITIAL_FUNDING"))
                .andReturn().getResponse().getContentAsString();
        assertThat(response).contains(success.transactionReference()).doesNotContain(failure.transactionReference(),
                customer.customerId().toString(), success.account().accountNumber(), success.account().accountId().toString());
        for (var item : json.readTree(response).get("items")) {
            assertThat(item.propertyNames()).containsExactlyInAnyOrder("transactionReference", "movementType", "direction",
                    "amount", "previousBalance", "resultingBalance", "reason", "transactionAt");
            assertThat(item.get("direction").stringValue()).isEqualTo("DECREASE");
        }
        for (Fixture actor : List.of(customer, managerActor)) {
            http.perform(get(HISTORY).param("type", "ACCOUNT_INITIAL_FUNDING")
                    .header(HttpHeaders.AUTHORIZATION, bearer(actor))).andExpect(status().isForbidden());
        }
        http.perform(get(HISTORY).param("type", "BRANCH_INITIAL_FUNDING").header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(3));
    }

    private void assertInvalidOpening(Fixture customer, NewAccount callback) {
        BigDecimal before = balance(CENTRAL);
        BigDecimal deposits = branchDeposits(branch);
        assertThatThrownBy(() -> new TransactionTemplate(manager).executeWithoutResult(tx ->
                fund(customer, branch, money("2.00"), callback)))
                .hasStackTraceContaining("Incomplete or invalid initial account funding");
        assertUnchanged(customer, before, deposits);
    }

    private void assertUnchanged(Fixture customer, BigDecimal central, BigDecimal deposits) {
        assertThat(balance(CENTRAL)).isEqualByComparingTo(central);
        assertThat(branchDeposits(branch)).isEqualByComparingTo(deposits);
        assertThat(accountCount(customer)).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM account_opening_funding WHERE customer_id = :id")
                .param("id", customer.customerId()).query(Long.class).single()).isZero();
    }

    private Funded open(Fixture customer, UUID branchId, AccountType type, Money amount) {
        return (Funded) new TransactionTemplate(manager).execute(tx ->
                fund(customer, branchId, amount, prepareOpening.prepare(customer.customerId(), branchId, type)));
    }

    private InsufficientFunds insufficient(Fixture customer) {
        return new TransactionTemplate(manager).execute(tx -> insufficientWithinTransaction(customer));
    }

    private InsufficientFunds insufficientWithinTransaction(Fixture customer) {
        return (InsufficientFunds) fund(customer, unusedBranch, new Money(balance(CENTRAL).add(new BigDecimal("0.01"))),
                (amount, at) -> { throw new AssertionError("Insufficient funding must not create an account"); });
    }

    private FundAccountOpening.Outcome fund(Fixture customer, UUID branchId, Money amount, NewAccount opening) {
        jdbc.sql("SELECT id FROM customer WHERE id = :id FOR UPDATE").param("id", customer.customerId())
                .query(UUID.class).single();
        String name = jdbc.sql("SELECT name FROM branch WHERE id = :id AND status = 'ACTIVE' FOR UPDATE")
                .param("id", branchId).query(String.class).single();
        return fundOpening.fund(new Instruction(customer.customerId(), branchId, name, amount), opening);
    }

    private UUID fixtureAccount(Fixture customer) {
        return jdbc.sql("""
                INSERT INTO account (id, customer_id, branch_id, account_type, balance, status, created_at, updated_at)
                VALUES (gen_random_uuid(), :customer, :branch, 'CURRENT', 0, 'ACTIVE', now(), now())
                RETURNING id
                """).param("customer", customer.customerId()).param("branch", branch).query(UUID.class).single();
    }

    private UUID branch(String code) {
        return createBranch.create(admin.principal(), UUID.randomUUID().toString(), code, code, "Opening Fixture Road",
                managerActor.employeeId()).branchId();
    }

    private long accountCount(Fixture customer) {
        return jdbc.sql("SELECT count(*) FROM account WHERE customer_id = :id")
                .param("id", customer.customerId()).query(Long.class).single();
    }

    private long count(String table, UUID event) {
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE financial_transaction_id = :id")
                .param("id", event).query(Long.class).single();
    }

    private BigDecimal balance(String code) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = :code")
                .param("code", code).query(BigDecimal.class).single();
    }

    private BigDecimal branchDeposits(UUID id) {
        return jdbc.sql("SELECT customer_deposit_position FROM branch_financial_position WHERE branch_id = :id")
                .param("id", id).query(BigDecimal.class).single();
    }

    private String bearer(Fixture actor) {
        return "Bearer " + tokens.issueAccessToken(actor.userId(), actor.role()).tokenValue();
    }

    private Fixture fixture(UserRole role) {
        return new TransactionTemplate(manager).execute(tx -> {
            String suffix = UUID.randomUUID().toString().substring(0, 24);
            Instant now = Instant.now();
            var account = UserAccount.create("opening-" + suffix, "fixture-hash", role, now);
            entities.persist(account);
            if (role == UserRole.CUSTOMER) {
                entities.flush();
                var profile = new CustomerIdentityService.Profile("Opening Customer", LocalDate.of(1990, 1, 1),
                        suffix + "@example.test", Long.toString(7_000_000_000L + ++phoneSuffix),
                        new CustomerIdentityService.Address("Test Address", null, "Indore", "Madhya Pradesh", "452001", "IN"),
                        null);
                return new Fixture(account.getId(), role, customers.create(account.getId(), profile, false, false), null);
            }
            var employee = Employee.create(account, suffix, "Opening Staff", suffix + "@example.test", now);
            entities.persist(employee);
            return new Fixture(account.getId(), role, null, employee.getId());
        });
    }

    private static Money money(String amount) {
        return Money.positive(new BigDecimal(amount));
    }

    private static String key() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private record Fixture(UUID userId, UserRole role, UUID customerId, UUID employeeId) {
        AuthenticatedIdentity principal() {
            return new Actor(userId, role.name());
        }
    }

    private record Actor(UUID userId, String role) implements AuthenticatedIdentity {
        @Override
        public String getName() {
            return userId.toString();
        }
    }

    enum Corruption {
        MISSING_MATCHING_EFFECT("INSERT ON transaction_account_effect", """
                NEW.account_id := (SELECT id FROM account WHERE id <> NEW.account_id ORDER BY id LIMIT 1);
                RETURN NEW;
                """),
        WRONG_LEDGER_DIRECTIONS("INSERT ON ledger_entry", """
                IF EXISTS (SELECT 1 FROM ledger_account WHERE id = NEW.ledger_account_id
                        AND (account_code = 'CENTRAL_FUNDING' OR account_code LIKE 'CUSTOMER_DEPOSIT_BACKING:%')) THEN
                    NEW.entry_type := CASE WHEN NEW.entry_type = 'DEBIT' THEN 'CREDIT' ELSE 'DEBIT' END;
                END IF;
                RETURN NEW;
                """),
        UNAPPLIED_EXPENSE("UPDATE ON ledger_account", """
                IF NEW.account_code = 'ACCOUNT_OPENING_EXPENSE' THEN
                    NEW.balance := OLD.balance;
                END IF;
                RETURN NEW;
                """);

        private final String trigger;
        private final String body;

        Corruption(String trigger, String body) {
            this.trigger = trigger;
            this.body = body;
        }
    }
}
