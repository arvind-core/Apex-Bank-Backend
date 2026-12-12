package com.apexbank.modules.account.api.metadata;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.organization.application.branch.CreateBranch;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.account.http-enabled=true",
        "apexbank.auth.jwt.enabled=true",
        "server.forward-headers-strategy=none",
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.organization.branch-creation-retention=PT1H"
})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountMetadataIntegrationTest {
    private static final String TYPES = "/api/v1/account-types";
    private static final String ACTIVE_BRANCHES = "/api/v1/branches?status=ACTIVE";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcClient jdbc;
    @Autowired private EntityManager entities;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private CustomerIdentityService customers;
    @Autowired private TokenOperations tokens;
    @Autowired private InjectCentralFunds injectFunds;
    @Autowired private CreateBranch createBranch;
    @Autowired private JsonMapper json;

    private UUID branchA;
    private UUID branchZ;
    private int phoneSuffix;

    @DynamicPropertySource
    static void jwtKeys(DynamicPropertyRegistry registry) {
        String access = jwtKey();
        String refresh = jwtKey();
        registry.add("apexbank.auth.jwt.access-signing-key", () -> access);
        registry.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
    }

    @BeforeAll
    void createFundedBranchFixtures() {
        settings();
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        injectFunds.inject(admin.principal(), UUID.randomUUID().toString(), new BigDecimal("100.00"), "Test branch funding");
        branchZ = fundedBranch(admin, manager, "META-Z", "A Branch by Name", "20 Z Test Road");
        branchA = fundedBranch(admin, manager, "META-A", "Z Branch by Name", "10 A Test Road");
        markUnavailable(fundedBranch(admin, manager, "META-B", "Inactive Branch", "30 Test Road"), "INACTIVE");
        markUnavailable(fundedBranch(admin, manager, "META-C", "Closed Branch", "40 Test Road"), "CLOSED");
    }

    @BeforeEach
    void configureOpeningFunding() {
        settings();
    }

    @Test
    void returnsTheSupportedTypesAndIndependentAvailabilityWithoutFundingAmounts() throws Exception {
        var customer = identity(UserRole.CUSTOMER);
        var response = types(customer, true, true);
        var items = json.readTree(response.andReturn().getResponse().getContentAsString()).get("items");
        assertThat(items.get(0).propertyNames()).containsExactlyInAnyOrder("code", "name", "available");
        assertThat(items.get(1).propertyNames()).containsExactlyInAnyOrder("code", "name", "available");

        jdbc.sql("UPDATE bank_configuration SET initial_savings_account_funding = NULL WHERE id = 1").update();
        types(customer, false, true);
        jdbc.sql("""
                UPDATE bank_configuration SET initial_savings_account_funding = 20.00,
                    initial_current_account_funding = NULL WHERE id = 1
                """).update();
        types(customer, true, false);
        jdbc.sql("DELETE FROM bank_configuration WHERE id = 1").update();
        types(customer, false, false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "SUSPENDED", "CLOSURE_COOLING", "CLOSED"})
    void checksOnlyTheRequestingCustomersNonClosedAccounts(String accountStatus) throws Exception {
        var owner = identity(UserRole.CUSTOMER);
        var other = identity(UserRole.CUSTOMER);
        jdbc.sql("""
                INSERT INTO account (id, customer_id, branch_id, account_type, balance, status,
                    suspended_until, closure_cooling_ends_at, closed_at, created_at, updated_at)
                VALUES (:id, :customer, :branch, 'SAVINGS', 0, :status,
                    CASE WHEN :status = 'SUSPENDED' THEN now() + interval '1 day' END,
                    CASE WHEN :status = 'CLOSURE_COOLING' THEN now() + interval '1 day' END,
                    CASE WHEN :status = 'CLOSED' THEN now() END, now(), now())
                """).param("id", UUID.randomUUID()).param("customer", owner.customerId())
                .param("branch", branchA).param("status", accountStatus).update();

        types(owner, "CLOSED".equals(accountStatus), true);
        types(other, true, true);
    }

    @Test
    void returnsOnlyEligibleBranchesInCodeOrderAndOnlyApprovedFields() throws Exception {
        var response = request(identity(UserRole.CUSTOMER), get(ACTIVE_BRANCHES))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].branchId").value(branchA.toString()))
                .andExpect(jsonPath("$.items[1].branchId").value(branchZ.toString()))
                .andExpect(jsonPath("$.items[0].branchCode").value("META-A"))
                .andExpect(jsonPath("$.items[1].branchCode").value("META-Z"))
                .andExpect(jsonPath("$.items[0].name").value("Z Branch by Name"))
                .andExpect(jsonPath("$.items[0].address").value("10 A Test Road"))
                .andExpect(jsonPath("$.items[0].active").value(true))
                .andExpect(jsonPath("$.items[1].active").value(true))
                .andReturn();
        var items = json.readTree(response.getResponse().getContentAsString()).get("items");
        for (var item : items) {
            assertThat(item.propertyNames()).containsExactlyInAnyOrder("branchId", "branchCode", "ifsc", "name", "address", "active");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/branches", "/api/v1/branches?status=", "/api/v1/branches?status=active",
            "/api/v1/branches?status=INACTIVE", "/api/v1/branches?status=ACTIVE&status=ACTIVE",
            "/api/v1/branches?status=ACTIVE&sort=branchCode", "/api/v1/branches?state=ACTIVE",
            "/api/v1/account-types?customerId=other", "/api/v1/account-types?type=SAVINGS&type=CURRENT"
    })
    void rejectsMissingUnexpectedOrRepeatedQueryParameters(String url) throws Exception {
        request(identity(UserRole.CUSTOMER), get(url))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void anonymousRequestsRequireAuthentication() throws Exception {
        for (String path : List.of(TYPES, ACTIVE_BRANCHES)) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
        }
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"ADMIN", "MANAGER"})
    void employeeBearersAreForbidden(UserRole role) throws Exception {
        var actor = identity(role);
        for (String path : List.of(TYPES, ACTIVE_BRANCHES)) {
            request(actor, get(path)).andExpect(status().isForbidden());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"LOCKED", "INACTIVE"})
    void previouslyIssuedBearersCannotReadAfterCustomerBecomesIneligible(String accountStatus) throws Exception {
        var actor = identity(UserRole.CUSTOMER);
        String bearer = bearer(actor);
        jdbc.sql("UPDATE user_account SET status = :status WHERE id = :id")
                .param("status", accountStatus).param("id", actor.userId()).update();
        for (String path : List.of(TYPES, ACTIVE_BRANCHES)) {
            mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void rejectsCrossOriginAndUnsupportedMethodsAndAllowsDirectSameOrigin() throws Exception {
        var actor = identity(UserRole.CUSTOMER);
        for (String path : List.of(TYPES, ACTIVE_BRANCHES)) {
            request(actor, get(path).header(HttpHeaders.ORIGIN, "https://cross-origin.example.test"))
                    .andExpect(status().isForbidden());
            request(actor, get(path).header("Sec-Fetch-Site", "cross-site"))
                    .andExpect(status().isForbidden());
            request(actor, post(path)).andExpect(status().isForbidden());
            request(actor, get(path).with(http -> {
                http.setServerName("localhost");
                http.setLocalPort(8080);
                return http;
            }).header(HttpHeaders.ORIGIN, "http://localhost:8080").header("Sec-Fetch-Site", "same-origin"))
                    .andExpect(status().isOk());
        }
    }

    private ResultActions types(Fixture customer, boolean savings, boolean current) throws Exception {
        return request(customer, get(TYPES)).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].code").value("SAVINGS"))
                .andExpect(jsonPath("$.items[0].name").value("Savings Account"))
                .andExpect(jsonPath("$.items[0].available").value(savings))
                .andExpect(jsonPath("$.items[1].code").value("CURRENT"))
                .andExpect(jsonPath("$.items[1].name").value("Current Account"))
                .andExpect(jsonPath("$.items[1].available").value(current));
    }

    private ResultActions request(Fixture actor, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header(HttpHeaders.AUTHORIZATION, bearer(actor)));
    }

    private String bearer(Fixture actor) {
        return "Bearer " + tokens.issueAccessToken(actor.userId(), actor.role()).tokenValue();
    }

    private void settings() {
        jdbc.sql("""
                INSERT INTO bank_configuration
                    (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                     otp_resend_cooldown_seconds, initial_branch_funding, initial_savings_account_funding,
                     initial_current_account_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 5.00, 20.00, 40.00, now(), now())
                ON CONFLICT (id) DO UPDATE SET
                    initial_branch_funding = excluded.initial_branch_funding,
                    initial_savings_account_funding = excluded.initial_savings_account_funding,
                    initial_current_account_funding = excluded.initial_current_account_funding
                """).update();
    }

    private UUID fundedBranch(Fixture admin, Fixture manager, String code, String name, String address) {
        return createBranch.create(admin.principal(), UUID.randomUUID().toString(), code, name, address,
                manager.employeeId()).branchId();
    }

    private void markUnavailable(UUID branchId, String branchStatus) {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.sql("""
                    UPDATE branch_manager_assignment SET status = 'ENDED', ended_at = now()
                    WHERE branch_id = :branch AND status = 'ACTIVE'
                    """).param("branch", branchId).update();
            jdbc.sql("UPDATE branch SET status = :status, current_manager_id = NULL, updated_at = now() WHERE id = :branch")
                    .param("status", branchStatus).param("branch", branchId).update();
        });
    }

    private Fixture identity(UserRole role) {
        return new TransactionTemplate(transactions).execute(tx -> {
            String label = UUID.randomUUID().toString().substring(0, 24);
            Instant now = Instant.now();
            var account = UserAccount.create("meta-" + label, "test-only-hash", role, now);
            entities.persist(account);
            if (role == UserRole.CUSTOMER) {
                entities.flush();
                var profile = new CustomerIdentityService.Profile("Metadata Customer", LocalDate.of(1990, 1, 1),
                        label + "@example.test", Long.toString(7_000_000_000L + ++phoneSuffix),
                        new CustomerIdentityService.Address("Test Address", null, "Indore", "Madhya Pradesh", "452001", "IN"),
                        null);
                UUID customer = customers.create(account.getId(), profile, false, false);
                return new Fixture(account.getId(), role, customer, null);
            }
            var employee = Employee.create(account, label, "Metadata Staff", label + "@example.test", now);
            entities.persist(employee);
            return new Fixture(account.getId(), role, null, employee.getId());
        });
    }

    private static String jwtKey() {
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
}
