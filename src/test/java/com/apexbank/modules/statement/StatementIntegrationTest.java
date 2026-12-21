package com.apexbank.modules.statement;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.opening.OpenCustomerAccount;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.organization.application.branch.CreateBranch;
import com.apexbank.modules.upi.application.initialization.DefaultUpiReservationService;
import com.apexbank.modules.statement.domain.StatementRequest.Failure;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore.SendOutcome;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
    "apexbank.auth.jwt.enabled=true",
    "apexbank.account.http-enabled=true",
    "apexbank.statement.http-enabled=true",
    "apexbank.account.opening-retention=PT1H",
    "apexbank.finance.central-ledger.injection-retention=PT1H",
    "apexbank.organization.branch-creation-retention=PT1H",
    "apexbank.upi.bank-suffix=statements.test"
})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StatementIntegrationTest {
    private static final String ROOT = "/api/v1/statements";
    private static final Instant NOW = Instant.parse("2026-07-14T10:00:00Z");
    private static final Instant SLOT = Instant.parse("2026-07-14T18:30:00Z");

    @Autowired private MockMvc http;
    @Autowired private JdbcClient jdbc;
    @Autowired private JsonMapper json;
    @Autowired private EntityManager entities;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private TokenOperations tokens;
    @Autowired private StatementWorkStore work;
    @Autowired private CustomerIdentityService customers;
    @Autowired private DefaultUpiReservationService upis;
    @Autowired private OpenCustomerAccount opening;
    @Autowired private CreateBranch branches;
    @Autowired private InjectCentralFunds funding;
    @TestBean(name = "clock", methodName = "statementClock", enforceOverride = true) private Clock clock;
    private UUID branch;
    private Actor admin;
    private Actor manager;
    private int phone;

    static MutableClock statementClock() {
        return new MutableClock();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        String access = signingKey();
        String refresh = signingKey();
        properties.add("apexbank.auth.jwt.access-signing-key", () -> access);
        properties.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
    }

    @BeforeAll
    void bank() {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, initial_branch_funding,
                    initial_savings_account_funding, initial_current_account_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 5.00, 25.00, 25.00, now(), now())
                ON CONFLICT (id) DO UPDATE SET initial_branch_funding = 5.00,
                    initial_savings_account_funding = 25.00, initial_current_account_funding = 25.00
                """).update();
        admin = actor(UserRole.ADMIN);
        manager = actor(UserRole.MANAGER);
        funding.inject(admin, key(), new BigDecimal("5000.00"), "Statement test funding");
        UUID employee = jdbc.sql("SELECT id FROM employee WHERE user_account_id = :user")
                .param("user", manager.userId()).query(UUID.class).single();
        branch = branches.create(admin, key(), "STMT", "Statements test", "Test branch address", employee).branchId();
    }

    @BeforeEach
    void now() {
        at(NOW);
        jdbc.sql("DELETE FROM statement_request").update();
        jdbc.sql("UPDATE bank_configuration SET statement_generation_hour_ist = 0, statement_request_retention_days = 7").update();
    }

    @Test
    void scopesMetadataEnforcesActivationMatchersAndValidatesCriteria() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var foreign = actor(UserRole.CUSTOMER);
        UUID account = open(owner, AccountType.SAVINGS);
        UUID unrelated = open(foreign, AccountType.SAVINGS);
        http.perform(get(ROOT)).andExpect(status().isUnauthorized());
        authorized(admin, get(ROOT)).andExpect(status().isForbidden());
        authorized(manager, get(ROOT)).andExpect(status().isForbidden());
        authorized(owner, delete(ROOT)).andExpect(status().isForbidden());
        authorized(owner, get(ROOT + "/" + key() + "/file")).andExpect(status().isForbidden());
        authorized(owner, post(ROOT + "/" + key() + "/resend")).andExpect(status().isForbidden());
        authorized(owner, postRequest(key(), payload(account, unrelated))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("STATEMENT_ACCOUNT_NOT_ALLOWED"));
        authorized(owner, postRequest(key(), payload(unrelated))).andExpect(status().isForbidden());
        authorized(owner, postRequest(key(), payload(account, account))).andExpect(status().isBadRequest());
        authorized(owner, postRequest(key(), payload(account).replace("\"CSV\"", "\"XLS\""))).andExpect(status().isBadRequest());
        authorized(owner, postRequest(key(), payload(account).replace("2026-07-15", "2026-07-16"))).andExpect(status().isBadRequest());
        authorized(owner, postRequest(key(), payload(account).replace("2026-07-15", "2026-07-14"))).andExpect(status().isBadRequest());
        authorized(owner, postRequest(key(), payload(account).replace("{", "{\"customerId\":\"foreign\",")))
                .andExpect(status().isBadRequest());
        authorized(owner, postRequest(key(), payload(account).replace("{", "{\"direction\":null,")))
                .andExpect(status().isBadRequest());
        authorized(owner, post(ROOT).contentType(MediaType.APPLICATION_JSON).content(payload(account))).andExpect(status().isBadRequest());

        UUID request = requestId(authorized(owner, postRequest(key(), payload(account))).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("REQUESTED")).andReturn());
        authorized(foreign, get(ROOT + "/" + request)).andExpect(status().isNotFound());
        authorized(foreign, get(ROOT)).andExpect(jsonPath("$.totalElements").value(0));
        authorized(owner, get(ROOT + "/" + request)).andExpect(status().isOk())
                .andExpect(jsonPath("$.statementRequestId").value(request.toString()))
                .andExpect(jsonPath("$.r2ObjectKey").doesNotExist()).andExpect(jsonPath("$.email").doesNotExist());
        authorized(owner, get(ROOT).param("from", NOW.toString()).param("format", "CSV")
                .param("sort", "requestedAt,asc")).andExpect(jsonPath("$.totalElements").value(1));
        authorized(owner, get(ROOT).param("until", NOW.toString())).andExpect(jsonPath("$.totalElements").value(0));
        authorized(owner, get(ROOT).param("page", "1001")).andExpect(status().isBadRequest());
        authorized(owner, get(ROOT).param("sort", "status")).andExpect(status().isBadRequest());
        authorized(owner, get(ROOT).param("status", "READY", "FAILED")).andExpect(status().isBadRequest());
    }

    @Test
    void normalizesConcurrentKeysBeforePendingAndRollsBackRejectedKey() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID savings = open(owner, AccountType.SAVINGS);
        UUID current = open(owner, AccountType.CURRENT);
        String key = key();
        var same = race(
                () -> authorized(owner, postRequest(key, payload(savings, current))).andReturn(),
                () -> authorized(owner, postRequest(key, payload(current, savings).replace("{", "{\"direction\":\"ALL\","))).andReturn());
        assertThat(same).allMatch(result -> result.getResponse().getStatus() == 202);
        assertThat(same.getFirst().getResponse().getContentAsString()).isEqualTo(same.getLast().getResponse().getContentAsString());
        authorized(owner, postRequest(key, payload(savings))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        String pendingKey = key();
        authorized(owner, postRequest(pendingKey, payload(savings))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATEMENT_ALREADY_PENDING"));
        uuidState(requestId(same.getFirst()), "FAILED");
        assertThat(requestId(authorized(owner, postRequest(key, payload(savings, current))).andExpect(status().isAccepted()).andReturn()))
                .isEqualTo(requestId(same.getFirst()));
        authorized(owner, postRequest(pendingKey, payload(current))).andExpect(status().isAccepted());

        var another = actor(UserRole.CUSTOMER);
        UUID account = open(another, AccountType.SAVINGS);
        var different = race(() -> authorized(another, postRequest(key(), payload(account))).andReturn(),
                () -> authorized(another, postRequest(key(), payload(account))).andReturn());
        assertThat(different.stream().map(response -> response.getResponse().getStatus())).containsExactlyInAnyOrder(202, 409);
    }

    @Test
    void readyAndCreateSerializeWithoutGapAndCooldownUsesTheExactExpiry() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = open(owner, AccountType.SAVINGS);
        String originalKey = key();
        UUID request = submit(owner, originalKey, account);
        assertThat(work.claimGeneration()).isEmpty();
        at(SLOT);
        var lease = work.claimGeneration().orElseThrow();
        assertThat(lease.id()).isEqualTo(request);
        assertThat(work.startInitialSend(lease)).isEmpty();
        var artifact = work.startUpload(lease).orElseThrow();
        assertThat(work.confirmUpload(lease, artifact.id(), 300)).isTrue();
        assertThat(work.startInitialSend(lease)).isPresent();
        var status = race(() -> work.finishInitialSend(lease, SendOutcome.ACCEPTED) ? 1 : 0,
                () -> authorized(owner, postRequest(key(), payload(account))).andReturn().getResponse().getStatus());
        assertThat(status.getFirst()).isOne();
        assertThat(status.getLast()).isIn(409, 429);
        Instant expires = SLOT.plusSeconds(86_400);
        authorized(owner, get(ROOT + "/" + request)).andExpect(jsonPath("$.readyAt").value(SLOT.toString()))
                .andExpect(jsonPath("$.expiresAt").value(expires.toString()));
        authorized(owner, postRequest(originalKey, payload(account))).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("REQUESTED"));

        UUID customer = customerId(owner);
        UUID resend = UUID.randomUUID();
        tryResend(customer, request, resend);
        assertThat(tryResend(customer, request, UUID.randomUUID())).isEqualTo(resend);
        var send = work.claimResend().orElseThrow();
        assertThat(send.artifact().id()).isEqualTo(artifact.id());
        assertThat(work.resendDestination(send.lease())).isPresent();
        assertThat(work.finishResend(send.lease(), SendOutcome.RETRYABLE_REJECTION)).isTrue();
        assertThat(work.claimResend()).isEmpty();
        at(SLOT.plusSeconds(30));
        var retry = work.claimResend().orElseThrow();
        assertThat(work.finishResend(retry.lease(), SendOutcome.ACCEPTED)).isTrue();
        assertThat(tryResend(customer, request, resend)).isEqualTo(resend);
        assertThat(work.claimResend()).isEmpty();

        at(expires.minusNanos(1_000));
        authorized(owner, postRequest(key(), payload(account))).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.details.retryAfterSeconds").value(1))
                .andExpect(jsonPath("$.details.nextAllowedAt").value(expires.toString()));
        assertThat(work.availableArtifact(customer, request)).isPresent();
        at(expires);
        assertThat(work.availableArtifact(customer, request)).isEmpty();
        authorized(owner, postRequest(key(), payload(account))).andExpect(status().isAccepted());
        var deletion = work.claimObjectCleanup().orElseThrow();
        assertThat(deletion.id()).isEqualTo(artifact.id());
        assertThat(work.confirmObjectDeleted(deletion)).isTrue();
        assertThat(work.purgeMetadata()).isZero();
        at(SLOT.plusSeconds(7 * 86_400));
        assertThat(work.purgeMetadata()).isOne();
        authorized(owner, get(ROOT + "/" + request)).andExpect(status().isNotFound());
    }

    @Test
    void staleUploadAndAmbiguousSendAreRecoveredWithoutRepeatingTheSend() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = open(owner, AccountType.SAVINGS);
        UUID request = submit(owner, key(), account);
        at(SLOT);
        var first = work.claimGeneration().orElseThrow();
        var abandoned = work.startUpload(first).orElseThrow();
        at(first.until());
        var replacement = work.claimGeneration().orElseThrow();
        assertThat(replacement.id()).isEqualTo(first.id());
        assertThat(work.confirmUpload(first, abandoned.id(), 50)).isFalse();
        assertThat(work.claimObjectCleanup()).isEmpty();
        var current = work.startUpload(replacement).orElseThrow();
        assertThat(work.confirmUpload(replacement, current.id(), 100)).isTrue();
        assertThat(work.startInitialSend(replacement)).isPresent();
        at(replacement.until());
        assertThat(work.finishInitialSend(replacement, SendOutcome.ACCEPTED)).isFalse();
        assertThat(work.claimGeneration()).isEmpty();
        assertThat(work.expireGeneration()).isOne();
        assertThat(jdbc.sql("SELECT email_state FROM statement_request WHERE id = :id").param("id", request)
                .query(String.class).single()).isEqualTo("AMBIGUOUS");
        authorized(owner, get(ROOT + "/" + request)).andExpect(jsonPath("$.failureCode").value("STATEMENT_GENERATION_FAILED"));
        assertThat(work.claimGeneration()).isEmpty();
        authorized(owner, postRequest(key(), payload(account))).andExpect(status().isAccepted());
        var cleanups = List.of(work.claimObjectCleanup().orElseThrow(), work.claimObjectCleanup().orElseThrow());
        assertThat(cleanups).extracting(StatementWorkStore.Cleanup::id).containsExactlyInAnyOrder(abandoned.id(), current.id());
        at(SLOT.plusSeconds(8 * 86_400));
        assertThat(work.purgeMetadata()).isZero();
        assertThat(work.confirmObjectDeleted(cleanups.getFirst())).isFalse();
        assertThat(work.expireGeneration()).isOne();
        for (int index = 0; index < 2; index++) {
            assertThat(work.confirmObjectDeleted(work.claimObjectCleanup().orElseThrow())).isTrue();
        }
        assertThat(work.purgeMetadata()).isOne();
    }

    @Test
    void preservesPolicySnapshotAndRejectsRotatedDestinationOrOversizedFile() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = open(owner, AccountType.SAVINGS);
        UUID request = submit(owner, key(), account);
        jdbc.sql("UPDATE bank_configuration SET statement_generation_hour_ist = 5, statement_request_retention_days = 2").update();
        assertThat(jdbc.sql("SELECT retention_days FROM statement_request WHERE id = :id")
                .param("id", request).query(Integer.class).single()).isEqualTo(7);
        at(SLOT);
        var lease = work.claimGeneration().orElseThrow();
        var artifact = work.startUpload(lease).orElseThrow();
        assertThat(work.confirmUpload(lease, artifact.id(), 300)).isTrue();
        jdbc.sql("UPDATE customer SET email = 'changed@statements.test' WHERE id = :id").param("id", customerId(owner)).update();
        assertThat(work.startInitialSend(lease)).isEmpty();
        assertThat(work.finishInitialSend(lease, SendOutcome.ACCEPTED)).isFalse();
        var subsequent = submit(owner, key(), account);
        assertThat(jdbc.sql("SELECT generation_hour_ist FROM statement_request WHERE id = :id")
                .param("id", subsequent).query(Integer.class).single()).isEqualTo(5);
        at(SLOT.plusSeconds(5 * 3600));
        var next = work.claimGeneration().orElseThrow();
        assertThat(work.finishGenerationFailure(next, Failure.STATEMENT_LIMIT_EXCEEDED, false)).isTrue();
        authorized(owner, get(ROOT + "/" + subsequent)).andExpect(jsonPath("$.failureCode").value("STATEMENT_LIMIT_EXCEEDED"));
    }

    private UUID tryResend(UUID customer, UUID request, UUID id) {
        return new TransactionTemplate(transactions).execute(tx -> work.enqueueResend(customer, request, id).orElseThrow());
    }

    private UUID submit(Actor owner, String key, UUID account) throws Exception {
        return requestId(authorized(owner, postRequest(key, payload(account))).andExpect(status().isAccepted()).andReturn());
    }

    private UUID customerId(Actor owner) {
        return jdbc.sql("SELECT id FROM customer WHERE user_account_id = :user")
                .param("user", owner.userId()).query(UUID.class).single();
    }

    private void at(Instant value) {
        ((MutableClock) clock).now = value;
    }

    private void uuidState(UUID request, String state) {
        jdbc.sql("""
                UPDATE statement_request SET status = :state, terminal_at = scheduled_at,
                purge_after = scheduled_at + (retention_days * interval '24 hours'), failure_code = 'STATEMENT_GENERATION_FAILED'
                WHERE id = :id
                """).param("state", state).param("id", request).update();
    }

    private static <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        var start = new CyclicBarrier(2);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = threads.submit(() -> { start.await(10, TimeUnit.SECONDS); return first.call(); });
            var b = threads.submit(() -> { start.await(10, TimeUnit.SECONDS); return second.call(); });
            return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        }
    }

    private UUID requestId(MvcResult result) throws Exception {
        return UUID.fromString(json.readTree(result.getResponse().getContentAsByteArray()).get("statementRequestId").asString());
    }

    private static MockHttpServletRequestBuilder postRequest(String key, String payload) {
        return post(ROOT).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", key).content(payload);
    }

    private static String payload(UUID... accounts) {
        var ids = java.util.Arrays.stream(accounts).map(id -> "\"" + id + "\"").toList();
        return "{\"accountIds\":" + ids + ",\"format\":\"CSV\",\"from\":\"2026-07-14\",\"until\":\"2026-07-15\"}";
    }

    private UUID open(Actor owner, AccountType type) {
        return opening.open(owner, key(), type, branch).accountId();
    }

    private ResultActions authorized(Actor actor, MockHttpServletRequestBuilder request) throws Exception {
        var token = tokens.issueAccessToken(actor.userId(), UserRole.valueOf(actor.role())).tokenValue();
        return http.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }

    private Actor actor(UserRole role) {
        return new TransactionTemplate(transactions).execute(tx -> {
            String label = key().substring(0, 24);
            var user = UserAccount.create("statement-" + label, "fixture-hash", role, clock.instant());
            entities.persist(user);
            if (role == UserRole.CUSTOMER) {
                entities.flush();
                UUID customer = customers.create(user.getId(), new CustomerIdentityService.Profile("Synthetic Customer",
                        LocalDate.of(1998, 1, 1), label + "@statements.test", Long.toString(8_300_000_000L + ++phone),
                        new CustomerIdentityService.Address("Test address", null, "Pune", "Maharashtra", "411001", "IN"), null),
                        false, false);
                upis.reserve(customer);
            } else {
                entities.persist(Employee.create(user, label, "Synthetic Employee", label + "@statements.test", clock.instant()));
            }
            return new Actor(user.getId(), role.name());
        });
    }

    private static String signingKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private record Actor(UUID userId, String role) implements AuthenticatedIdentity {
        @Override public String getName() { return userId.toString(); }
    }

    static class MutableClock extends Clock {
        private volatile Instant now = NOW;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
