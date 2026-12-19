package com.apexbank.modules.organization.api.funding;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.idempotency.application.cleanup.IdempotencyRetentionCleanup;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none",
        "apexbank.organization.http-enabled=true", "apexbank.finance.central-ledger.http-enabled=true",
        "apexbank.organization.branch-creation-retention=PT3H",
        "apexbank.finance.central-ledger.injection-retention=PT3H"
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, BranchFundingHttpIntegrationTest.FixedTime.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class BranchFundingHttpIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-07-02T22:00:00Z");
    private static final String ADMIN = "/api/v1/admin/funding-requests";
    private static final String CENTRAL = "/api/v1/admin/ledger/central";
    private static final String POLICY = "/api/v1/admin/configuration/settings/branchFundingPolicy";
    private static final String REQUEST = """
            {"requestedAmount":30.00,"reason":" Additional branch capacity "}
            """;

    @Autowired private MockMvc http;
    @Autowired private JdbcClient jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private EntityManager entities;
    @Autowired private TokenOperations tokens;
    @Autowired private IdempotencyRetentionCleanup cleanup;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JsonMapper json;

    @DynamicPropertySource
    static void configureJwt(DynamicPropertyRegistry registry) {
        String access = testKey();
        String refresh = testKey();
        registry.add("apexbank.auth.jwt.access-signing-key", () -> access);
        registry.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
    }

    @BeforeEach
    void seedConfiguration() {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                        otp_consumption_seconds, otp_resend_cooldown_seconds, initial_branch_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 25.01, now(), now()) ON CONFLICT (id) DO NOTHING
                """).update();
    }

    @Test
    void scopesEveryReadAndReplayToTheCurrentBranchAssignment() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        var replacement = identity(UserRole.MANAGER);
        var customer = identity(UserRole.CUSTOMER);
        UUID branch = branch(admin, manager);
        UUID otherBranch = branch(admin, manager);
        String key = key();
        UUID request = created(manager, branch, key, REQUEST);
        created(manager, otherBranch, key(), REQUEST);

        http.perform(get(managerPath(branch)).header(HttpHeaders.AUTHORIZATION, bearer(manager))
                .param("from", "2026-07-03").param("to", "2026-07-03"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        http.perform(get(managerPath(branch)).header(HttpHeaders.AUTHORIZATION, bearer(manager)).param("to", "2026-07-02"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        http.perform(get(managerPath(otherBranch) + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(manager)))
                .andExpect(status().isNotFound());
        http.perform(get(ADMIN).header(HttpHeaders.AUTHORIZATION, bearer(admin)).param("branchId", branch.toString())
                .param("status", "PENDING").param("sort", "createdAt,asc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].requestingManagerId").value(manager.employeeId().toString()));

        http.perform(get(ADMIN + "/" + request)).andExpect(status().isUnauthorized());
        http.perform(get(ADMIN + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(manager)))
                .andExpect(status().isForbidden());
        http.perform(get(ADMIN).header(HttpHeaders.AUTHORIZATION, bearer(customer))).andExpect(status().isForbidden());
        create(customer, branch, key(), REQUEST).andExpect(status().isForbidden());
        create(admin, branch, key(), REQUEST).andExpect(status().isForbidden());
        create(replacement, branch, key(), REQUEST).andExpect(status().isForbidden());
        create(manager, UUID.randomUUID(), key(), REQUEST).andExpect(status().isForbidden());
        http.perform(post("/api/v1/admin/branches/" + branch + "/manager")
                .header(HttpHeaders.AUTHORIZATION, bearer(admin)).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"managerId":"%s","reason":"Manager replacement"}
                        """.formatted(replacement.employeeId()))).andExpect(status().isOk());

        create(manager, branch, key, REQUEST).andExpect(status().isForbidden());
        http.perform(get(managerPath(branch) + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(manager)))
                .andExpect(status().isForbidden());
        http.perform(get(managerPath(branch) + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(replacement)))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.requestingManagerId").doesNotExist());
        create(replacement, branch, key(), REQUEST).andExpect(status().isConflict());
        http.perform(get(ADMIN + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.requestingManagerId").value(manager.employeeId().toString()));
    }

    @Test
    void replaysCanonicalInputsAndKeepsPendingHistoryAfterCleanup() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID branch = branch(admin, manager);
        String key = key();
        UUID request = created(manager, branch, key, REQUEST);
        assertThat(created(manager, branch, key, """
                {"requestedAmount":30,"reason":"Additional branch capacity"}
                """)).isEqualTo(request);
        create(manager, branch, key, "{\"requestedAmount\":31}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        create(manager, branch, key(), REQUEST).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BRANCH_FUNDING_PENDING"));

        new TransactionTemplate(transactions).executeWithoutResult(tx -> cleanup.deleteExpiredBatch(NOW.plus(150, ChronoUnit.DAYS), 100));
        assertThat(jdbc.sql("SELECT id FROM idempotency_record WHERE result_reference = :id")
                .param("id", request).query(UUID.class).optional()).isEmpty();
        http.perform(get(ADMIN + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.reason").value("Additional branch capacity"));
        create(manager, branch, key, REQUEST).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM branch_funding_request WHERE id = :id").param("id", request).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE branch_funding_request SET requested_amount = requested_amount + 1 WHERE id = :id
                """).param("id", request).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void usesVersionedFundingLimitsWithoutChangingOutstandingAmount() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID waiting = branch(admin, manager);
        UUID another = branch(admin, manager);
        UUID request = created(manager, waiting, key(), REQUEST);
        long before = jdbc.sql("SELECT request_policy_version FROM branch_funding_request WHERE id = :id")
                .param("id", request).query(Long.class).single();
        try {
            changePolicy(admin, "0.25", "9.99").andExpect(status().isOk());
            create(manager, another, key(), "{\"requestedAmount\":0.24}").andExpect(status().isUnprocessableContent());
            create(manager, another, key(), "{\"requestedAmount\":10}").andExpect(status().isUnprocessableContent());
            create(manager, another, key(), "{\"requestedAmount\":9.99}").andExpect(status().isCreated());
            changePolicy(admin, "1.00", "0.99").andExpect(status().isUnprocessableContent());
            http.perform(get(ADMIN + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.requestedAmount").value(30))
                    .andExpect(jsonPath("$.requestPolicyVersion").value(before));
        } finally {
            changePolicy(admin, "0.01", "10000000.00").andExpect(status().isOk());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "0.001", "100000000000000000.00", "\"1\""})
    void rejectsInvalidRupees(String amount) throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        create(manager, branch(admin, manager), key(), "{\"requestedAmount\":" + amount + "}")
                .andExpect(status().isBadRequest());
    }

    @Test
    void simultaneousSubmissionsAndDirectSqlAllowOnlyOnePendingRequest() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID branch = branch(admin, manager);
        var results = concurrently(() -> httpStatus(create(manager, branch, key(), REQUEST)),
                () -> httpStatus(create(manager, branch, key(), REQUEST)));
        assertThat(results).containsExactlyInAnyOrder(201, 409);
        assertThat(jdbc.sql("SELECT count(*) FROM branch_funding_request WHERE branch_id = :branch")
                .param("branch", branch).query(Long.class).single()).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO branch_funding_request
                    (id, branch_id, manager_id, assignment_id, create_key_digest, request_policy_version,
                     requested_amount, status, created_at)
                SELECT gen_random_uuid(), branch_id, manager_id, assignment_id, repeat('a', 64), request_policy_version,
                       requested_amount, 'PENDING', created_at
                FROM branch_funding_request WHERE branch_id = :branch
                """).param("branch", branch).update()).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uk_branch_funding_pending");
    }

    @Test
    void upgradesPopulatedConfigurationAndPreservesEarlierPolicyHistory() {
        String schema = "funding_" + UUID.randomUUID().toString().replace("-", "");
        var migrations = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            migrations.target("69").load().migrate();
            jdbc.sql("INSERT INTO " + schema + ".bank_configuration " + """
                    (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                     otp_resend_cooldown_seconds, initial_branch_funding, created_at, updated_at)
                    VALUES (1, 6, 300, 5, 120, 30, 123.45, now(), now())
                    """).update();
            String history = "SELECT to_jsonb(h)::text FROM " + schema + ".configuration_history h"
                    + " WHERE setting_key IN ('branchTransferValidityPolicy','loanValidityPolicy','trustScorePolicy') ORDER BY version";
            List<String> prior = jdbc.sql(history).query(String.class).list();
            var upgraded = migrations.target("70").load();
            assertThat(upgraded.migrate().migrationsExecuted).isOne();
            upgraded.validate();
            assertThat(jdbc.sql(history).query(String.class).list()).isEqualTo(prior);
            assertThat(jdbc.sql("SELECT initial_branch_funding = 123.45 AND "
                    + "(branch_funding_policy->>'minimum')::numeric = 0.01 AND "
                    + "(branch_funding_policy->>'maximum')::numeric = 10000000 FROM " + schema + ".bank_configuration")
                    .query(Boolean.class).single()).isTrue();
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private ResultActions changePolicy(Identity admin, String minimum, String maximum) throws Exception {
        long version = json.readTree(http.perform(get(POLICY).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("version").asLong();
        return http.perform(patch(POLICY).header(HttpHeaders.AUTHORIZATION, bearer(admin)).header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"value":{"minimum":%s,"maximum":%s},"expectedVersion":%d,"reason":"Test funding limits"}
                        """.formatted(minimum, maximum, version)));
    }

    private UUID branch(Identity admin, Identity manager) throws Exception {
        inject(admin, "25.01").andExpect(status().isCreated());
        var response = http.perform(post("/api/v1/admin/branches").header(HttpHeaders.AUTHORIZATION, bearer(admin))
                .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON).content("""
                        {"branchCode":"BR-%s","name":"Test Branch","location":{"address":"10 Test Road"},"managerId":"%s"}
                        """.formatted(key().substring(0, 12).toUpperCase(java.util.Locale.ROOT), manager.employeeId())))
                .andExpect(status().isCreated()).andReturn().getResponse();
        return UUID.fromString(json.readTree(response.getContentAsString()).path("branchId").stringValue());
    }

    private ResultActions inject(Identity admin, String amount) throws Exception {
        return http.perform(post(CENTRAL + "/injections").header(HttpHeaders.AUTHORIZATION, bearer(admin))
                .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":" + amount + ",\"reason\":\"Test central capacity\"}"));
    }

    private UUID created(Identity manager, UUID branch, String key, String body) throws Exception {
        var response = create(manager, branch, key, body).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING")).andReturn().getResponse();
        return UUID.fromString(json.readTree(response.getContentAsString()).path("requestId").stringValue());
    }

    private ResultActions create(Identity actor, UUID branch, String key, String body) throws Exception {
        return http.perform(post(managerPath(branch)).header(HttpHeaders.AUTHORIZATION, bearer(actor))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private Identity identity(UserRole role) {
        return new TransactionTemplate(transactions).execute(tx -> {
            String label = UUID.randomUUID().toString().substring(0, 24);
            var account = UserAccount.create("test-" + label, "test-only-hash", role, NOW);
            entities.persist(account);
            if (role == UserRole.CUSTOMER) {
                return new Identity(account.getId(), null, role);
            }
            var employee = Employee.create(account, label, "Test Employee", label + "@example.test", NOW);
            entities.persist(employee);
            return new Identity(account.getId(), employee.getId(), role);
        });
    }

    private String bearer(Identity identity) {
        return "Bearer " + tokens.issueAccessToken(identity.accountId(), identity.role()).tokenValue();
    }

    private static String managerPath(UUID branch) {
        return "/api/v1/manager/branches/" + branch + "/funding-requests";
    }

    private static int httpStatus(ResultActions response) {
        return response.andReturn().getResponse().getStatus();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String testKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static <T> List<T> concurrently(Callable<T> first, Callable<T> second) throws Exception {
        var barrier = new CyclicBarrier(3);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return first.call(); });
            var b = executor.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return second.call(); });
            barrier.await(10, TimeUnit.SECONDS);
            return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        }
    }

    private record Identity(UUID accountId, UUID employeeId, UserRole role) {}

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedTime {
        @Bean @Primary Clock fundingTestClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}
