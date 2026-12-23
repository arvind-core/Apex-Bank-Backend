package com.apexbank.modules.account.api.opening;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.closure.AccountClosures;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.organization.application.branch.CreateBranch;
import com.apexbank.modules.upi.application.initialization.DefaultUpiReservationService;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest(properties = {
        "apexbank.account.http-enabled=true", "apexbank.account.opening-retention=PT1H",
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none",
        "apexbank.organization.http-enabled=true",
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.organization.branch-creation-retention=PT1H", "apexbank.upi.bank-suffix=account-opening.test"
})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountOpeningHttpIntegrationTest {
    private static final String PATH = "/api/v1/accounts";
    private static final String CLOSURES = "/api/v1/account-closure-requests";
    private static final String DEFAULT_UPI = "/api/v1/customers/me/default-upi";
    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String SAVINGS = "SAVINGS";
    private static final String CURRENT = "CURRENT";
    private static final BigDecimal SAVINGS_FUNDING = new BigDecimal("15.23");
    private static final BigDecimal CURRENT_FUNDING = new BigDecimal("39.18");

    @Autowired private MockMvc mvc;
    @Autowired private JdbcClient jdbc;
    @Autowired private JsonMapper json;
    @Autowired private EntityManager entities;
    @Autowired private PlatformTransactionManager manager;
    @Autowired private CustomerIdentityService customers;
    @Autowired private DefaultUpiReservationService reservations;
    @Autowired private CreateBranch createBranch;
    @Autowired private InjectCentralFunds inject;
    @Autowired private TokenOperations tokens;
    @Autowired private AccountClosures closures;
    @Autowired private AccountExpiry expiry;

    private Fixture admin;
    private Fixture employee;
    private UUID branch;
    private UUID otherBranch;
    private UUID inactiveBranch;
    private int phoneSuffix;

    @DynamicPropertySource
    static void jwtKeys(DynamicPropertyRegistry registry) {
        String access = jwtKey();
        String refresh = jwtKey();
        registry.add("apexbank.auth.jwt.access-signing-key", () -> access);
        registry.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
    }

    @BeforeAll
    void setupBranches() {
        jdbc.sql("""
                INSERT INTO bank_configuration
                    (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                     otp_resend_cooldown_seconds, initial_branch_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 5.00, now(), now())
                """).update();
        admin = actor(UserRole.ADMIN);
        employee = actor(UserRole.MANAGER);
        inject(new BigDecimal("5000.00"));
        branch = createBranch("OPEN-HTTP-A");
        otherBranch = createBranch("OPEN-HTTP-B");
        inactiveBranch = createBranch("OPEN-HTTP-INACTIVE");
        new TransactionTemplate(manager).executeWithoutResult(tx -> {
            jdbc.sql("""
                    UPDATE branch_manager_assignment SET status = 'ENDED', ended_at = now()
                    WHERE branch_id = :id AND status = 'ACTIVE'
                    """).param("id", inactiveBranch).update();
            jdbc.sql("UPDATE branch SET status = 'INACTIVE', current_manager_id = NULL WHERE id = :id")
                    .param("id", inactiveBranch).update();
        });
    }

    @BeforeEach
    void fundingPolicy() {
        policies(SAVINGS_FUNDING, CURRENT_FUNDING);
        jdbc.sql("UPDATE bank_configuration SET account_closure_request_validity_hours = 72, account_closure_cooling_days = 90")
                .update();
    }

    @Test
    void opensSavingsAndCurrentInOneBranchAndOnlyTheFirstBecomesPrimary() throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        UUID reservation = upiId(customer);
        Positions before = positions(branch);

        var savings = assertOpened(open(customer, key(), SAVINGS, branch), SAVINGS, branch, SAVINGS_FUNDING, true);
        var current = assertOpened(open(customer, key(), CURRENT, branch), CURRENT, branch, CURRENT_FUNDING, false);

        assertThat(accountId(savings)).isNotEqualTo(accountId(current));
        assertThat(upiId(customer)).isEqualTo(reservation);
        assertThat(mappedAccount(customer)).isEqualTo(accountId(savings));
        assertThat(upiStatus(customer)).isEqualTo("ACTIVE");
        assertThat(countAccounts(customer)).isEqualTo(2);
        assertThat(countEvents(customer, "SUCCESS")).isEqualTo(2);
        assertThat(countAudit(customer)).isEqualTo(2);
        assertThat(countKeys(customer)).isEqualTo(2);
        assertThat(positions(branch)).isEqualTo(before.fund(SAVINGS_FUNDING.add(CURRENT_FUNDING)));
        assertThat(jdbc.sql("""
                SELECT a.entity_id || ':' || (a.new_state ->> 'transactionReference') FROM audit_log a
                WHERE a.user_account_id = :actor AND a.action = 'ACCOUNT_CREATION'
                """)
                .param("actor", customer.userId()).query(String.class).list())
                .hasSize(2).allMatch(value -> value.contains(":FT-"));
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_log WHERE user_account_id = :actor AND action = 'ACCOUNT_CREATION'
                    AND entity_id = :account AND actor_role = 'CUSTOMER' AND branch_id = :branch
                    AND new_state ->> 'initialAccountFunding' = '15.23'
                    AND new_state ->> 'defaultPhoneUpiActivated' = 'true'
                """).param("actor", customer.userId()).param("account", accountId(savings).toString())
                .param("branch", branch).query(Long.class).single()).isOne();
    }

    @Test
    void supportsOpeningCurrentFirstAndSavingsAtAnotherBranch() throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        var current = assertOpened(open(customer, key(), CURRENT, otherBranch), CURRENT, otherBranch, CURRENT_FUNDING, true);
        assertOpened(open(customer, key(), SAVINGS, branch), SAVINGS, branch, SAVINGS_FUNDING, false);
        assertThat(mappedAccount(customer)).isEqualTo(accountId(current));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "SUSPENDED", "CLOSURE_COOLING"})
    void nonClosedAccountsAlwaysOccupyTheirTypeSlot(String status) throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        historicAccount(customer, SAVINGS, status);
        assertRejected(open(customer, key(), SAVINGS, otherBranch), 409, "ACCOUNT_TYPE_ALREADY_EXISTS");
        assertThat(countAccounts(customer)).isOne();
        assertThat(countKeys(customer)).isZero();
        assertThat(countEvents(customer, "SUCCESS")).isZero();
    }

    @Test
    void replacesFinalClosedAccountAndPreservesHistoricalUnassignedUpi() throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        UUID historical = historicAccount(customer, SAVINGS, "CLOSED");
        var replacement = assertOpened(open(customer, key(), SAVINGS, branch), SAVINGS, branch, SAVINGS_FUNDING, false);
        assertThat(accountId(replacement)).isNotEqualTo(historical);
        assertThat(countAccounts(customer)).isEqualTo(2);
        assertThat(upiStatus(customer)).isEqualTo("RESERVED");
        assertThat(mappedAccount(customer)).isNull();
    }

    @Test
    void missingInconsistentAndClosedDestinationUpiFailSafely() throws Exception {
        Fixture missing = actor(UserRole.CUSTOMER);
        jdbc.sql("DELETE FROM upi WHERE customer_id = :customer").param("customer", missing.customerId()).update();
        assertRejected(open(missing, key(), SAVINGS, branch), 409, "ACCOUNT_CREATION_NOT_ALLOWED");
        assertThat(countAccounts(missing)).isZero();
        assertThat(countKeys(missing)).isZero();

        Fixture inconsistent = actor(UserRole.CUSTOMER);
        jdbc.sql("UPDATE upi SET upi_address = '9999999999@fixture.test' WHERE customer_id = :customer")
                .param("customer", inconsistent.customerId()).update();
        assertRejected(open(inconsistent, key(), SAVINGS, branch), 409, "ACCOUNT_CREATION_NOT_ALLOWED");
        assertThat(countAccounts(inconsistent)).isZero();

        Fixture closed = actor(UserRole.CUSTOMER);
        UUID historical = historicAccount(closed, SAVINGS, "CLOSED");
        jdbc.sql("UPDATE upi SET status = 'ACTIVE', account_id = :account WHERE customer_id = :customer")
                .param("account", historical).param("customer", closed.customerId()).update();
        assertRejected(open(closed, key(), SAVINGS, branch), 409, "ACCOUNT_CREATION_NOT_ALLOWED");
        assertThat(countAccounts(closed)).isOne();
    }

    @Test
    void ownershipForeignKeyRejectsMappingToAnotherCustomersAccount() throws Exception {
        Fixture owner = actor(UserRole.CUSTOMER);
        Fixture other = actor(UserRole.CUSTOMER);
        UUID target = accountId(assertOpened(open(owner, key(), SAVINGS, branch), SAVINGS, branch, SAVINGS_FUNDING, true));
        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE upi SET status = 'ACTIVE', account_id = :account WHERE customer_id = :customer
                """).param("account", target).param("customer", other.customerId()).update())
                .hasStackTraceContaining("fk_upi_account_owner");
        assertThat(mappedAccount(other)).isNull();
        assertThat(upiStatus(other)).isEqualTo("RESERVED");
    }

    @Test
    void retainedInsufficientFundsFailureReplaysAndLeavesTheSlotAvailable() throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        Positions before = positions(branch);
        policies(before.central().add(new BigDecimal("0.01")), CURRENT_FUNDING);
        String key = key();

        assertRejected(open(customer, key, SAVINGS, branch), 409, "INSUFFICIENT_CENTRAL_LEDGER_FUNDS");
        assertThat(countEvents(customer, "FAILED")).isOne();
        assertThat(countAudit(customer)).isZero();
        assertThat(countAccounts(customer)).isZero();
        assertThat(positions(branch)).isEqualTo(before);
        assertThat(upiStatus(customer)).isEqualTo("RESERVED");

        policies(SAVINGS_FUNDING, CURRENT_FUNDING);
        assertRejected(open(customer, key, SAVINGS, branch), 409, "INSUFFICIENT_CENTRAL_LEDGER_FUNDS");
        assertThat(countEvents(customer, "FAILED")).isOne();
        assertThat(countKeys(customer)).isOne();
        assertThat(jdbc.sql("""
                SELECT count(*) FROM idempotency_record i JOIN financial_transaction f ON f.id = i.result_reference
                LEFT JOIN account_opening_result r ON r.financial_transaction_id = f.id
                WHERE i.user_account_id = :actor AND f.status = 'FAILED' AND r.financial_transaction_id IS NULL
                """).param("actor", customer.userId()).query(Long.class).single()).isOne();
        assertOpened(open(customer, key(), SAVINGS, branch), SAVINGS, branch, SAVINGS_FUNDING, true);
    }

    @Test
    void validatesBranchAndPolicyWithoutLeavingASuccessOrFailureRecord() throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        assertRejected(open(customer, key(), SAVINGS, inactiveBranch), 409, "BRANCH_NOT_AVAILABLE");
        assertRejected(open(customer, key(), SAVINGS, UUID.randomUUID()), 409, "BRANCH_NOT_AVAILABLE");
        policies(null, CURRENT_FUNDING);
        assertRejected(open(customer, key(), SAVINGS, branch), 409, "ACCOUNT_TYPE_UNAVAILABLE");
        assertThat(countEvents(customer, "SUCCESS")).isZero();
        assertThat(countEvents(customer, "FAILED")).isZero();
        assertThat(countKeys(customer)).isZero();
        assertThat(countAccounts(customer)).isZero();
    }

    @Test
    void replaysTheOriginalResultAfterPolicyOrBranchChangesAndRejectsOtherFingerprints() throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        String key = key();
        var original = assertOpened(open(customer, key, SAVINGS, branch), SAVINGS, branch, SAVINGS_FUNDING, true);
        Long afterAllocation = sequence();
        String branchName = original.path("branch").path("name").stringValue();

        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE account_opening_result SET primary_for_default_phone_upi = FALSE
                WHERE financial_transaction_id = (SELECT financial_transaction_id FROM account_opening_funding
                    WHERE account_id = :account)
                """).param("account", accountId(original)).update()).hasStackTraceContaining("Financial history is immutable");
        policies(null, CURRENT_FUNDING);
        jdbc.sql("UPDATE branch SET name = 'Changed after opening' WHERE id = :id").param("id", branch).update();
        // Represent a later lifecycle operation that clears the original mapping.
        jdbc.sql("UPDATE upi SET status = 'RESERVED', account_id = NULL WHERE customer_id = :id")
                .param("id", customer.customerId()).update();
        try {
            var replay = send(customer, request(key, body(SAVINGS, branch.toString().toUpperCase(Locale.ROOT))));
            assertThat(replay.status()).isEqualTo(201);
            assertThat(replay.body()).isEqualTo(original);
            assertRejected(open(customer, key, CURRENT, branch), 409, "IDEMPOTENCY_CONFLICT");
            assertRejected(open(customer, key, SAVINGS, otherBranch), 409, "IDEMPOTENCY_CONFLICT");
        } finally {
            jdbc.sql("UPDATE branch SET name = :name WHERE id = :id").param("name", branchName).param("id", branch).update();
        }
        assertThat(sequence()).isEqualTo(afterAllocation);
        assertThat(mappedAccount(customer)).isNull();
        assertThat(countEvents(customer, "SUCCESS")).isOne();
        assertThat(countAudit(customer)).isOne();
        assertThat(countKeys(customer)).isOne();
    }

    @Test
    void rejectsAnonymousAndWrongRoleRequests() throws Exception {
        assertThat(mvc.perform(request(key(), body(SAVINGS, branch.toString()))).andReturn().getResponse().getStatus())
                .isEqualTo(401);
        for (Fixture wrong : List.of(admin, employee)) {
            assertRejected(open(wrong, key(), SAVINGS, branch), 403, "ACCESS_DENIED");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"LOCKED", "INACTIVE"})
    void rejectsBearerIssuedBeforeCustomerBecameIneligible(String inactive) throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        String bearer = bearer(customer);
        jdbc.sql("UPDATE user_account SET status = :status WHERE id = :id")
                .param("status", inactive).param("id", customer.userId()).update();
        assertThat(mvc.perform(request(key(), body(SAVINGS, branch.toString())).header(HttpHeaders.AUTHORIZATION, bearer))
                .andReturn().getResponse().getStatus()).isEqualTo(401);
        assertThat(countAccounts(customer)).isZero();
    }

    @Test
    void rejectsUnknownNullMalformedDuplicateOversizedAndUnexpectedHttpInput() throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        String valid = body(SAVINGS, branch.toString());
        for (String invalid : List.of("", "[]", "{\"accountType\":null,\"branchId\":\"" + branch + "\"}",
                "{\"accountType\":\"SAVINGS\",\"branchId\":null}", body("OTHER", branch.toString()),
                body(SAVINGS, "1-2-3-4-5"), body(SAVINGS, "wrong-uuid"), valid + " {}",
                valid.substring(0, valid.length() - 1) + ",\"accountType\":\"CURRENT\"}",
                valid + " ".repeat(4096))) {
            assertRejected(send(customer, request(key(), invalid)), 400, "VALIDATION_FAILED");
        }
        for (String field : List.of("customerId", "accountNumber", "balance", "initialFunding", "status")) {
            String invalid = valid.substring(0, valid.length() - 1) + ",\"" + field + "\":\"untrusted\"}";
            assertRejected(send(customer, request(key(), invalid)), 400, "VALIDATION_FAILED");
        }
        assertRejected(send(customer, request(key(), valid).param("customerId", "untrusted")), 400, "VALIDATION_FAILED");
        assertRejected(send(customer, request(key(), valid).header(HttpHeaders.ORIGIN, "https://untrusted.example")),
                403, "ACCESS_DENIED");
        for (var request : List.of(request(null, valid), request("invalid,key", valid), request("", valid),
                request(key(), valid).header(IDEMPOTENCY_KEY, key()))) {
            assertThat(send(customer, request).status()).isEqualTo(400);
        }
        assertThat(countKeys(customer)).isZero();
        assertThat(countAccounts(customer)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"LOCKED", "INACTIVE"})
    void openingWaitingForAnEligibilityChangeRechecksTheCustomerUnderLock(String userStatus) throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        String bearer = bearer(customer);
        String key = key();
        var before = positions(branch);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var opening = new TransactionTemplate(manager).execute(tx -> {
                jdbc.sql("UPDATE user_account SET status = :status WHERE id = :id")
                        .param("status", userStatus).param("id", customer.userId()).update();
                var waiting = pool.submit(() -> mvc.perform(request(key, body(SAVINGS, branch.toString()))
                        .header(HttpHeaders.AUTHORIZATION, bearer)).andReturn());
                awaitBlockedOpening();
                return waiting;
            });
            assertThat(opening.get(15, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(401);
        }
        assertThat(positions(branch)).isEqualTo(before);
        assertThat(upiStatus(customer)).isEqualTo("RESERVED");
        assertThat(countAccounts(customer)).isZero();
        assertThat(countEvents(customer, "SUCCESS")).isZero();
        assertThat(countEvents(customer, "FAILED")).isZero();
        assertThat(countAudit(customer)).isZero();
        assertThat(countKeys(customer)).isZero();
    }

    private void awaitBlockedOpening() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        do {
            boolean blocked = jdbc.sql("""
                    SELECT EXISTS (
                        SELECT 1 FROM pg_locks
                        WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid))
                    )
                    """).query(Boolean.class).single();
            if (blocked) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        } while (System.nanoTime() < deadline);
        throw new AssertionError("The opening request did not wait for the user account lock");
    }

    @Test
    void concurrentIdenticalRequestsFundOnlyOnce() throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        String key = key();
        var before = positions(branch);
        var calls = together(() -> open(customer, key, SAVINGS, branch), () -> open(customer, key, SAVINGS, branch));
        assertThat(calls).allSatisfy(reply -> assertThat(reply.status()).isEqualTo(201));
        assertThat(calls.getFirst().body()).isEqualTo(calls.getLast().body());
        assertThat(countAccounts(customer)).isOne();
        assertThat(countEvents(customer, "SUCCESS")).isOne();
        assertThat(countKeys(customer)).isOne();
        assertThat(countAudit(customer)).isOne();
        assertThat(positions(branch)).isEqualTo(before.fund(SAVINGS_FUNDING));
    }

    @Test
    void concurrentSameTypeWithDifferentKeysClaimsOnlyOneAccount() throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        var calls = together(() -> open(customer, key(), SAVINGS, branch), () -> open(customer, key(), SAVINGS, otherBranch));
        assertThat(calls.stream().map(Reply::status)).containsExactlyInAnyOrder(201, 409);
        assertRejected(calls.stream().filter(reply -> reply.status() == 409).findFirst().orElseThrow(),
                409, "ACCOUNT_TYPE_ALREADY_EXISTS");
        assertThat(countAccounts(customer)).isOne();
        assertThat(countKeys(customer)).isOne();
    }

    @Test
    void concurrentFirstSavingsAndCurrentProduceOnePrimaryMapping() throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        var calls = together(() -> open(customer, key(), SAVINGS, branch), () -> open(customer, key(), CURRENT, branch));
        assertThat(calls).allSatisfy(reply -> assertThat(reply.status()).isEqualTo(201));
        var primary = calls.stream().filter(reply -> reply.body().path("isPrimaryForDefaultPhoneUpi").asBoolean()).toList();
        assertThat(primary).hasSize(1);
        assertThat(mappedAccount(customer)).isEqualTo(accountId(primary.getFirst().body()));
        assertThat(countAccounts(customer)).isEqualTo(2);
    }

    @Test
    void concurrentDifferentCustomersCanOpenAtTheSameBranchWithIndependentMappings() throws Exception {
        Fixture first = actor(UserRole.CUSTOMER);
        Fixture second = actor(UserRole.CUSTOMER);
        var before = positions(branch);
        var calls = together(() -> open(first, key(), SAVINGS, branch), () -> open(second, key(), SAVINGS, branch));
        assertThat(mappedAccount(first)).isEqualTo(accountId(assertOpened(calls.getFirst(), SAVINGS, branch, SAVINGS_FUNDING, true)));
        assertThat(mappedAccount(second)).isEqualTo(accountId(assertOpened(calls.getLast(), SAVINGS, branch, SAVINGS_FUNDING, true)));
        assertThat(positions(branch)).isEqualTo(before.fund(SAVINGS_FUNDING.multiply(BigDecimal.valueOf(2))));
    }

    @Test
    void concurrentOpeningsAtDifferentBranchesCannotOverspendTheCentralLedger() throws Exception {
        var budget = new BigDecimal("10.00");
        UUID drainBranch = createBranch("OPEN-HTTP-DRAIN");
        BigDecimal drain = balance("CENTRAL_FUNDING").subtract(budget);
        policies(drain, CURRENT_FUNDING);
        assertOpened(open(actor(UserRole.CUSTOMER), key(), SAVINGS, drainBranch), SAVINGS, drainBranch, drain, true);
        policies(budget, CURRENT_FUNDING);
        try {
            Fixture first = actor(UserRole.CUSTOMER);
            Fixture second = actor(UserRole.CUSTOMER);
            var calls = together(() -> open(first, key(), SAVINGS, branch),
                    () -> open(second, key(), SAVINGS, otherBranch));
            assertThat(calls.stream().map(Reply::status)).containsExactlyInAnyOrder(201, 409);
            assertRejected(calls.stream().filter(reply -> reply.status() == 409).findFirst().orElseThrow(),
                    409, "INSUFFICIENT_CENTRAL_LEDGER_FUNDS");
            assertThat(balance("CENTRAL_FUNDING")).isZero();
            assertThat(countEvents(first, "FAILED") + countEvents(second, "FAILED")).isOne();
            assertThat(countAccounts(first) + countAccounts(second)).isOne();
        } finally {
            inject(new BigDecimal("1000.00"));
        }
    }

    @Test
    void openingAndFundedBranchCreationSerializeOnTheCentralLedger() throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        BigDecimal before = balance("CENTRAL_FUNDING");
        assertThat(together(() -> open(customer, key(), SAVINGS, branch).status(),
                () -> {
                    createBranch("OPEN-HTTP-CONCURRENT");
                    return 201;
                })).containsExactly(201, 201);
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(before.subtract(SAVINGS_FUNDING)
                .subtract(new BigDecimal("5.00")));
    }

    @Test
    void openingAndCapitalInjectionSerializeOnTheCentralLedger() throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        BigDecimal before = balance("CENTRAL_FUNDING");
        BigDecimal injection = new BigDecimal("30.00");
        assertThat(together(() -> open(customer, key(), SAVINGS, branch).status(),
                () -> {
                    inject(injection);
                    return 201;
                })).containsExactly(201, 201);
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(before.add(injection).subtract(SAVINGS_FUNDING));
    }

    @ParameterizedTest
    @EnumSource(WriteBoundary.class)
    void eachMandatoryWriteFailureRollsBackAndAllowsTheSameKeyToRetry(WriteBoundary boundary) throws Exception {
        Fixture customer = actor(UserRole.CUSTOMER);
        var before = positions(branch);
        String key = key();
        jdbc.sql("""
                CREATE FUNCTION fixture_reject_account_opening() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'fixture interrupted account opening'; END;
                $$
                """).update();
        jdbc.sql("CREATE TRIGGER fixture_reject_account_opening BEFORE " + boundary.action + " ON " + boundary.table
                + " FOR EACH ROW EXECUTE FUNCTION fixture_reject_account_opening()").update();
        try {
            var failure = open(customer, key, SAVINGS, branch);
            assertThat(failure.status()).isBetween(500, 599);
            assertThat(failure.body().toString()).doesNotContain("fixture interrupted account opening");
        } finally {
            jdbc.sql("DROP TRIGGER fixture_reject_account_opening ON " + boundary.table).update();
            jdbc.sql("DROP FUNCTION fixture_reject_account_opening()").update();
        }
        assertThat(positions(branch)).isEqualTo(before);
        assertThat(upiStatus(customer)).isEqualTo("RESERVED");
        assertThat(mappedAccount(customer)).isNull();
        assertThat(countAudit(customer)).isZero();
        assertThat(countKeys(customer)).isZero();
        assertThat(countEvents(customer, "SUCCESS")).isZero();
        assertThat(countEvents(customer, "FAILED")).isZero();
        assertThat(countAccounts(customer)).isZero();
        assertOpened(open(customer, key, SAVINGS, branch), SAVINGS, branch, SAVINGS_FUNDING, true);
    }

    @Test
    void closureRequestsAreScopedAndCancellableWithoutFreezingTheAccount() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var outsider = actor(UserRole.CUSTOMER);
        UUID account = historicAccount(owner, SAVINGS, "ACTIVE");
        String key = key();
        var created = requestClosure(owner, account, key);
        assertThat(created.status()).isEqualTo(201);
        UUID request = closureId(created);
        var queue = send(employee, get("/api/v1/manager/branches/" + branch + "/work-queue").param("type", "ACCOUNT_CLOSURE"));
        assertThat(queue.status()).isEqualTo(200);
        assertThat(queue.body().path("items")).anySatisfy(item -> {
            assertThat(item.path("requestId").asString()).isEqualTo(request.toString());
            assertThat(item.path("validTill")).isEqualTo(created.body().path("validTill"));
        });
        assertThat(requestClosure(owner, account, key).body()).isEqualTo(created.body());
        assertThat(Duration.between(Instant.parse(created.body().path("createdAt").asString()),
                Instant.parse(created.body().path("validTill").asString()))).isEqualTo(Duration.ofHours(72));
        assertThat(lifecycleStatus(account)).isEqualTo("ACTIVE");
        assertRejected(requestClosure(owner, account, key()), 409, "ACTIVE_CLOSURE_REQUEST_EXISTS");
        assertRejected(requestClosure(outsider, account, key()), 404, "ACCOUNT_NOT_FOUND");
        assertRejected(send(outsider, get(CLOSURES + "/" + request)), 404, "CLOSURE_REQUEST_NOT_FOUND");
        assertRejected(send(outsider, delete(CLOSURES + "/" + request)), 404, "CLOSURE_REQUEST_NOT_FOUND");

        var customerPage = send(owner, get(CLOSURES).param("accountId", account.toString()).param("pageSize", "1"));
        assertThat(customerPage.status()).isEqualTo(200);
        assertThat(customerPage.body().path("items").get(0).path("requestId").asString()).isEqualTo(request.toString());
        assertThat(send(outsider, get(CLOSURES)).body().path("totalElements").asInt()).isZero();
        assertThat(send(owner, get(CLOSURES + "/" + request)).body()).isEqualTo(created.body());
        assertRejected(send(admin, get(managerClosures(branch))), 403, "ACCESS_DENIED");
        assertRejected(send(employee, get(managerClosures(otherBranch) + "/" + request)), 404, "CLOSURE_REQUEST_NOT_FOUND");
        assertThat(send(employee, get(managerClosures(branch)).param("customerId", owner.customerId().toString())
                .param("status", "PENDING").param("sort", "validTill,asc")).body().path("totalElements").asInt()).isOne();

        assertThat(send(owner, delete(CLOSURES + "/" + request)).status()).isEqualTo(204);
        assertRejected(send(owner, get(CLOSURES + "/" + request)), 404, "CLOSURE_REQUEST_NOT_FOUND");
        assertThat(lifecycleStatus(account)).isEqualTo("ACTIVE");
        assertThat(requestClosure(owner, account, key()).status()).isEqualTo(201);
    }

    @Test
    void closureRequiresConfiguredValidityAndRechecksBalanceAndStateOnApproval() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = historicAccount(owner, CURRENT, "ACTIVE");
        String creationKey = key();
        jdbc.sql("UPDATE bank_configuration SET account_closure_request_validity_hours = NULL").update();
        assertRejected(requestClosure(owner, account, creationKey), 503, "ACCOUNT_CLOSURE_POLICY_UNAVAILABLE");
        jdbc.sql("UPDATE bank_configuration SET account_closure_request_validity_hours = 24").update();

        var funded = assertOpened(open(owner, key(), SAVINGS, branch), SAVINGS, branch, SAVINGS_FUNDING, false);
        UUID nonzero = accountId(funded);
        assertRejected(requestClosure(owner, nonzero, key()), 409, "ACCOUNT_NOT_ELIGIBLE_FOR_CLOSURE");
        UUID previousRequest = jdbc.sql("""
                INSERT INTO account_closure_request (id, account_id, customer_id, status, created_at, valid_till)
                VALUES (gen_random_uuid(), :account, :customer, 'PENDING', clock_timestamp(), clock_timestamp() + interval '1 day')
                RETURNING id
                """).param("account", nonzero).param("customer", owner.customerId()).query(UUID.class).single();
        assertRejected(reviewClosure(previousRequest, "APPROVE", key()), 409, "ACCOUNT_NOT_ELIGIBLE_FOR_CLOSURE");

        UUID request = closureId(requestClosure(owner, account, creationKey));
        jdbc.sql("""
                UPDATE account SET status = 'SUSPENDED', suspended_until = clock_timestamp() + interval '1 day'
                WHERE id = :id
                """).param("id", account).update();
        assertRejected(reviewClosure(request, "APPROVE", key()), 409, "ACCOUNT_NOT_ELIGIBLE_FOR_CLOSURE");
        jdbc.sql("UPDATE account SET status = 'ACTIVE', suspended_until = NULL WHERE id = :id").param("id", account).update();

        var result = reviewClosure(request, "REJECT", key());
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.body().path("status").asString()).isEqualTo("REJECTED");
        assertThat(result.body().path("reviewReason").asString()).isEqualTo("Review fixture");
        assertThat(lifecycleStatus(account)).isEqualTo("ACTIVE");
        assertRejected(send(owner, delete(CLOSURES + "/" + request)), 409, "CLOSURE_REQUEST_NOT_CANCELLABLE");
        assertThat(requestClosure(owner, account, key()).status()).isEqualTo(201);
    }

    @Test
    void concurrentRequestsAndCompetingApprovalAndCancellationHaveOneWinner() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = historicAccount(owner, SAVINGS, "ACTIVE");
        var creations = together(() -> requestClosure(owner, account, key()), () -> requestClosure(owner, account, key()));
        assertThat(creations.stream().map(Reply::status)).containsExactlyInAnyOrder(201, 409);
        UUID request = closureId(creations.stream().filter(reply -> reply.status() == 201).findFirst().orElseThrow());

        var outcome = together(() -> reviewClosure(request, "APPROVE", key()),
                () -> send(owner, delete(CLOSURES + "/" + request)));
        if (outcome.getFirst().status() == 200) {
            assertThat(outcome.getLast().status()).isEqualTo(409);
            assertThat(lifecycleStatus(account)).isEqualTo("CLOSURE_COOLING");
        } else {
            assertThat(outcome.getFirst().status()).isIn(404, 409);
            assertThat(outcome.getLast().status()).isEqualTo(204);
            assertThat(lifecycleStatus(account)).isEqualTo("ACTIVE");
        }
    }

    @Test
    void expiredRequestCannotBeApprovedEvenBeforeCleanup() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = historicAccount(owner, SAVINGS, "ACTIVE");
        UUID request = closureId(requestClosure(owner, account, key()));
        jdbc.sql("""
                UPDATE account_closure_request SET created_at = clock_timestamp() - interval '2 days',
                    valid_till = clock_timestamp() - interval '1 day' WHERE id = :id
                """).param("id", request).update();

        var queue = send(employee, get("/api/v1/manager/branches/" + branch + "/work-queue").param("type", "ACCOUNT_CLOSURE"));
        assertThat(queue.status()).isEqualTo(200);
        assertThat(queue.body().path("items")).noneSatisfy(item ->
                assertThat(item.path("requestId").asString()).isEqualTo(request.toString()));
        assertRejected(reviewClosure(request, "APPROVE", key()), 409, "REQUEST_ALREADY_EXPIRED");
        assertRejected(send(owner, get(CLOSURES + "/" + request)), 404, "CLOSURE_REQUEST_NOT_FOUND");
        var outcome = together(() -> reviewClosure(request, "APPROVE", key()).status(), closures::removeExpiredBatch);
        assertThat(outcome.getFirst()).isIn(404, 409);
        // The first cleanup pass can skip the row while approval holds its lock.
        assertThat(outcome.getLast() + closures.removeExpiredBatch()).isOne();
        assertThat(jdbc.sql("SELECT count(*) FROM account_closure_request WHERE id = :id")
                .param("id", request).query(Long.class).single()).isZero();
        assertThat(lifecycleStatus(account)).isEqualTo("ACTIVE");
        assertThat(requestClosure(owner, account, key()).status()).isEqualTo(201);
    }

    @Test
    void approvalAndFinalClosureAreAtomicAndPreserveFinancialRecords() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = historicAccount(owner, SAVINGS, "ACTIVE");
        UUID upi = upiId(owner);
        jdbc.sql("UPDATE upi SET status = 'ACTIVE', account_id = :account WHERE id = :upi")
                .param("account", account).param("upi", upi).update();
        UUID request = closureId(requestClosure(owner, account, key()));
        var before = positions(branch);
        var journals = jdbc.sql("SELECT count(*) FROM ledger_entry").query(Long.class).single();
        String number = jdbc.sql("SELECT account_number FROM account WHERE id = :id").param("id", account).query(String.class).single();

        String reviewKey = key();
        rejectAccountAudit("ACCOUNT_CLOSURE_APPROVED");
        try {
            assertThat(reviewClosure(request, "APPROVE", reviewKey).status()).isEqualTo(500);
        } finally {
            restoreAccountAudit();
        }
        assertThat(lifecycleStatus(account)).isEqualTo("ACTIVE");
        assertThat(send(owner, get(CLOSURES + "/" + request)).body().path("status").asString()).isEqualTo("PENDING");
        jdbc.sql("UPDATE bank_configuration SET account_closure_cooling_days = 30").update();
        var approved = reviewClosure(request, "APPROVE", reviewKey);
        assertThat(approved.status()).isEqualTo(200);
        assertThat(reviewClosure(request, "APPROVE", reviewKey).body()).isEqualTo(approved.body());
        assertRejected(reviewClosure(request, "REJECT", key()), 409, "REQUEST_ALREADY_RESOLVED");
        assertThat(lifecycleStatus(account)).isEqualTo("CLOSURE_COOLING");
        assertThat(mappedAccount(owner)).isEqualTo(account);
        assertThat(jdbc.sql("""
                SELECT closure_cooling_ends_at - updated_at = interval '30 days' FROM account WHERE id = :id
                """).param("id", account).query(Boolean.class).single()).isTrue();
        jdbc.sql("UPDATE bank_configuration SET account_closure_cooling_days = 90").update();
        assertThat(jdbc.sql("""
                SELECT closure_cooling_ends_at - updated_at = interval '30 days' FROM account WHERE id = :id
                """).param("id", account).query(Boolean.class).single()).isTrue();

        jdbc.sql("UPDATE account SET closure_cooling_ends_at = created_at + interval '1 microsecond' WHERE id = :id")
                .param("id", account).update();
        rejectAccountAudit("ACCOUNT_CLOSURE_COMPLETED");
        try {
            assertThatThrownBy(expiry::expireBatch).isInstanceOf(RuntimeException.class);
        } finally {
            restoreAccountAudit();
        }
        assertThat(lifecycleStatus(account)).isEqualTo("CLOSURE_COOLING");
        assertThat(mappedAccount(owner)).isEqualTo(account);
        expiry.expireBatch();
        expiry.expireBatch();
        assertThat(lifecycleStatus(account)).isEqualTo("CLOSED");
        assertThat(mappedAccount(owner)).isNull();
        assertThat(upiId(owner)).isEqualTo(upi);
        assertThat(upiStatus(owner)).isEqualTo("RESERVED");
        assertThat(positions(branch)).isEqualTo(before);
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entry").query(Long.class).single()).isEqualTo(journals);
        assertThat(jdbc.sql("SELECT account_number FROM account WHERE id = :id").param("id", account).query(String.class).single())
                .isEqualTo(number);
        assertOpened(open(owner, key(), SAVINGS, branch), SAVINGS, branch, SAVINGS_FUNDING, false);
        assertThat(lifecycleStatus(account)).isEqualTo("CLOSED");
        assertThat(jdbc.sql("""
                SELECT new_state ->> 'accountId' FROM audit_log
                WHERE entity_id = :request AND action = 'ACCOUNT_CLOSURE_APPROVED'
                """).param("request", request.toString()).query(String.class).single()).isEqualTo(account.toString());
    }

    private Reply requestClosure(Fixture actor, UUID account, String key) throws Exception {
        return send(actor, post(CLOSURES).contentType(MediaType.APPLICATION_JSON).header(IDEMPOTENCY_KEY, key)
                .content(json.writeValueAsString(Map.of("accountId", account, "reason", "Closure fixture"))));
    }

    private Reply reviewClosure(UUID request, String decision, String key) throws Exception {
        return send(employee, post(managerClosures(branch) + "/" + request + "/decision").contentType(MediaType.APPLICATION_JSON)
                .header(IDEMPOTENCY_KEY, key).content(json.writeValueAsString(Map.of("decision", decision, "reason", "Review fixture"))));
    }

    private static String managerClosures(UUID branch) {
        return "/api/v1/manager/branches/" + branch + "/account-closure-requests";
    }

    private static UUID closureId(Reply reply) {
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(201);
        return UUID.fromString(reply.body().path("requestId").asString());
    }

    private String lifecycleStatus(UUID account) {
        return jdbc.sql("SELECT status FROM account WHERE id = :id").param("id", account).query(String.class).single();
    }

    private void rejectAccountAudit(String action) {
        jdbc.sql("""
                CREATE FUNCTION fixture_reject_account_audit() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.action = TG_ARGV[0] THEN
                        RAISE EXCEPTION 'test rejection of account audit';
                    END IF;
                    RETURN NEW;
                END;
                $$
                """).update();
        jdbc.sql("""
                CREATE TRIGGER fixture_reject_account_audit BEFORE INSERT ON audit_log FOR EACH ROW
                EXECUTE FUNCTION fixture_reject_account_audit('%s')
                """.formatted(action)).update();
    }

    private void restoreAccountAudit() {
        jdbc.sql("DROP TRIGGER fixture_reject_account_audit ON audit_log").update();
        jdbc.sql("DROP FUNCTION fixture_reject_account_audit()").update();
    }

    @Test
    void defaultUpiRemapReusesTheAddressAndUpdatesOnlyThePrimaryIndicator() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID first = accountId(assertOpened(open(owner, key(), SAVINGS, branch), SAVINGS, branch, SAVINGS_FUNDING, true));
        UUID second = accountId(assertOpened(open(owner, key(), CURRENT, otherBranch), CURRENT, otherBranch, CURRENT_FUNDING, false));
        UUID upi = upiId(owner);
        String address = jdbc.sql("SELECT upi_address FROM upi WHERE id = :id").param("id", upi).query(String.class).single();
        var before = positions(branch);
        var otherBefore = positions(otherBranch);
        long journals = jdbc.sql("SELECT count(*) FROM ledger_entry").query(Long.class).single();

        var mapped = remap(owner, second);
        assertThat(mapped.status()).isEqualTo(200);
        assertThat(mapped.cacheControl()).isEqualTo("no-store");
        assertThat(mapped.body().propertyNames()).containsExactlyInAnyOrder("accountId", "upiAddress");
        assertThat(mapped.body().path("accountId").asString()).isEqualTo(second.toString());
        assertThat(mapped.body().path("upiAddress").asString()).isEqualTo(address);
        assertThat(upiId(owner)).isEqualTo(upi);
        assertThat(mappedAccount(owner)).isEqualTo(second);
        assertThat(upiStatus(owner)).isEqualTo("ACTIVE");
        assertThat(send(owner, get(PATH + "/" + first)).body().path("isPrimaryForDefaultPhoneUpi").asBoolean()).isFalse();
        assertThat(send(owner, get(PATH + "/" + second)).body().path("isPrimaryForDefaultPhoneUpi").asBoolean()).isTrue();
        var items = send(owner, get(PATH)).body().path("items").valueStream()
                .filter(item -> item.path("isPrimaryForDefaultPhoneUpi").asBoolean()).toList();
        assertThat(items.stream().map(item -> item.path("accountId").asString())).containsExactly(second.toString());

        var updated = jdbc.sql("SELECT updated_at FROM upi WHERE id = :id").param("id", upi)
                .query(java.time.OffsetDateTime.class).single();
        assertThat(remap(owner, second).body()).isEqualTo(mapped.body());
        assertThat(jdbc.sql("SELECT updated_at FROM upi WHERE id = :id").param("id", upi)
                .query(java.time.OffsetDateTime.class).single()).isEqualTo(updated);
        assertThat(jdbc.sql("""
                SELECT old_state ->> 'accountId' AS previous_account, new_state ->> 'accountId' AS new_account
                FROM audit_log WHERE action = 'DEFAULT_PHONE_UPI_REMAPPED' AND entity_id = :upi
                """).param("upi", upi.toString()).query().singleRow())
                .containsEntry("previous_account", first.toString()).containsEntry("new_account", second.toString());
        assertThat(positions(branch)).isEqualTo(before);
        assertThat(positions(otherBranch)).isEqualTo(otherBefore);
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entry").query(Long.class).single()).isEqualTo(journals);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUSPENDED", "CLOSURE_COOLING", "CLOSED"})
    void defaultUpiRejectsIneligibleDestinationsAndPreservesReservation(String status) throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID unavailable = historicAccount(owner, SAVINGS, status);
        var outsider = actor(UserRole.CUSTOMER);
        UUID foreign = historicAccount(outsider, SAVINGS, "ACTIVE");
        UUID reservation = upiId(owner);
        assertRejected(remap(owner, unavailable), 409, "ACCOUNT_NOT_ACTIVE");
        assertRejected(remap(owner, foreign), 404, "ACCOUNT_NOT_FOUND");
        assertRejected(remap(employee, foreign), 403, "ACCESS_DENIED");
        assertRejected(remap(admin, foreign), 403, "ACCESS_DENIED");
        assertThat(upiStatus(owner)).isEqualTo("RESERVED");
        assertThat(mappedAccount(owner)).isNull();
        assertThat(upiId(owner)).isEqualTo(reservation);
    }

    @Test
    void remappingRequiresAnEligibleCustomerAndAnUnambiguousTarget() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = historicAccount(owner, SAVINGS, "ACTIVE");
        for (String body : List.of("", "null", "{}", "{\"accountId\":null}", "{\"accountId\":7}",
                "{\"accountId\":\"1-2-3-4-5\"}", json.writeValueAsString(Map.of("accountId", account, "status", "ACTIVE")),
                "{\"accountId\":\"" + account + "\",\"accountId\":\"" + account + "\"}")) {
            assertRejected(send(owner, patch(DEFAULT_UPI).contentType(MediaType.APPLICATION_JSON).content(body)),
                    400, "VALIDATION_FAILED");
        }
        assertRejected(send(owner, patch(DEFAULT_UPI).queryParam("accountId", account.toString())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("accountId", account)))),
                400, "VALIDATION_FAILED");
        assertThat(mvc.perform(patch(DEFAULT_UPI).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("accountId", account)))).andReturn().getResponse().getStatus())
                .isEqualTo(401);
        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :user").param("user", owner.userId()).update();
        assertThat(remap(owner, account).status()).isEqualTo(401);
        assertThat(mappedAccount(owner)).isNull();
    }

    @Test
    void suspensionRetainsTheDestinationUntilTheCustomerMovesIt() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID first = accountId(assertOpened(open(owner, key(), SAVINGS, branch), SAVINGS, branch, SAVINGS_FUNDING, true));
        assertThat(managerStateChange(first, "suspension").status()).isEqualTo(200);
        assertRejected(remap(owner, first), 409, "ACCOUNT_NOT_ACTIVE");
        assertThat(mappedAccount(owner)).isEqualTo(first);
        assertThat(managerStateChange(first, "reactivation").status()).isEqualTo(200);
        assertThat(mappedAccount(owner)).isEqualTo(first);

        UUID second = accountId(assertOpened(open(owner, key(), CURRENT, branch), CURRENT, branch, CURRENT_FUNDING, false));
        assertThat(managerStateChange(first, "suspension").status()).isEqualTo(200);
        assertThat(remap(owner, second).status()).isEqualTo(200);
        assertThat(managerStateChange(first, "reactivation").status()).isEqualTo(200);
        assertThat(mappedAccount(owner)).isEqualTo(second);
    }

    @Test
    void concurrentSuspensionAndRemapFollowTheTargetAccountLock() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID first = accountId(assertOpened(open(owner, key(), SAVINGS, branch), SAVINGS, branch, SAVINGS_FUNDING, true));
        UUID second = accountId(assertOpened(open(owner, key(), CURRENT, branch), CURRENT, branch, CURRENT_FUNDING, false));
        var before = positions(branch);
        var outcome = together(() -> remap(owner, second), () -> managerStateChange(second, "suspension"));
        assertThat(outcome.getLast().status()).isEqualTo(200);
        if (outcome.getFirst().status() == 200) {
            assertThat(mappedAccount(owner)).isEqualTo(second);
        } else {
            assertRejected(outcome.getFirst(), 409, "ACCOUNT_NOT_ACTIVE");
            assertThat(mappedAccount(owner)).isEqualTo(first);
        }
        assertThat(lifecycleStatus(second)).isEqualTo("SUSPENDED");
        assertRejected(remap(owner, second), 409, "ACCOUNT_NOT_ACTIVE");
        assertThat(positions(branch)).isEqualTo(before);
    }

    @Test
    void finalClosureCannotClearAConcurrentRemapToAnotherAccount() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID first = historicAccount(owner, SAVINGS, "ACTIVE");
        UUID second = accountId(assertOpened(open(owner, key(), CURRENT, branch), CURRENT, branch, CURRENT_FUNDING, false));
        UUID upi = upiId(owner);
        assertThat(remap(owner, first).status()).isEqualTo(200);
        UUID request = closureId(requestClosure(owner, first, key()));
        assertThat(reviewClosure(request, "APPROVE", key()).status()).isEqualTo(200);
        assertThat(mappedAccount(owner)).isEqualTo(first);
        assertRejected(remap(owner, first), 409, "ACCOUNT_NOT_ACTIVE");
        jdbc.sql("UPDATE account SET closure_cooling_ends_at = created_at + interval '1 microsecond' WHERE id = :id")
                .param("id", first).update();
        var before = positions(branch);
        var results = together(() -> remap(owner, second).status(), () -> {
            expiry.expireBatch();
            return 200;
        });
        assertThat(results).containsExactly(200, 200);
        assertThat(lifecycleStatus(first)).isEqualTo("CLOSED");
        assertThat(mappedAccount(owner)).isEqualTo(second);
        assertThat(upiId(owner)).isEqualTo(upi);
        assertThat(positions(branch)).isEqualTo(before);
    }

    @Test
    void closureLeavesReservationAvailableAndOpeningDoesNotOverwriteAnExplicitRemap() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID first = historicAccount(owner, SAVINGS, "ACTIVE");
        assertThat(remap(owner, first).status()).isEqualTo(200);
        UUID request = closureId(requestClosure(owner, first, key()));
        assertThat(reviewClosure(request, "APPROVE", key()).status()).isEqualTo(200);
        jdbc.sql("UPDATE account SET closure_cooling_ends_at = created_at + interval '1 microsecond' WHERE id = :id")
                .param("id", first).update();
        expiry.expireBatch();
        assertThat(upiStatus(owner)).isEqualTo("RESERVED");
        UUID replacement = accountId(assertOpened(open(owner, key(), SAVINGS, branch), SAVINGS, branch, SAVINGS_FUNDING, false));
        assertThat(mappedAccount(owner)).isNull();

        rejectAccountAudit("DEFAULT_PHONE_UPI_REMAPPED");
        try {
            assertThat(remap(owner, replacement).status()).isEqualTo(500);
        } finally {
            restoreAccountAudit();
        }
        assertThat(mappedAccount(owner)).isNull();

        var results = together(() -> remap(owner, replacement),
                () -> open(owner, key(), CURRENT, branch));
        assertThat(results.getFirst().status()).isEqualTo(200);
        assertOpened(results.getLast(), CURRENT, branch, CURRENT_FUNDING, false);
        assertThat(mappedAccount(owner)).isEqualTo(replacement);
        assertThat(upiStatus(owner)).isEqualTo("ACTIVE");
    }

    private Reply remap(Fixture customer, UUID account) throws Exception {
        return send(customer, patch(DEFAULT_UPI).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("accountId", account))));
    }

    private Reply managerStateChange(UUID account, String operation) throws Exception {
        String path = "/api/v1/manager/branches/" + branch + "/accounts/" + account + "/" + operation;
        return send(employee, post(path).header(IDEMPOTENCY_KEY, key()).contentType(MediaType.APPLICATION_JSON)
                .content(operation.equals("suspension")
                        ? "{\"duration\":{\"value\":1,\"unit\":\"DAYS\"},\"reason\":\"Review fixture\"}" : "{}"));
    }

    private static <T> List<T> together(Callable<T> first, Callable<T> second) throws Exception {
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> awaitStart(ready, start, first));
            var right = pool.submit(() -> awaitStart(ready, start, second));
            boolean bothReady = ready.await(10, TimeUnit.SECONDS);
            start.countDown();
            assertThat(bothReady).isTrue();
            return List.of(left.get(20, TimeUnit.SECONDS), right.get(20, TimeUnit.SECONDS));
        }
    }

    private static <T> T awaitStart(CountDownLatch ready, CountDownLatch start, Callable<T> work) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Concurrent fixture did not start");
        }
        return work.call();
    }

    private Reply open(Fixture customer, String key, String type, UUID branchId) throws Exception {
        return send(customer, request(key, body(type, branchId.toString())));
    }

    private Reply send(Fixture customer, MockHttpServletRequestBuilder request) throws Exception {
        var result = mvc.perform(request.header(HttpHeaders.AUTHORIZATION, bearer(customer))).andReturn().getResponse();
        String content = result.getContentAsString();
        return new Reply(result.getStatus(), content.isEmpty() ? json.createObjectNode() : json.readTree(content),
                result.getHeader(HttpHeaders.CACHE_CONTROL));
    }

    private MockHttpServletRequestBuilder request(String key, String body) {
        var request = post(PATH).contentType(MediaType.APPLICATION_JSON).content(body);
        return key == null ? request : request.header(IDEMPOTENCY_KEY, key);
    }

    private String body(String type, String branchId) {
        return json.writeValueAsString(Map.of("accountType", type, "branchId", branchId));
    }

    private static JsonNode assertOpened(Reply reply, String type, UUID branch, BigDecimal amount, boolean primary) {
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(201);
        assertThat(reply.cacheControl()).isEqualTo("no-store");
        var body = reply.body();
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("accountId", "accountNumber", "accountType",
                "status", "branch", "balance", "isPrimaryForDefaultPhoneUpi");
        assertThat(body.path("accountNumber").stringValue()).matches("[0-9]{12}");
        assertThat(body.path("accountType").stringValue()).isEqualTo(type);
        assertThat(body.path("status").stringValue()).isEqualTo("ACTIVE");
        assertThat(body.path("branch").path("branchId").stringValue()).isEqualTo(branch.toString());
        assertThat(body.path("branch").propertyNames()).containsExactlyInAnyOrder("branchId", "branchCode", "ifsc", "name");
        assertThat(body.path("balance").decimalValue()).isEqualByComparingTo(amount);
        assertThat(body.path("isPrimaryForDefaultPhoneUpi").asBoolean()).isEqualTo(primary);
        return body;
    }

    private static void assertRejected(Reply reply, int status, String code) {
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(status);
        assertThat(reply.body().path("code").stringValue()).isEqualTo(code);
    }

    private static UUID accountId(JsonNode body) {
        return UUID.fromString(body.path("accountId").stringValue());
    }

    private void policies(BigDecimal savings, BigDecimal current) {
        jdbc.sql("""
                UPDATE bank_configuration SET initial_savings_account_funding = :savings,
                    initial_current_account_funding = :current WHERE id = 1
                """).param("savings", savings).param("current", current).update();
    }

    private UUID historicAccount(Fixture customer, String type, String status) {
        return jdbc.sql("""
                INSERT INTO account (id, customer_id, branch_id, account_type, balance, status,
                    suspended_until, closure_cooling_ends_at, closed_at, created_at, updated_at)
                VALUES (gen_random_uuid(), :customer, :branch, :type, 0, :status,
                    CASE WHEN :status = 'SUSPENDED' THEN now() + interval '1 day' END,
                    CASE WHEN :status = 'CLOSURE_COOLING' THEN now() + interval '1 day' END,
                    CASE WHEN :status = 'CLOSED' THEN now() END, now(), now())
                RETURNING id
                """).param("customer", customer.customerId()).param("branch", branch).param("type", type)
                .param("status", status).query(UUID.class).single();
    }

    private UUID upiId(Fixture customer) {
        return jdbc.sql("SELECT id FROM upi WHERE customer_id = :id").param("id", customer.customerId())
                .query(UUID.class).single();
    }

    private UUID mappedAccount(Fixture customer) {
        return jdbc.sql("SELECT account_id FROM upi WHERE customer_id = :id").param("id", customer.customerId())
                .query(UUID.class).optional().orElse(null);
    }

    private String upiStatus(Fixture customer) {
        return jdbc.sql("SELECT status FROM upi WHERE customer_id = :id").param("id", customer.customerId())
                .query(String.class).single();
    }

    private long countEvents(Fixture customer, String status) {
        return jdbc.sql("""
                SELECT count(*) FROM account_opening_funding o JOIN financial_transaction f ON f.id = o.financial_transaction_id
                WHERE o.customer_id = :id AND f.status = :status
                """).param("id", customer.customerId()).param("status", status).query(Long.class).single();
    }

    private long countAccounts(Fixture customer) {
        return jdbc.sql("SELECT count(*) FROM account WHERE customer_id = :id")
                .param("id", customer.customerId()).query(Long.class).single();
    }

    private long countKeys(Fixture customer) {
        return jdbc.sql("SELECT count(*) FROM idempotency_record WHERE user_account_id = :id AND operation_type = 'ACCOUNT_CREATION'")
                .param("id", customer.userId()).query(Long.class).single();
    }

    private long countAudit(Fixture customer) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE user_account_id = :id AND action = 'ACCOUNT_CREATION'")
                .param("id", customer.userId()).query(Long.class).single();
    }

    private Long sequence() {
        return jdbc.sql("SELECT last_value FROM customer_account_number_seq").query(Long.class).single();
    }

    private BigDecimal balance(String account) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = :code")
                .param("code", account).query(BigDecimal.class).single();
    }

    private BigDecimal branchBalance(String prefix, UUID branch) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = :code")
                .param("code", prefix + branch).query(BigDecimal.class).optional().orElse(new BigDecimal("0.00"));
    }

    private Positions positions(UUID branchId) {
        var deposits = jdbc.sql("SELECT customer_deposit_position FROM branch_financial_position WHERE branch_id = :branch")
                .param("branch", branchId).query(BigDecimal.class).single();
        return new Positions(balance("CENTRAL_FUNDING"), balance("SYSTEM_CAPITAL"), balance("BRANCH_FUNDS:" + branchId),
                deposits, balance("ACCOUNT_OPENING_EXPENSE"), branchBalance("CUSTOMER_DEPOSIT_BACKING:", branchId),
                branchBalance("CUSTOMER_DEPOSIT_LIABILITY:", branchId));
    }

    private UUID createBranch(String code) {
        return createBranch.create(admin.principal(), key(), code, code, "Test Account Opening Road", employee.employeeId()).branchId();
    }

    private void inject(BigDecimal amount) {
        inject.inject(admin.principal(), key(), amount, "Customer account opening fixtures");
    }

    private String bearer(Fixture actor) {
        return "Bearer " + tokens.issueAccessToken(actor.userId(), actor.role()).tokenValue();
    }

    private Fixture actor(UserRole role) {
        return new TransactionTemplate(manager).execute(tx -> {
            var label = key().substring(0, 24);
            Instant now = Instant.now();
            var account = UserAccount.create("opening-" + label, "fixture-hash", role, now);
            entities.persist(account);
            if (role == UserRole.CUSTOMER) {
                entities.flush();
                var profile = new CustomerIdentityService.Profile("Opening Customer", LocalDate.of(1990, 1, 1),
                        label + "@example.test", Long.toString(7_000_000_000L + ++phoneSuffix),
                        new CustomerIdentityService.Address("Fixture Address", null, "Indore", "Madhya Pradesh", "452001", "IN"), null);
                UUID customer = customers.create(account.getId(), profile, false, false);
                reservations.reserve(customer);
                return new Fixture(account.getId(), role, customer, null);
            }
            var staff = Employee.create(account, label, "Opening Fixture Staff", label + "@example.test", now);
            entities.persist(staff);
            return new Fixture(account.getId(), role, null, staff.getId());
        });
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String jwtKey() {
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        return Base64.getEncoder().encodeToString(random);
    }

    private record Fixture(UUID userId, UserRole role, UUID customerId, UUID employeeId) {
        AuthenticatedIdentity principal() {
            return new Principal(userId, role.name());
        }
    }

    private record Principal(UUID userId, String role) implements AuthenticatedIdentity {
        @Override
        public String getName() {
            return userId.toString();
        }
    }

    private record Reply(int status, JsonNode body, String cacheControl) {}

    private record Positions(BigDecimal central, BigDecimal capital, BigDecimal branchFunds, BigDecimal deposits,
                             BigDecimal expense, BigDecimal backing, BigDecimal liability) {
        Positions fund(BigDecimal amount) {
            return new Positions(central.subtract(amount), capital, branchFunds, deposits.add(amount),
                    expense.add(amount), backing.add(amount), liability.add(amount));
        }
    }

    enum WriteBoundary {
        FINANCE("INSERT", "ledger_entry"),
        UPI("UPDATE", "upi"),
        SNAPSHOT("INSERT", "account_opening_result"),
        AUDIT("INSERT", "audit_log"),
        IDEMPOTENCY("UPDATE", "idempotency_record");

        final String action;
        final String table;

        WriteBoundary(String action, String table) {
            this.action = action;
            this.table = table;
        }
    }
}
