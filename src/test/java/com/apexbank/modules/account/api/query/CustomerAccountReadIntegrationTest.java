package com.apexbank.modules.account.api.query;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.application.query.AccountListQuery;
import com.apexbank.modules.account.application.query.ReadCustomerAccounts;
import com.apexbank.modules.account.domain.Account.Status;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.organization.application.branch.CreateBranch;
import com.apexbank.modules.upi.application.initialization.DefaultUpiReservationService;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.account.http-enabled=true", "apexbank.account.opening-retention=PT1H",
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none",
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.organization.branch-creation-retention=PT1H", "apexbank.upi.bank-suffix=account-read.test"
})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CustomerAccountReadIntegrationTest {
    private static final String PATH = "/api/v1/accounts";
    private static final OffsetDateTime CREATED = OffsetDateTime.parse("2026-12-01T02:03:04Z");
    private static final BigDecimal SAVINGS_BALANCE = new BigDecimal("15.23");
    private static final BigDecimal CURRENT_BALANCE = new BigDecimal("39.18");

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
    @Autowired private ReadCustomerAccounts reads;
    @Autowired private AccountAccess access;

    private UUID branch;
    private UUID otherBranch;
    private int phoneSuffix;

    @DynamicPropertySource
    static void jwtKeys(DynamicPropertyRegistry registry) {
        String accessKey = key();
        String refreshKey = key();
        registry.add("apexbank.auth.jwt.access-signing-key", () -> accessKey);
        registry.add("apexbank.auth.jwt.refresh-signing-key", () -> refreshKey);
    }

    @BeforeAll
    void createFundedBranches() {
        jdbc.sql("""
                INSERT INTO bank_configuration
                    (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                     otp_resend_cooldown_seconds, initial_branch_funding, initial_savings_account_funding,
                     initial_current_account_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 5.00, 15.23, 39.18, now(), now())
                """).update();
        var admin = actor(UserRole.ADMIN);
        var employee = actor(UserRole.MANAGER);
        inject.inject(admin.principal(), UUID.randomUUID().toString(), new BigDecimal("1000.00"), "Account read fixtures");
        branch = createBranch.create(admin.principal(), UUID.randomUUID().toString(), "READ-A", "First Branch",
                "Account Read Fixture Road", employee.employeeId()).branchId();
        otherBranch = createBranch.create(admin.principal(), UUID.randomUUID().toString(), "READ-B", "Second Branch",
                "Second Fixture Road", employee.employeeId()).branchId();
    }

    @Test
    void emptyCustomerPageHasDefaultPaginationAndNoOtherCustomersAccounts() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        open(actor(UserRole.CUSTOMER), AccountType.SAVINGS, branch);
        read(customer, get(PATH)).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.page").value(0)).andExpect(jsonPath("$.pageSize").value(20))
                .andExpect(jsonPath("$.totalElements").value(0)).andExpect(jsonPath("$.totalPages").value(0));
    }

    @Test
    void readsOneAccountAndThenTwoAccountsWithCurrentBalancesAndBranchRepresentation() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID savings = open(customer, AccountType.SAVINGS, branch);
        var one = body(read(customer, get(PATH)).andExpect(status().isOk()));
        assertThat(one.path("totalElements").asLong()).isOne();
        assertSummary(one.path("items").get(0), savings, branch, AccountType.SAVINGS, SAVINGS_BALANCE, true);

        UUID current = open(customer, AccountType.CURRENT, otherBranch);
        var page = body(read(customer, get(PATH)).andExpect(status().isOk()));
        assertThat(page.path("totalElements").asLong()).isEqualTo(2);
        assertSummary(page.path("items").get(0), current, otherBranch, AccountType.CURRENT, CURRENT_BALANCE, false);
        assertSummary(page.path("items").get(1), savings, branch, AccountType.SAVINGS, SAVINGS_BALANCE, true);

        var details = body(read(customer, get(PATH + "/" + current))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store")));
        assertThat(details.propertyNames()).containsExactlyInAnyOrder("accountId", "accountNumber", "accountType",
                "status", "branch", "balance", "isPrimaryForDefaultPhoneUpi", "createdAt", "updatedAt");
        assertThat(details.path("createdAt").stringValue()).isNotBlank().isEqualTo(details.path("updatedAt").stringValue());
        assertThat(details.path("balance").decimalValue()).isEqualByComparingTo(CURRENT_BALANCE);
        assertThat(details.path("branch").path("branchCode").stringValue()).isEqualTo("READ-B");
        assertThat(details.path("branch").path("name").stringValue()).isEqualTo("Second Branch");
        assertThat(details.path("branch").propertyNames()).containsExactlyInAnyOrder("branchId", "branchCode", "ifsc", "name");
    }

    @Test
    void derivesPrimaryFromTheCurrentUpiMappingAndUsesCurrentBranchData() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID savings = open(customer, AccountType.SAVINGS, branch);
        UUID current = open(customer, AccountType.CURRENT, otherBranch);
        jdbc.sql("UPDATE upi SET account_id = :account WHERE customer_id = :customer")
                .param("account", current).param("customer", customer.customerId()).update();
        jdbc.sql("UPDATE branch SET name = 'Updated Branch' WHERE id = :id").param("id", otherBranch).update();
        try {
            read(customer, get(PATH + "/" + savings)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.isPrimaryForDefaultPhoneUpi").value(false));
            read(customer, get(PATH + "/" + current)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.isPrimaryForDefaultPhoneUpi").value(true))
                    .andExpect(jsonPath("$.branch.name").value("Updated Branch"));
            read(customer, get(PATH)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].isPrimaryForDefaultPhoneUpi").value(true))
                    .andExpect(jsonPath("$.items[1].isPrimaryForDefaultPhoneUpi").value(false));
        } finally {
            jdbc.sql("UPDATE branch SET name = 'Second Branch' WHERE id = :id").param("id", otherBranch).update();
        }
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"SUSPENDED", "CLOSURE_COOLING", "CLOSED"})
    void lifecycleAccountsStayReadableWithOnlyApplicableTimestamps(Status lifecycle) throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID account = storedAccount(customer, AccountType.SAVINGS, lifecycle);
        var item = body(read(customer, get(PATH + "/" + account)).andExpect(status().isOk()));
        assertThat(item.path("status").stringValue()).isEqualTo(lifecycle.name());
        assertThat(item.path("balance").decimalValue()).isZero();
        assertThat(item.path("isPrimaryForDefaultPhoneUpi").asBoolean()).isFalse();
        var timestamp = switch (lifecycle) {
            case SUSPENDED -> "suspendedUntil";
            case CLOSURE_COOLING -> "closureCoolingEndsAt";
            case CLOSED -> "closedAt";
            case ACTIVE -> throw new AssertionError("Expected a non-active lifecycle state");
        };
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("accountId", "accountNumber", "accountType",
                "status", "branch", "balance", "isPrimaryForDefaultPhoneUpi", "createdAt", "updatedAt", timestamp);
        assertThat(Instant.parse(item.path(timestamp).stringValue())).isNotNull();

        read(customer, get(PATH)).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        read(customer, get(PATH).param("status", lifecycle.name())).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].accountId").value(account.toString()));
    }

    @Test
    void appliesFiltersBeforeCountingAndPaginatesTimestampTiesByDescendingUuid() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        var history = List.of(storedAccount(customer, AccountType.SAVINGS, Status.CLOSED),
                storedAccount(customer, AccountType.SAVINGS, Status.CLOSED),
                storedAccount(customer, AccountType.SAVINGS, Status.CLOSED));
        var expected = history.stream().map(UUID::toString).sorted(java.util.Comparator.reverseOrder()).toList();
        storedAccount(customer, AccountType.CURRENT, Status.CLOSED);
        storedAccount(customer, AccountType.SAVINGS, Status.ACTIVE);
        read(customer, get(PATH).param("pageSize", "100"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(5));
        read(customer, filtered(0, 2)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(3)).andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.pageSize").value(2))
                .andExpect(jsonPath("$.items[0].accountId").value(expected.get(0)))
                .andExpect(jsonPath("$.items[1].accountId").value(expected.get(1)));
        read(customer, filtered(1, 2)).andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1)).andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].accountId").value(expected.get(2)));
        read(customer, filtered(Integer.MAX_VALUE, 2)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty()).andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.totalPages").value(2));
        read(customer, get(PATH).param("accountType", "CURRENT")).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));
        read(customer, get(PATH).param("status", "ACTIVE")).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/accounts?page=-1", "/api/v1/accounts?page=2147483648", "/api/v1/accounts?page=1&page=1",
            "/api/v1/accounts?pageSize=0", "/api/v1/accounts?pageSize=101", "/api/v1/accounts?pageSize=",
            "/api/v1/accounts?status=suspended", "/api/v1/accounts?accountType=UNKNOWN",
            "/api/v1/accounts?customerId=untrusted", "/api/v1/accounts?sort=accountNumber",
            "/api/v1/accounts/1-2-3-4-5", "/api/v1/accounts/00000000-0000-0000-0000-000000000000?status=ACTIVE"
    })
    void rejectsInvalidUnknownAndRepeatedQueryInput(String url) throws Exception {
        read(actor(UserRole.CUSTOMER), get(url)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void unknownAndForeignAccountsHaveIdenticalErrorsAndExposeNoForeignData() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var other = actor(UserRole.CUSTOMER);
        UUID account = open(owner, AccountType.SAVINGS, branch);
        var missing = body(read(other, get(PATH + "/" + UUID.randomUUID())).andExpect(status().isNotFound()));
        var foreign = body(read(other, get(PATH + "/" + account)).andExpect(status().isNotFound()));
        for (String property : List.of("code", "message", "details", "fieldErrors")) {
            assertThat(foreign.path(property)).isEqualTo(missing.path(property));
        }
        assertThat(foreign.path("code").stringValue()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(foreign.toString()).doesNotContain(account.toString(), SAVINGS_BALANCE.toPlainString());
        read(other, get(PATH)).andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void requiresAuthenticationAndRejectsCrossOriginReads() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID account = storedAccount(customer, AccountType.SAVINGS, Status.ACTIVE);
        for (String path : List.of(PATH, PATH + "/" + account)) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            read(customer, get(path).header(HttpHeaders.ORIGIN, "https://foreign.example.test"))
                    .andExpect(status().isForbidden());
            read(customer, get(path).header("Sec-Fetch-Site", "cross-site")).andExpect(status().isForbidden());
        }
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"ADMIN", "MANAGER"})
    void employeesCannotReadCustomerAccounts(UserRole role) throws Exception {
        var employee = actor(role);
        read(employee, get(PATH)).andExpect(status().isForbidden());
        read(employee, get(PATH + "/" + UUID.randomUUID())).andExpect(status().isForbidden());
    }

    @ParameterizedTest
    @ValueSource(strings = {"LOCKED", "INACTIVE"})
    void aRetainedBearerCannotReadAfterCustomerEligibilityChanges(String userStatus) throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID account = storedAccount(customer, AccountType.SAVINGS, Status.ACTIVE);
        String bearer = bearer(customer);
        jdbc.sql("UPDATE user_account SET status = :status WHERE id = :id").param("status", userStatus)
                .param("id", customer.userId()).update();
        for (String path : List.of(PATH, PATH + "/" + account)) {
            mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void readsCountsRowsAndDetailsFromOneRepeatableReadSnapshot() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID savings = open(customer, AccountType.SAVINGS, branch);
        var readOnly = transactions();
        readOnly.setReadOnly(true);
        readOnly.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var query = new AccountListQuery(null, null, 0, 20);

        try {
            UUID current = readOnly.execute(tx -> {
                assertThat(reads.list(customer.principal(), query).totalElements()).isOne();
                try (var writer = Executors.newSingleThreadExecutor()) {
                    UUID opened = writer.submit(() -> {
                        UUID id = open(customer, AccountType.CURRENT, otherBranch);
                        renameFirstBranch("Changed outside snapshot");
                        return id;
                    }).get(15, TimeUnit.SECONDS);
                    var snapshot = reads.list(customer.principal(), query);
                    assertThat(snapshot.totalElements()).isOne();
                    assertThat(snapshot.items()).singleElement()
                            .satisfies(item -> assertThat(item.accountId()).isEqualTo(savings));
                    assertThat(reads.details(customer.principal(), savings).branch().name()).isEqualTo("First Branch");
                    return opened;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                    throw new AssertionError(e);
                }
            });
            assertThat(reads.list(customer.principal(), query).totalElements()).isEqualTo(2);
            assertThat(reads.details(customer.principal(), savings).branch().name()).isEqualTo("Changed outside snapshot");
            assertThat(reads.details(customer.principal(), current).balance()).isEqualByComparingTo(CURRENT_BALANCE);
        } finally {
            renameFirstBranch("First Branch");
        }
    }

    @Test
    void reusableAuthorizationRequiresTheCorrectTransactionAndDoesNotExposeForeignAccounts() {
        var owner = actor(UserRole.CUSTOMER);
        var other = actor(UserRole.CUSTOMER);
        UUID account = storedAccount(owner, AccountType.SAVINGS, Status.ACTIVE);
        assertThatThrownBy(() -> access.lockForFinancialActivity(owner.principal(), account))
                .isInstanceOf(IllegalTransactionStateException.class);
        var readOnly = transactions();
        readOnly.setReadOnly(true);
        assertThatThrownBy(() -> readOnly.execute(tx -> access.lockForFinancialActivity(owner.principal(), account)))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> readOnly.execute(tx -> access.requireReadableAccount(owner.principal(), account)))
                .isInstanceOf(IllegalTransactionStateException.class);
        for (UUID id : List.of(account, UUID.randomUUID())) {
            assertError(() -> transactions().execute(tx -> access.lockForFinancialActivity(other.principal(), id)),
                    "ACCOUNT_NOT_FOUND");
        }
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"SUSPENDED", "CLOSURE_COOLING", "CLOSED"})
    void rejectsNonActiveOwnedAccountsForFinancialActivity(Status lifecycle) {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = storedAccount(owner, AccountType.SAVINGS, lifecycle);
        if (lifecycle == Status.SUSPENDED || lifecycle == Status.CLOSURE_COOLING) {
            jdbc.sql("""
                    UPDATE account SET
                        suspended_until = CASE WHEN status = 'SUSPENDED' THEN clock_timestamp() + interval '1 day' END,
                        closure_cooling_ends_at = CASE WHEN status = 'CLOSURE_COOLING' THEN clock_timestamp() + interval '1 day' END
                    WHERE id = :id
                    """).param("id", account).update();
        }
        assertError(() -> transactions().execute(tx -> access.lockForFinancialActivity(owner.principal(), account)),
                "ACCOUNT_NOT_ACTIVE");
    }

    @Test
    void locksTheAuthorizedActiveAccountUntilTheCallerTransactionEnds() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = open(owner, AccountType.SAVINGS, branch);
        try (var writer = Executors.newSingleThreadExecutor()) {
            transactions().executeWithoutResult(tx -> {
                var locked = access.lockForFinancialActivity(owner.principal(), account);
                assertThat(locked.accountId()).isEqualTo(account);
                assertThat(locked.customerId()).isEqualTo(owner.customerId());
                assertThat(locked.branchId()).isEqualTo(branch);
                assertThat(locked.balance().value()).isEqualByComparingTo(SAVINGS_BALANCE);
                assertThatThrownBy(() -> writer.submit(() -> tryLock(account)).get(10, TimeUnit.SECONDS))
                        .hasStackTraceContaining("could not obtain lock");
            });
            assertThat(writer.submit(() -> tryLock(account)).get(10, TimeUnit.SECONDS)).isEqualTo(account);
        }
    }

    private void renameFirstBranch(String name) {
        jdbc.sql("UPDATE branch SET name = :name WHERE id = :id").param("name", name).param("id", branch).update();
    }

    private MockHttpServletRequestBuilder filtered(int page, int pageSize) {
        return get(PATH).param("status", "CLOSED").param("accountType", "SAVINGS")
                .param("page", Integer.toString(page)).param("pageSize", Integer.toString(pageSize));
    }

    private UUID tryLock(UUID account) {
        return jdbc.sql("SELECT id FROM account WHERE id = :id FOR UPDATE NOWAIT")
                .param("id", account).query(UUID.class).single();
    }

    private UUID open(Fixture customer, AccountType type, UUID branchId) throws Exception {
        var payload = json.writeValueAsString(Map.of("accountType", type.name(), "branchId", branchId));
        var result = read(customer, post(PATH).contentType(MediaType.APPLICATION_JSON).content(payload)
                .header("Idempotency-Key", UUID.randomUUID().toString())).andExpect(status().isCreated());
        return UUID.fromString(body(result).path("accountId").stringValue());
    }

    private UUID storedAccount(Fixture customer, AccountType type, Status status) {
        return jdbc.sql("""
                INSERT INTO account (id, customer_id, branch_id, account_type, status, balance, created_at, updated_at,
                    suspended_until, closure_cooling_ends_at, closed_at)
                VALUES (gen_random_uuid(), :customer, :branch, :type, :status, 0, :created, :updated,
                    CASE WHEN :status = 'SUSPENDED' THEN :deadline END,
                    CASE WHEN :status = 'CLOSURE_COOLING' THEN :deadline END,
                    CASE WHEN :status = 'CLOSED' THEN :updated END)
                RETURNING id
                """).param("customer", customer.customerId()).param("branch", branch).param("type", type.name())
                .param("status", status.name()).param("created", CREATED).param("updated", CREATED.plusDays(1))
                .param("deadline", CREATED.plusDays(2)).query(UUID.class).single();
    }

    private ResultActions read(Fixture actor, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header(HttpHeaders.AUTHORIZATION, bearer(actor)));
    }

    private String bearer(Fixture fixture) {
        return "Bearer " + tokens.issueAccessToken(fixture.userId(), fixture.role()).tokenValue();
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private void assertSummary(JsonNode item, UUID account, UUID branch, AccountType type, BigDecimal balance,
                               boolean primary) {
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("accountId", "accountNumber", "accountType",
                "status", "branch", "balance", "isPrimaryForDefaultPhoneUpi");
        assertThat(item.path("accountId").stringValue()).isEqualTo(account.toString());
        assertThat(item.path("accountNumber").stringValue()).matches("[0-9]{12}");
        assertThat(item.path("accountType").stringValue()).isEqualTo(type.name());
        assertThat(item.path("status").stringValue()).isEqualTo("ACTIVE");
        assertThat(item.path("balance").decimalValue()).isEqualByComparingTo(balance);
        assertThat(item.path("isPrimaryForDefaultPhoneUpi").asBoolean()).isEqualTo(primary);
        assertThat(item.path("branch").path("branchId").stringValue()).isEqualTo(branch.toString());
    }

    private static void assertError(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApexBankException.class,
                exception -> assertThat(exception.getErrorCode()).isEqualTo(code));
    }

    private Fixture actor(UserRole role) {
        return transactions().execute(tx -> {
            String label = UUID.randomUUID().toString().substring(0, 24);
            Instant now = Instant.now();
            var account = UserAccount.create("account-read-" + label, "fixture-hash", role, now);
            entities.persist(account);
            if (role == UserRole.CUSTOMER) {
                entities.flush();
                var profile = new CustomerIdentityService.Profile("Read Fixture Customer", LocalDate.of(1990, 1, 1),
                        label + "@example.test", Long.toString(7_000_000_000L + ++phoneSuffix),
                        new CustomerIdentityService.Address("Fixture Address", null, "Indore", "Madhya Pradesh", "452001", "IN"),
                        null);
                UUID customer = customers.create(account.getId(), profile, false, false);
                reservations.reserve(customer);
                return new Fixture(account.getId(), role, customer, null);
            }
            var employee = Employee.create(account, label, "Read Fixture Staff", label + "@example.test", now);
            entities.persist(employee);
            return new Fixture(account.getId(), role, null, employee.getId());
        });
    }

    private TransactionTemplate transactions() {
        return new TransactionTemplate(manager);
    }

    private static String key() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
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
}
