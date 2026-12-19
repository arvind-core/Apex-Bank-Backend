package com.apexbank.modules.organization.api.branch;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
@Import({TestcontainersConfiguration.class, BranchDecommissionHttpIntegrationTest.FixedTime.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class BranchDecommissionHttpIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-07-02T22:00:00Z");
    private static final String ADMIN = "/api/v1/admin/funding-requests";
    private static final String CENTRAL = "/api/v1/admin/ledger/central";
    @Autowired private MockMvc http;
    @Autowired private JdbcClient jdbc;
    @Autowired private EntityManager entities;
    @Autowired private TokenOperations tokens;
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
    void acceptanceIsDurableScopedAndReplaysOnlyForAnEligibleAdmin() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID source = branch(admin, manager);
        UUID destination = branch(admin, manager);
        String key = key();
        String body = body(destination, " Merge operations ");

        var accepted = submit(admin, source, key, body).andExpect(status().isAccepted())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.scheduledAt").value("2026-07-03T20:30:00Z"))
                .andExpect(jsonPath("$.sourceBranchId").value(source.toString()))
                .andExpect(jsonPath("$.destinationBranchId").value(destination.toString()))
                .andExpect(jsonPath("$.status").value("SCHEDULED")).andReturn().getResponse();
        String location = accepted.getHeader(HttpHeaders.LOCATION);
        UUID operation = UUID.fromString(location.substring(location.lastIndexOf('/') + 1));
        assertThat(location).isEqualTo(path(source) + "/" + operation);
        assertThat(submit(admin, source, key, body(destination, "Merge operations")).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).isEqualTo(accepted.getContentAsString());
        submit(admin, source, key, body(destination, "Different request")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        http.perform(get(location)).andExpect(status().isUnauthorized());
        http.perform(get(location).header(HttpHeaders.AUTHORIZATION, bearer(manager))).andExpect(status().isForbidden());
        http.perform(get(path(destination) + "/" + operation).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isNotFound());
        for (int read = 0; read < 2; read++) {
            http.perform(get(location).header(HttpHeaders.AUTHORIZATION, bearer(admin))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.attempts").value(0)).andExpect(jsonPath("$.status").value("SCHEDULED"))
                    .andExpect(jsonPath("$.actorId").doesNotExist()).andExpect(jsonPath("$.reason").doesNotExist());
        }

        assertThat(jdbc.sql("SELECT count(*) FROM branch_decommission_reservation WHERE operation_id = :id")
                .param("id", operation).query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :id AND action = 'BRANCH_DECOMMISSION_REQUESTED'")
                .param("id", operation.toString()).query(Long.class).single()).isOne();
        assertThatThrownBy(() -> jdbc.sql("UPDATE branch_decommission SET reason = 'Changed' WHERE id = :id")
                .param("id", operation).update()).isInstanceOf(DataIntegrityViolationException.class);

        String stale = bearer(admin);
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", admin.accountId()).update();
        http.perform(post(path(source)).header(HttpHeaders.AUTHORIZATION, stale).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isUnauthorized());
        http.perform(get(location).header(HttpHeaders.AUTHORIZATION, stale)).andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsInvalidInputAndWaitsForAnExplicitFundingDecision() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID source = branch(admin, manager);
        UUID destination = branch(admin, manager);
        submit(manager, source, key(), body(destination, "Test consolidation")).andExpect(status().isForbidden());
        submit(admin, source, key(), "{\"destinationBranchId\":\"" + destination + "\"}")
                .andExpect(status().isBadRequest());
        submit(admin, source, key(), body(destination, " ")).andExpect(status().isBadRequest());
        submit(admin, source, key(), body(destination, "x".repeat(501))).andExpect(status().isBadRequest());
        submit(admin, source, key(), body(source, "Test consolidation")).andExpect(status().isUnprocessableContent());
        submit(admin, source, key(), body(UUID.randomUUID(), "Test consolidation")).andExpect(status().isNotFound());

        var pending = funding(manager, source).andExpect(status().isCreated()).andReturn().getResponse();
        String requestId = json.readTree(pending.getContentAsString()).path("requestId").stringValue();
        submit(admin, source, key(), body(destination, "Test consolidation")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BRANCH_FUNDING_PENDING"));
        http.perform(post(ADMIN + "/" + requestId + "/decision").header(HttpHeaders.AUTHORIZATION, bearer(admin))
                .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"REJECT\",\"reason\":\"Review complete\"}")).andExpect(status().isOk());
        submit(admin, source, key(), body(destination, "Test consolidation")).andExpect(status().isAccepted());
        funding(manager, source).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BRANCH_DECOMMISSION_CONFLICT"));
        funding(manager, destination).andExpect(status().isCreated());
    }

    @Test
    void rejectsAnIneligibleDestinationAndAnInactiveBranch() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID source = branch(admin, identity(UserRole.MANAGER));
        UUID destination = branch(admin, manager);
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", manager.accountId()).update();
        submit(admin, source, key(), body(destination, "Consolidation")).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("MANAGER_NOT_ELIGIBLE"));
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.sql("""
                    UPDATE branch_manager_assignment SET status = 'ENDED', ended_at = assigned_at
                    WHERE branch_id = :branch AND status = 'ACTIVE'
                    """).param("branch", destination).update();
            jdbc.sql("UPDATE branch SET status = 'INACTIVE', current_manager_id = NULL WHERE id = :branch")
                    .param("branch", destination).update();
        });
        submit(admin, source, key(), body(destination, "Consolidation")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BRANCH_NOT_ACTIVE"));
    }

    @Test
    void concurrentReverseMovesCanOnlyReserveThePairOnce() throws Exception {
        var firstAdmin = identity(UserRole.ADMIN);
        var secondAdmin = identity(UserRole.ADMIN);
        UUID source = branch(firstAdmin, identity(UserRole.MANAGER));
        UUID destination = branch(secondAdmin, identity(UserRole.MANAGER));
        assertThat(concurrently(
                () -> httpStatus(submit(firstAdmin, source, key(), body(destination, "First request"))),
                () -> httpStatus(submit(secondAdmin, destination, key(), body(source, "Reverse request")))))
                .containsExactlyInAnyOrder(202, 409);
    }

    @Test
    void fundingAndConsolidationCannotBothClaimTheSource() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID source = branch(admin, manager);
        UUID destination = branch(admin, identity(UserRole.MANAGER));
        var result = concurrently(() -> httpStatus(submit(admin, source, key(), body(destination, "Consolidation"))),
                () -> httpStatus(funding(manager, source)));
        assertThat(result).isIn(List.of(202, 409), List.of(409, 201));
    }

    private ResultActions funding(Identity manager, UUID branch) throws Exception {
        return http.perform(post("/api/v1/manager/branches/" + branch + "/funding-requests")
                .header(HttpHeaders.AUTHORIZATION, bearer(manager)).header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON).content("{\"requestedAmount\":30.00}"));
    }

    private ResultActions submit(Identity admin, UUID source, String key, String body) throws Exception {
        return http.perform(post(path(source)).header(HttpHeaders.AUTHORIZATION, bearer(admin))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String path(UUID branch) {
        return "/api/v1/admin/branches/" + branch + "/decommission";
    }

    private static String body(UUID destination, String reason) {
        return "{\"destinationBranchId\":\"%s\",\"reason\":\"%s\"}".formatted(destination, reason);
    }
    private UUID branch(Identity admin, Identity manager) throws Exception {
        inject(admin, "25.01").andExpect(status().isCreated());
        var response = openBranch(admin, manager).andExpect(status().isCreated()).andReturn().getResponse();
        return UUID.fromString(json.readTree(response.getContentAsString()).path("branchId").stringValue());
    }

    private ResultActions openBranch(Identity admin, Identity manager) throws Exception {
        return http.perform(post("/api/v1/admin/branches").header(HttpHeaders.AUTHORIZATION, bearer(admin))
                .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON).content("""
                        {"branchCode":"BR-%s","name":"Test Branch","location":{"address":"10 Test Road"},"managerId":"%s"}
                        """.formatted(key().substring(0, 12).toUpperCase(java.util.Locale.ROOT), manager.employeeId())));
    }

    private ResultActions inject(Identity admin, String amount) throws Exception {
        return http.perform(post(CENTRAL + "/injections").header(HttpHeaders.AUTHORIZATION, bearer(admin))
                .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":" + amount + ",\"reason\":\"Test central capacity\"}"));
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
        @Bean @Primary Clock decommissionTestClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}
