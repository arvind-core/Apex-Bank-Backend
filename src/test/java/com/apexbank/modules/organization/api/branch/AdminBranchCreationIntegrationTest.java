package com.apexbank.modules.organization.api.branch;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.finance.domain.ledger.BranchFinancialPosition;
import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import com.apexbank.modules.idempotency.application.cleanup.IdempotencyRetentionCleanup;
import com.apexbank.modules.organization.domain.branch.Branch;
import com.apexbank.modules.organization.domain.branch.BranchManagerAssignment;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true",
        "server.forward-headers-strategy=none",
        "apexbank.organization.http-enabled=true",
        "apexbank.organization.branch-creation-retention=PT3H",
        "apexbank.finance.central-ledger.http-enabled=true",
        "apexbank.finance.central-ledger.injection-retention=PT3H"
})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AdminBranchCreationIntegrationTest {
    private static final String BRANCHES = "/api/v1/admin/branches";
    private static final String CENTRAL = "/api/v1/admin/ledger/central";
    private static final BigDecimal DEFAULT_FUNDING = new BigDecimal("25.01");

    @Autowired private MockMvc http;
    @Autowired private JdbcClient jdbc;
    @Autowired private EntityManager entities;
    @Autowired private TokenOperations tokens;
    @Autowired private IdempotencyRetentionCleanup cleanup;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JsonMapper json;

    @DynamicPropertySource
    static void configureTestJwt(DynamicPropertyRegistry properties) {
        String access = testKey();
        String refresh = testKey();
        properties.add("apexbank.auth.jwt.access-signing-key", () -> access);
        properties.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
    }

    @BeforeEach
    void configurePolicy() {
        policy(DEFAULT_FUNDING);
    }

    @Test
    void createsOneBranchWithBalancedFundingAndAuditableHistoricalEffects() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        schedule(manager, false);
        inject(admin, "40.00").andExpect(status().isCreated());
        BigDecimal centralBefore = centralBalance();
        BigDecimal capitalBefore = balance("SYSTEM_CAPITAL");
        String code = code();
        String result = create(admin, key(), body(" " + code.toLowerCase(java.util.Locale.ROOT) + " ",
                manager.employeeId()))
                .andExpect(status().isCreated()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.status").value("ACTIVE")).andExpect(jsonPath("$.branchCode").value(code))
                .andExpect(jsonPath("$.managerId").value(manager.employeeId().toString()))
                .andExpect(jsonPath("$.location.address").value("10 Test Road"))
                .andExpect(jsonPath("$.initialBranchFunds").value(25.01))
                .andExpect(jsonPath("$.customerDepositPosition").value(0.0))
                .andReturn().getResponse().getContentAsString();
        var response = json.readTree(result);
        UUID branch = UUID.fromString(response.path("branchId").stringValue());
        String reference = response.path("fundingTransactionReference").stringValue();
        assertThat(centralBalance()).isEqualByComparingTo(centralBefore.subtract(DEFAULT_FUNDING));
        assertThat(balance("SYSTEM_CAPITAL")).isEqualByComparingTo(capitalBefore);
        assertThat(balance("BRANCH_FUNDS:" + branch)).isEqualByComparingTo(DEFAULT_FUNDING);
        assertThat(employeeStatus(manager)).isEqualTo("ACTIVE");
        assertThat(jdbc.sql("""
                SELECT count(*) FROM branch_manager_assignment
                WHERE branch_id = :branch AND manager_id = :manager AND status = 'ACTIVE'
                """).param("branch", branch).param("manager", manager.employeeId()).query(Long.class).single())
                .isEqualTo(1);
        assertThat(jdbc.sql("""
                SELECT a.account_code || ' ' || e.entry_type FROM ledger_entry e
                JOIN ledger_account a ON a.id = e.ledger_account_id
                JOIN financial_transaction f ON f.id = e.financial_transaction_id
                WHERE f.transaction_reference = :ref AND e.amount = :amount ORDER BY a.account_code
                """).param("ref", reference).param("amount", DEFAULT_FUNDING).query(String.class).list())
                .containsExactly("BRANCH_FUNDS:" + branch + " DEBIT", "CENTRAL_FUNDING CREDIT");
        assertThat(jdbc.sql("""
                SELECT count(*) FROM branch_financial_movement m JOIN branch_initial_funding i
                    ON i.financial_transaction_id = m.financial_transaction_id AND i.branch_id = m.branch_id
                JOIN audit_log a ON a.branch_id = i.branch_id AND a.action = 'BRANCH_CREATION'
                JOIN branch_manager_assignment s ON s.id = i.assignment_id
                WHERE m.branch_id = :branch AND m.position_type = 'BRANCH_FUNDS' AND m.direction = 'INCREASE'
                    AND m.previous_position = 0 AND m.resulting_position = :amount AND a.user_account_id = :admin
                    AND a.new_state ->> 'assignmentId' = s.id::text
                    AND a.new_state ->> 'transactionReference' = :ref
                """).param("branch", branch).param("amount", DEFAULT_FUNDING).param("admin", admin.accountId())
                .param("ref", reference).query(Long.class).single()).isEqualTo(1);
        http.perform(get(CENTRAL + "/movements").header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].transactionReference").value(reference))
                .andExpect(jsonPath("$.items[0].movementType").value("BRANCH_INITIAL_FUNDING"))
                .andExpect(jsonPath("$.items[0].direction").value("DECREASE"));
        http.perform(get(CENTRAL + "/movements").param("type", "CENTRAL_FUND_INJECTION")
                .header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].movementType").value("CENTRAL_FUND_INJECTION"));
        http.perform(get(CENTRAL + "/movements").param("type", "BRANCH_INITIAL_FUNDING")
                .header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].transactionReference").value(reference));
    }

    @Test
    void replaysTheOriginalResultAfterPolicyProfileAndLedgerChanges() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        inject(admin, "60.00").andExpect(status().isCreated());
        String code = code();
        String key = key();
        String original = create(admin, key, body(code, manager.employeeId())).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        policy(new BigDecimal("0.49"));
        create(admin, key(), body(code(), manager.employeeId())).andExpect(status().isCreated())
                .andExpect(jsonPath("$.initialBranchFunds").value(0.49));
        jdbc.sql("UPDATE branch SET name = 'Edited profile', address = 'New address' WHERE branch_code = :code")
                .param("code", code).update();
        jdbc.sql("UPDATE bank_configuration SET initial_branch_funding = NULL WHERE id = 1").update();
        BigDecimal beforeReplay = centralBalance();
        assertThat(create(admin, key, body(" " + code + " ", manager.employeeId())).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).isEqualTo(original);
        assertThat(centralBalance()).isEqualByComparingTo(beforeReplay);
        create(admin, key, body(code(), manager.employeeId())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        assertThat(jdbc.sql("""
                SELECT count(*) FROM branch_manager_assignment WHERE manager_id = :manager AND status = 'ACTIVE'
                """).param("manager", manager.employeeId()).query(Long.class).single()).isEqualTo(2);
        policy(DEFAULT_FUNDING);
        create(admin, key(), body(code, manager.employeeId())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BRANCH_CODE_CONFLICT"));
    }

    @Test
    void rejectsMissingPolicyAndInsufficientFundsWithoutApplyingManagerStateChanges() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        schedule(manager, false);
        String code = code();
        String key = key();
        BigDecimal before = centralBalance();
        jdbc.sql("DELETE FROM bank_configuration WHERE id = 1").update();
        create(admin, key, body(code, manager.employeeId())).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("BRANCH_FUNDING_POLICY_UNAVAILABLE"));
        policy(before.add(BigDecimal.ONE));
        create(admin, key, body(code, manager.employeeId())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_CENTRAL_LEDGER_FUNDS"));
        assertRolledBack(admin, manager, code, before);
        inject(admin, "27.00").andExpect(status().isCreated());
        policy(DEFAULT_FUNDING);
        create(admin, key, body(code, manager.employeeId())).andExpect(status().isCreated());
    }

    @Test
    void databaseRejectsCommitOfAnOtherwiseCompleteActiveBranchWithoutAnAllocation() {
        var manager = identity(UserRole.MANAGER);
        String code = code();
        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            Instant now = Instant.now();
            Branch branch = Branch.open(code, "Unfunded fixture", "Test Road", manager.employeeId(), now);
            entities.persist(branch);
            entities.flush();
            entities.persist(BranchManagerAssignment.start(branch.getId(), manager.employeeId(), now));
            LedgerAccount account = LedgerAccount.openBranchFunds(branch.getId(), now);
            entities.persist(account);
            entities.persist(BranchFinancialPosition.open(account, now));
        })).hasStackTraceContaining("fk_active_branch_initial_funding");
        assertThat(jdbc.sql("SELECT id FROM branch WHERE branch_code = :code").param("code", code)
                .query(UUID.class).optional()).isEmpty();
    }

    @Test
    void databaseRejectsAStatusTransitionToActiveWithoutInitialFunding() {
        var manager = identity(UserRole.MANAGER);
        UUID branch = UUID.randomUUID();
        var transaction = new TransactionTemplate(transactions);
        transaction.executeWithoutResult(tx -> {
            jdbc.sql("""
                    INSERT INTO branch (id, branch_code, name, address, status, created_at, updated_at)
                    VALUES (:branch, :code, 'Inactive fixture', 'Test Road', 'INACTIVE', now(), now())
                    """).param("branch", branch).param("code", code()).update();
            Instant now = Instant.now();
            LedgerAccount account = LedgerAccount.openBranchFunds(branch, now);
            entities.persist(account);
            entities.persist(BranchFinancialPosition.open(account, now));
        });

        assertThatThrownBy(() -> transaction.executeWithoutResult(tx -> {
            jdbc.sql("UPDATE branch SET status = 'ACTIVE', current_manager_id = :manager WHERE id = :id")
                    .param("id", branch).param("manager", manager.employeeId()).update();
            entities.persist(BranchManagerAssignment.start(branch, manager.employeeId(), Instant.now()));
        })).hasStackTraceContaining("fk_active_branch_initial_funding");
        assertThat(jdbc.sql("SELECT status FROM branch WHERE id = :id").param("id", branch)
                .query(String.class).single()).isEqualTo("INACTIVE");
        assertThat(jdbc.sql("SELECT id FROM branch_manager_assignment WHERE branch_id = :id").param("id", branch)
                .query(UUID.class).optional()).isEmpty();
    }

    @Test
    void rejectsWrongRolesMissingInactiveLockedAndExpiredManagers() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        var customer = identity(UserRole.CUSTOMER);
        String body = body(code(), manager.employeeId());
        http.perform(request(body).header("Idempotency-Key", key())).andExpect(status().isUnauthorized());
        create(manager, key(), body).andExpect(status().isForbidden());
        create(customer, key(), body).andExpect(status().isForbidden());
        create(admin, key(), body(code(), admin.employeeId())).andExpect(status().isUnprocessableContent());
        create(admin, key(), body(code(), customer.accountId())).andExpect(status().isUnprocessableContent());
        create(admin, key(), body(code(), UUID.randomUUID())).andExpect(status().isUnprocessableContent());

        for (String state : new String[]{"LOCKED", "INACTIVE"}) {
            jdbc.sql("UPDATE user_account SET status = :status WHERE id = :id")
                    .param("status", state).param("id", manager.accountId()).update();
            create(admin, key(), body).andExpect(status().isUnprocessableContent());
        }
        jdbc.sql("UPDATE user_account SET status = 'ACTIVE' WHERE id = :id").param("id", manager.accountId()).update();
        jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE id = :id").param("id", manager.employeeId()).update();
        create(admin, key(), body).andExpect(status().isUnprocessableContent());
        schedule(manager, true);
        create(admin, key(), body).andExpect(status().isUnprocessableContent());
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", admin.accountId()).update();
        create(admin, key(), body).andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsMalformedPostedDataExtraFieldsAndAmbiguousHeaders() throws Exception {
        var admin = identity(UserRole.ADMIN);
        String valid = body(code(), identity(UserRole.MANAGER).employeeId());
        for (String malformed : new String[]{"{}", valid + " {}", valid.replace("Test Branch", ""),
                valid.replace("\"name\":", "\"name\":\"second\",\"name\":"),
                valid.replace("\"address\":", "\"address\":\"second\",\"address\":"),
                valid.replace("\"location\":", "\"amount\":25,\"location\":"),
                valid.replace("\"address\":", "\"state\":\"MP\",\"address\":"),
                valid.replaceFirst("[0-9a-f]{8}-[0-9a-f-]{27}", "1-1-1-1-1"),
                valid + " ".repeat(8192)}) {
            create(admin, key(), malformed).andExpect(status().isBadRequest());
        }
        create(admin, "space in key", valid).andExpect(status().isBadRequest());
        http.perform(request(valid).header(HttpHeaders.AUTHORIZATION, bearer(admin))).andExpect(status().isBadRequest());
        http.perform(request(valid).header(HttpHeaders.AUTHORIZATION, bearer(admin))
                .header("Idempotency-Key", key(), key())).andExpect(status().isBadRequest());
        http.perform(request(valid).queryParam("amount", "5").header(HttpHeaders.AUTHORIZATION, bearer(admin))
                .header("Idempotency-Key", key())).andExpect(status().isBadRequest());
        http.perform(request(valid).header(HttpHeaders.AUTHORIZATION, bearer(admin))
                .header(HttpHeaders.ORIGIN, "http://other.example").header("Idempotency-Key", key()))
                .andExpect(status().isForbidden());
    }

    @Test
    void concurrentIdenticalRequestsReturnOneDurableResult() throws Exception {
        var admin = identity(UserRole.ADMIN);
        inject(admin, "50.00").andExpect(status().isCreated());
        BigDecimal before = centralBalance();
        String body = body(code(), identity(UserRole.MANAGER).employeeId());
        String key = key();
        var responses = concurrently(() -> response(admin, key, body), () -> response(admin, key, body));
        assertThat(responses.first()).isEqualTo(responses.second());
        assertThat(responses.first().status()).isEqualTo(201);
        assertThat(centralBalance()).isEqualByComparingTo(before.subtract(DEFAULT_FUNDING));
    }

    @Test
    void concurrentAllocationsCompeteForOneAvailableAllocation() throws Exception {
        var first = identity(UserRole.ADMIN);
        var second = identity(UserRole.ADMIN);
        inject(first, "10.00").andExpect(status().isCreated());
        BigDecimal before = centralBalance();
        BigDecimal funding = before.subtract(new BigDecimal("0.01"));
        policy(funding);
        String firstBody = body(code(), identity(UserRole.MANAGER).employeeId());
        String secondBody = body(code(), identity(UserRole.MANAGER).employeeId());
        var results = concurrently(() -> response(first, key(), firstBody), () -> response(second, key(), secondBody));
        assertThat(Stream.of(results.first().status(), results.second().status())).containsExactlyInAnyOrder(201, 409);
        assertThat(centralBalance()).isEqualByComparingTo("0.01");
    }

    @Test
    void concurrentDuplicateCodesRetainOneBranchAndOneAllocation() throws Exception {
        var first = identity(UserRole.ADMIN);
        var second = identity(UserRole.ADMIN);
        inject(first, "60.00").andExpect(status().isCreated());
        BigDecimal before = centralBalance();
        String code = code();
        String firstBody = body(code, identity(UserRole.MANAGER).employeeId());
        String secondBody = body(code, identity(UserRole.MANAGER).employeeId());
        var results = concurrently(() -> response(first, key(), firstBody), () -> response(second, key(), secondBody));
        assertThat(Stream.of(results.first().status(), results.second().status())).containsExactlyInAnyOrder(201, 409);
        assertThat(Stream.of(results.first(), results.second()).filter(result -> result.status() == 409)
                .findFirst().orElseThrow().body()).contains("BRANCH_CODE_CONFLICT");
        assertThat(centralBalance()).isEqualByComparingTo(before.subtract(DEFAULT_FUNDING));
    }

    @Test
    void concurrentInjectionAndAllocationKeepBothMovements() throws Exception {
        var injector = identity(UserRole.ADMIN);
        var creator = identity(UserRole.ADMIN);
        inject(injector, "50.00").andExpect(status().isCreated());
        BigDecimal before = centralBalance();
        BigDecimal capitalBefore = balance("SYSTEM_CAPITAL");
        String body = body(code(), identity(UserRole.MANAGER).employeeId());
        var results = concurrently(() -> inject(injector, "7.51").andReturn().getResponse().getStatus(),
                () -> response(creator, key(), body).status());
        assertThat(results.first()).isEqualTo(201);
        assertThat(results.second()).isEqualTo(201);
        assertThat(centralBalance()).isEqualByComparingTo(before.add(new BigDecimal("7.51")).subtract(DEFAULT_FUNDING));
        assertThat(balance("SYSTEM_CAPITAL")).isEqualByComparingTo(capitalBefore.add(new BigDecimal("7.51")));
    }

    @Test
    void independentlyReconcilesLedgerPositionsAfterInterleavedPostingReplayAndRollback() throws Exception {
        var allocator = identity(UserRole.ADMIN);
        var injector = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        inject(injector, "40.00").andExpect(status().isCreated());
        String firstBody = body(code(), manager.employeeId());
        String originalKey = key();
        policy(new BigDecimal("12.34"));
        var original = response(allocator, originalKey, firstBody);
        assertThat(original.status()).isEqualTo(201);

        policy(new BigDecimal("5.67"));
        String secondBody = body(code(), manager.employeeId());
        var pair = concurrently(() -> statusOf(inject(injector, "7.89")),
                () -> response(allocator, key(), secondBody).status());
        assertThat(pair).isEqualTo(new Pair<>(201, 201));
        assertThat(response(allocator, originalKey, firstBody)).isEqualTo(original);
        String originalReference = json.readTree(original.body()).path("fundingTransactionReference").stringValue();
        jdbc.sql("""
                UPDATE idempotency_record SET created_at = now() - interval '2 hours',
                    updated_at = now() - interval '1 hour', expires_at = now() - interval '1 minute'
                WHERE result_reference = (SELECT id FROM financial_transaction WHERE transaction_reference = :reference)
                """).param("reference", originalReference).update();
        int removed = new TransactionTemplate(transactions).execute(tx -> cleanup.deleteExpiredBatch(Instant.now(), 100));
        assertThat(removed).isEqualTo(1);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM branch_initial_funding i JOIN financial_transaction f
                    ON f.id = i.financial_transaction_id WHERE f.transaction_reference = :reference
                """).param("reference", originalReference).query(Long.class).single()).isEqualTo(1);

        BigDecimal beforeFailure = centralBalance();
        policy(beforeFailure.add(new BigDecimal("0.01")));
        String unfulfilledCode = code();
        create(allocator, key(), body(unfulfilledCode, manager.employeeId())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_CENTRAL_LEDGER_FUNDS"));
        assertThat(jdbc.sql("SELECT id FROM branch WHERE branch_code = :code").param("code", unfulfilledCode)
                .query(UUID.class).optional()).isEmpty();

        var balances = jdbc.sql("""
                SELECT a.account_code, a.balance, coalesce(sum(CASE
                    WHEN e.entry_type = 'DEBIT' THEN e.amount ELSE -e.amount END), 0)
                    * CASE WHEN a.account_type IN ('ASSET', 'EXPENSE') THEN 1 ELSE -1 END AS entry_balance
                FROM ledger_account a LEFT JOIN ledger_entry e ON e.ledger_account_id = a.id
                GROUP BY a.id
                """).query().listOfRows();
        assertThat(balances).isNotEmpty().allSatisfy(row ->
                assertThat((BigDecimal) row.get("balance")).as((String) row.get("account_code"))
                        .isEqualByComparingTo((BigDecimal) row.get("entry_balance")));
        assertThat(jdbc.sql("""
                SELECT sum(balance) FILTER (WHERE account_type = 'ASSET')
                    - sum(balance) FILTER (WHERE account_code = 'SYSTEM_CAPITAL') FROM ledger_account
                """).query(BigDecimal.class).single()).isEqualByComparingTo(BigDecimal.ZERO);

        assertThat(jdbc.sql("""
                SELECT f.id FROM financial_transaction f LEFT JOIN ledger_entry e ON e.financial_transaction_id = f.id
                WHERE f.status = 'SUCCESS'
                GROUP BY f.id HAVING count(e.id) <> 2 OR sum(CASE
                    WHEN e.entry_type = 'DEBIT' THEN e.amount ELSE -e.amount END) <> 0
                """).query(UUID.class).list()).isEmpty();
        assertThat(jdbc.sql("""
                SELECT m.financial_transaction_id FROM central_ledger_movement m
                LEFT JOIN (
                    SELECT e.financial_transaction_id, sum(CASE
                        WHEN e.entry_type = 'DEBIT' THEN e.amount ELSE -e.amount END) AS delta
                    FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
                    WHERE a.account_code = 'CENTRAL_FUNDING' GROUP BY e.financial_transaction_id
                ) l ON l.financial_transaction_id = m.financial_transaction_id
                WHERE l.delta IS DISTINCT FROM m.resulting_balance - m.previous_balance
                """).query(UUID.class).list()).isEmpty();
        assertThat(jdbc.sql("""
                SELECT i.branch_id FROM branch_initial_funding i
                JOIN branch_financial_position p ON p.branch_id = i.branch_id
                JOIN ledger_account a ON a.id = p.funding_account_id
                LEFT JOIN ledger_entry e ON e.financial_transaction_id = i.financial_transaction_id
                    AND e.ledger_account_id = a.id AND e.entry_type = 'DEBIT'
                LEFT JOIN branch_financial_movement m ON m.financial_transaction_id = i.financial_transaction_id
                    AND m.branch_id = i.branch_id AND m.position_type = 'BRANCH_FUNDS'
                WHERE m.resulting_position IS DISTINCT FROM e.amount OR m.previous_position <> 0
                    OR a.balance IS DISTINCT FROM e.amount OR p.customer_deposit_position <> 0
                """).query(UUID.class).list()).isEmpty();
    }

    private static int statusOf(ResultActions result) {
        return result.andReturn().getResponse().getStatus();
    }

    @ParameterizedTest
    @EnumSource(FailureBoundary.class)
    void rollsBackEveryBranchEffectWhenAPersistenceBoundaryFails(FailureBoundary boundary) throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        schedule(manager, false);
        inject(admin, "30.00").andExpect(status().isCreated());
        String code = code();
        String key = key();
        BigDecimal before = centralBalance();
        long countBefore = allocationCount();
        jdbc.sql("""
                CREATE FUNCTION reject_branch_creation_fixture() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'Branch persistence fixture' USING ERRCODE = '23514';
                END;
                $$
                """).update();
        try {
            jdbc.sql("""
                    CREATE TRIGGER reject_branch_creation_fixture BEFORE %s ON %s
                    FOR EACH ROW EXECUTE FUNCTION reject_branch_creation_fixture()
                    """.formatted(boundary.operation, boundary.table)).update();
            create(admin, key, body(code, manager.employeeId())).andExpect(status().isInternalServerError());
        } finally {
            jdbc.sql("DROP TRIGGER IF EXISTS reject_branch_creation_fixture ON " + boundary.table).update();
            jdbc.sql("DROP FUNCTION reject_branch_creation_fixture()").update();
        }
        assertRolledBack(admin, manager, code, before);
        assertThat(allocationCount()).isEqualTo(countBefore);
        create(admin, key, body(code, manager.employeeId())).andExpect(status().isCreated());
        assertThat(employeeStatus(manager)).isEqualTo("ACTIVE");
    }

    private void assertRolledBack(Identity admin, Identity manager, String code, BigDecimal before) {
        assertThat(centralBalance()).isEqualByComparingTo(before);
        assertThat(employeeStatus(manager)).isEqualTo("DEACTIVATION_SCHEDULED");
        assertThat(jdbc.sql("SELECT id FROM branch WHERE branch_code = :code").param("code", code)
                .query(UUID.class).optional()).isEmpty();
        assertThat(jdbc.sql("""
                SELECT id FROM branch_manager_assignment WHERE manager_id = :manager
                """).param("manager", manager.employeeId()).query(UUID.class).optional()).isEmpty();
        assertThat(jdbc.sql("""
                SELECT id FROM idempotency_record WHERE user_account_id = :admin AND operation_type = 'BRANCH_CREATION'
                """).param("admin", admin.accountId()).query(UUID.class).optional()).isEmpty();
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_log WHERE user_account_id = :admin AND action = 'BRANCH_CREATION'
                """).param("admin", admin.accountId()).query(Long.class).single()).isZero();
    }

    private long allocationCount() {
        return jdbc.sql("SELECT count(*) FROM financial_transaction WHERE transaction_type = 'BRANCH_INITIAL_FUNDING'")
                .query(Long.class).single();
    }

    private void policy(BigDecimal amount) {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, initial_branch_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, :amount, now(), now())
                ON CONFLICT (id) DO UPDATE SET initial_branch_funding = EXCLUDED.initial_branch_funding
                """).param("amount", amount).update();
    }

    private Identity identity(UserRole role) {
        return new TransactionTemplate(transactions).execute(tx -> {
            String label = UUID.randomUUID().toString().substring(0, 24);
            Instant now = Instant.now();
            var account = UserAccount.create("test-" + label, "test-only-hash", role, now);
            entities.persist(account);
            if (role == UserRole.CUSTOMER) {
                return new Identity(account.getId(), null, role);
            }
            var employee = Employee.create(account, label, "Test Employee", label + "@example.test", now);
            entities.persist(employee);
            return new Identity(account.getId(), employee.getId(), role);
        });
    }

    private void schedule(Identity manager, boolean expired) {
        jdbc.sql("""
                UPDATE employee SET status = 'DEACTIVATION_SCHEDULED',
                    deactivation_scheduled_at = now() + (CASE WHEN :expired THEN interval '-1 day' ELSE interval '15 days' END)
                WHERE id = :id
                """).param("id", manager.employeeId()).param("expired", expired).update();
    }

    private String employeeStatus(Identity manager) {
        return jdbc.sql("SELECT status FROM employee WHERE id = :id")
                .param("id", manager.employeeId()).query(String.class).single();
    }

    private ResultActions inject(Identity actor, String amount) throws Exception {
        return http.perform(post(CENTRAL + "/injections").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, bearer(actor)).header("Idempotency-Key", key())
                .content("{\"amount\":" + amount + ",\"reason\":\"Branch funding test capital\"}"));
    }

    private ResultActions create(Identity actor, String key, String body) throws Exception {
        return http.perform(request(body).header(HttpHeaders.AUTHORIZATION, bearer(actor)).header("Idempotency-Key", key));
    }

    private Response response(Identity actor, String key, String body) throws Exception {
        var result = create(actor, key, body).andReturn().getResponse();
        return new Response(result.getStatus(), result.getContentAsString());
    }

    private static MockHttpServletRequestBuilder request(String body) {
        return post(BRANCHES).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private String bearer(Identity identity) {
        return "Bearer " + tokens.issueAccessToken(identity.accountId(), identity.role()).tokenValue();
    }

    private BigDecimal centralBalance() {
        return balance("CENTRAL_FUNDING");
    }

    private BigDecimal balance(String code) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = :code")
                .param("code", code).query(BigDecimal.class).single();
    }

    private static String code() {
        return "BR-" + UUID.randomUUID().toString().substring(0, 12).toUpperCase(java.util.Locale.ROOT);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String testKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private static String body(String code, UUID manager) {
        return """
                {"branchCode":"%s","name":"Test Branch","location":{"address":"10 Test Road"},"managerId":"%s"}
                """.formatted(code, manager);
    }

    private static <T> Pair<T> concurrently(Callable<T> first, Callable<T> second) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> { start.await(); return first.call(); });
            var b = executor.submit(() -> { start.await(); return second.call(); });
            start.countDown();
            return new Pair<>(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        }
    }

    private record Identity(UUID accountId, UUID employeeId, UserRole role) {}

    private record Response(int status, String body) {}

    private record Pair<T>(T first, T second) {}

    enum FailureBoundary {
        IDEMPOTENCY_CLAIM("INSERT", "idempotency_record"),
        BRANCH("INSERT", "branch"),
        ASSIGNMENT("INSERT", "branch_manager_assignment"),
        FUNDING_ACCOUNT("INSERT", "ledger_account"),
        POSITION("INSERT", "branch_financial_position"),
        FINANCIAL_TRANSACTION("INSERT", "financial_transaction"),
        TRANSACTION_PARTY("INSERT", "transaction_party"),
        LEDGER_ENTRY("INSERT", "ledger_entry"),
        CENTRAL_MOVEMENT("INSERT", "central_ledger_movement"),
        BRANCH_MOVEMENT("INSERT", "branch_financial_movement"),
        MANAGER_CANCELLATION("UPDATE", "employee"),
        FUNDING_SNAPSHOT("INSERT", "branch_initial_funding"),
        AUDIT("INSERT", "audit_log"),
        IDEMPOTENCY_COMPLETION("UPDATE", "idempotency_record");

        private final String operation;
        private final String table;

        FailureBoundary(String operation, String table) {
            this.operation = operation;
            this.table = table;
        }
    }
}
