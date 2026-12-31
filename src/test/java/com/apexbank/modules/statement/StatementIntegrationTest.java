package com.apexbank.modules.statement;

import com.apexbank.shared.security.ProductionHttpFixture;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.application.opening.OpenCustomerAccount;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer;
import com.apexbank.modules.account.domain.Account.Status;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.finance.application.central.TransferFunds.Method;
import com.apexbank.modules.organization.application.branch.CreateBranch;
import com.apexbank.modules.upi.application.initialization.DefaultUpiReservationService;
import com.apexbank.modules.statement.application.GenerateStatement;
import com.apexbank.modules.statement.application.StatementWorker;
import com.apexbank.modules.statement.domain.StatementChecksum;
import com.apexbank.modules.statement.domain.StatementObject;
import com.apexbank.modules.statement.domain.StatementRequest;
import com.apexbank.modules.statement.domain.StatementRequest.Failure;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore.ReadyCache;
import com.apexbank.modules.statement.infrastructure.storage.StatementS3Fixture;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore.SendOutcome;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.time.DatabaseTime;
import com.apexbank.shared.email.AttachmentEmailSender;
import com.apexbank.shared.redis.RedisStringStore;
import com.apexbank.shared.scheduling.StatementJobRequested;
import com.apexbank.shared.scheduling.AuthenticationCleanupRequested;
import com.apexbank.shared.scheduling.StatementJobRequested.Kind;
import jakarta.mail.Multipart;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.persistence.EntityManager;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
    "apexbank.auth.jwt.enabled=true",
    "apexbank.auth.cleanup-enabled=true",
    "apexbank.account.http-enabled=true",
    "apexbank.statement.http-enabled=true",
    "apexbank.statement.generation-enabled=true",
    "apexbank.statement.delivery-enabled=true",
    "apexbank.statement.cleanup-enabled=true",
    "apexbank.account.opening-retention=PT1H",
    "apexbank.finance.central-ledger.injection-retention=PT1H",
    "apexbank.organization.branch-creation-retention=PT1H",
    "apexbank.upi.bank-suffix=statements.test"
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, StatementIntegrationTest.LocalProviders.class})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StatementIntegrationTest {
    private static final String ROOT = "/api/v1/statements";
    private static final Instant NOW = Instant.parse("2026-07-14T10:00:00Z");
    private static final Instant SLOT = Instant.parse("2026-07-14T18:30:00Z");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);

    @Container
    static final GenericContainer<?> MAIL = new GenericContainer<>("axllent/mailpit:v1.33.1").withExposedPorts(1025, 8025)
            .waitingFor(Wait.forHttp("/readyz").forPort(8025).forStatusCode(200));

    @Autowired private MockMvc http;
    @Autowired private JdbcClient jdbc;
    @Autowired private JsonMapper json;
    @Autowired private EntityManager entities;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private TokenOperations tokens;
    @Autowired private StatementWorkStore work;
    @Autowired private StatementWorker worker;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private StatementS3Fixture storage;
    @MockitoSpyBean private RedisStringStore redis;
    @Autowired private MailProbe mail;
    @Autowired private GenerateStatement generate;
    @Autowired private ExecuteAccountTransfer transfers;
    @Autowired private AccountExpiry accountExpiry;
    @MockitoSpyBean private DatabaseTime databaseTime;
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
        org.testcontainers.lifecycle.Startables.deepStart(REDIS, MAIL).join();
        String access = signingKey();
        String refresh = signingKey();
        properties.add("apexbank.auth.jwt.access-signing-key", () -> access);
        properties.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
        properties.add("spring.data.redis.host", () -> "127.0.0.1");
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        properties.add("spring.mail.host", () -> "127.0.0.1");
        properties.add("spring.mail.port", () -> MAIL.getMappedPort(1025));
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
        storage.losePutAcknowledgment = storage.failGet = storage.failDelete = storage.partial = storage.wrongBinding = false;
        storage.corruptPut = storage.wrongArtifact = false;
        storage.beforePut = (_, _) -> {};
        storage.afterGet = () -> {};
        mail.override = null;
        mail.count = 0;
        jdbc.sql("DELETE FROM statement_request").update();
        jdbc.sql("""
                UPDATE bank_configuration SET statement_generation_hour_ist = 0, statement_request_retention_days = 7,
                    authentication_cleanup_hour_ist = 0
                """).update();
    }

    private WakeFixture demandQueue() {
        return new WakeFixture(transactions, jdbc, clock, entities::flush,
                job -> tick(Kind.valueOf(job.substring("STATEMENT_".length()))),
                "STATEMENT_GENERATION", "STATEMENT_MAINTENANCE");
    }

    @Test
    void demandDispatchCoalescesOneAmAndDrainsLateBatchesResendAndRetention() throws Exception {
        jdbc.sql("UPDATE bank_configuration SET statement_generation_hour_ist=1").update();
        var owners = new java.util.ArrayList<Actor>();
        var accounts = new java.util.ArrayList<UUID>();
        for (int i = 0; i < 5; i++) {
            var owner = actor(UserRole.CUSTOMER);
            owners.add(owner);
            accounts.add(open(owner, AccountType.SAVINGS));
        }
        var requested = postedCutoff(accounts.getLast());
        at(requested);
        var slot = StatementRequest.nextSlot(requested, 1);
        mail.override = AttachmentEmailSender.Outcome.ACCEPTED;
        try (var queue = demandQueue()) {
            var first = race(() -> submitFormat(owners.get(0), accounts.get(0), StatementRequest.Format.PDF, requested),
                    () -> submitFormat(owners.get(1), accounts.get(1), StatementRequest.Format.CSV, requested)).getFirst();
            for (int i = 2; i < 5; i++) {
                submitFormat(owners.get(i), accounts.get(i), StatementRequest.Format.CSV, requested);
            }
            assertThat(queue.messages).hasSize(1);
            var wake = queue.messages.getFirst();
            assertThat(wake.due()).isEqualTo(slot);
            at(slot.minusSeconds(1));
            assertThatThrownBy(() -> queue.deliver(wake, 150_000)).isInstanceOf(IllegalStateException.class);
            at(slot.plusSeconds(119));
            assertThatThrownBy(() -> queue.deliver(wake, 5_999)).isInstanceOf(IllegalStateException.class);
            assertThat(mail.count).isZero();
            queue.drain(clock.instant());
            assertThat(mail.count).isEqualTo(5);
            queue.deliver(wake, 150_000);
            assertThat(mail.count).isEqualTo(5);
            var expires = work.readyCache(first).orElseThrow().expiresAt();
            authorized(owners.getFirst(), post(ROOT + "/" + first + "/resend")).andExpect(status().isAccepted());
            queue.drain(clock.instant());
            assertThat(mail.count).isEqualTo(6);
            at(expires);
            queue.drain(expires);
            assertThat(work.readyCache(first)).isEmpty();
            at(expires.plus(Duration.ofDays(6)));
            queue.drain(clock.instant());
            assertThat(jdbc.sql("SELECT count(*) FROM statement_request").query(Long.class).single()).isZero();
            assertThat(queue.messages).isEmpty();
        }
    }

    @Test
    void statementRetentionDrainsMoreThanSixtyFourWakeContinuations() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID account = open(customer, AccountType.SAVINGS);
        Instant requested = postedCutoff(account);
        at(requested);
        UUID seed = submitFormat(customer, account, StatementRequest.Format.CSV, requested);
        Instant purgeAt = StatementRequest.nextSlot(requested, 0).plus(Duration.ofDays(7));

        new TransactionTemplate(transactions).executeWithoutResult(_ -> {
            var backlog = jdbc.sql("""
                    INSERT INTO statement_request(id,customer_id,format,from_date,until_date,direction,requested_at,
                        cutoff_at,scheduled_at,execution_deadline,generation_hour_ist,retention_days,configuration_version,
                        destination_revision,status,due_at,terminal_at,purge_after,failure_code)
                    SELECT gen_random_uuid(),customer_id,format,from_date,until_date,direction,requested_at,
                        cutoff_at,scheduled_at,execution_deadline,generation_hour_ist,retention_days,configuration_version,
                        destination_revision,'FAILED',due_at,scheduled_at,:purge,'STATEMENT_GENERATION_FAILED'
                    FROM statement_request CROSS JOIN generate_series(1,2081) WHERE id=:seed
                    RETURNING id
                    """).param("purge", purgeAt.atOffset(ZoneOffset.UTC)).param("seed", seed).query(UUID.class).list();
            jdbc.sql("""
                    INSERT INTO statement_request_account(statement_request_id,account_id,customer_id)
                    SELECT id,:account,customer_id FROM statement_request WHERE id IN (:backlog)
                    """).param("backlog", backlog).param("account", account).update();
            jdbc.sql("DELETE FROM statement_request WHERE id=:seed").param("seed", seed).update();
        });

        try (var queue = demandQueue()) {
            at(purgeAt.minusNanos(1_000));
            assertThat(queue.repair("STATEMENT_MAINTENANCE")).isTrue();
            var first = queue.messages.getFirst();
            assertThat(first.due()).isEqualTo(purgeAt);
            assertThat(queue.drain(clock.instant(), 66)).isZero();
            at(purgeAt);
            assertThat(queue.drain(purgeAt, 66)).isEqualTo(66);
            queue.deliver(first, 150_000);
            assertThat(jdbc.sql("SELECT count(*) FROM statement_request").query(Long.class).single()).isZero();
            assertThat(mail.count).isZero();
        }
    }

    @Test
    void lostReceiptRollsBackAndOrphanCannotRunAnotherRequest() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = open(owner, AccountType.SAVINGS);
        var requested = postedCutoff(account);
        at(requested);
        try (var queue = demandQueue()) {
            queue.uncertain = true;
            var day = requested.atZone(StatementRequest.BUSINESS_ZONE).toLocalDate();
            try {
                authorized(owner, postRequest(key(), reportPayload(day, "CSV", "ALL", account)))
                        .andExpect(status().is5xxServerError());
            } catch (jakarta.servlet.ServletException failure) {
                assertThat(failure).hasRootCauseInstanceOf(IllegalStateException.class);
            }
            assertThat(jdbc.sql("SELECT count(*) FROM statement_request").query(Long.class).single()).isZero();
            assertThat(queue.messages).hasSize(1);
            var orphan = queue.messages.getFirst();
            queue.uncertain = false;
            submitFormat(owner, account, StatementRequest.Format.CSV, requested);
            at(orphan.due());
            queue.deliver(orphan, 150_000);
            assertThat(jdbc.sql("SELECT attempts FROM statement_request").query(Integer.class).single()).isZero();
            queue.drain(clock.instant());
            assertThat(mail.count).isOne();
        }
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
        authorized(owner, get(ROOT + "/" + key() + "/file")).andExpect(status().isNotFound());
        authorized(owner, post(ROOT + "/" + key() + "/resend")).andExpect(status().isNotFound());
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
        authorized(owner, get(ROOT).param("from", NOW.plusNanos(1).toString())).andExpect(jsonPath("$.totalElements").value(0));
        authorized(owner, get(ROOT).param("until", NOW.plusNanos(1).toString())).andExpect(jsonPath("$.totalElements").value(1));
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
        var claims = race(work::claimGeneration, work::claimGeneration);
        assertThat(claims.stream().flatMap(java.util.Optional::stream)).hasSize(1);
        var lease = claims.stream().flatMap(java.util.Optional::stream).findFirst().orElseThrow();
        assertThat(lease.id()).isEqualTo(request);
        assertThat(work.startInitialSend(lease)).isEmpty();
        var artifact = startTestUpload(lease, 300);
        assertThat(work.confirmUpload(lease, artifact.id())).isTrue();
        var delivery = work.claimInitialDelivery().orElseThrow();
        assertThat(work.startInitialSend(delivery)).isPresent();
        var status = race(() -> work.finishInitialSend(delivery, SendOutcome.ACCEPTED) ? 1 : 0,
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
        assertThat(work.startResendSend(send.lease())).isPresent();
        assertThat(work.finishResend(send.lease(), SendOutcome.RETRYABLE_REJECTION)).isTrue();
        assertThat(work.claimResend()).isEmpty();
        at(SLOT.plusSeconds(60));
        var retry = work.claimResend().orElseThrow();
        assertThat(work.startResendSend(retry.lease())).isPresent();
        assertThat(work.finishResend(retry.lease(), SendOutcome.ACCEPTED)).isTrue();
        assertThat(tryResend(customer, request, resend)).isEqualTo(resend);
        assertThat(work.claimResend()).isEmpty();

        at(expires.minusNanos(1_000));
        authorized(owner, postRequest(key(), payload(account))).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.details.retryAfterSeconds").value(1))
                .andExpect(jsonPath("$.details.nextAllowedAt").value(expires.toString()));
        assertThat(work.readyCache(request)).isPresent();
        at(expires);
        assertThat(work.readyCache(request)).isEmpty();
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
        var abandoned = startTestUpload(first, 50);
        at(first.until());
        var replacement = work.claimGeneration().orElseThrow();
        assertThat(replacement.id()).isEqualTo(first.id());
        assertThat(work.confirmUpload(first, abandoned.id())).isFalse();
        assertThat(work.claimObjectCleanup()).isEmpty();
        assertThat(work.retireUpload(replacement, abandoned.id())).isTrue();
        var current = startTestUpload(replacement, 100);
        assertThat(work.confirmUpload(replacement, current.id())).isTrue();
        var delivery = work.claimInitialDelivery().orElseThrow();
        assertThat(work.startInitialSend(delivery)).isPresent();
        at(delivery.until());
        assertThat(work.finishInitialSend(delivery, SendOutcome.ACCEPTED)).isFalse();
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
        authorized(owner, get(ROOT + "/" + request)).andExpect(status().isNotFound());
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
        var artifact = startTestUpload(lease, 300);
        assertThat(work.confirmUpload(lease, artifact.id())).isTrue();
        jdbc.sql("UPDATE customer SET email = 'changed@statements.test' WHERE id = :id").param("id", customerId(owner)).update();
        var delivery = work.claimInitialDelivery().orElseThrow();
        assertThat(work.startInitialSend(delivery)).isEmpty();
        assertThat(work.finishInitialSend(delivery, SendOutcome.ACCEPTED)).isFalse();
        var subsequent = submit(owner, key(), account);
        assertThat(jdbc.sql("SELECT generation_hour_ist FROM statement_request WHERE id = :id")
                .param("id", subsequent).query(Integer.class).single()).isEqualTo(5);
        at(SLOT.plusSeconds(5 * 3600));
        var next = work.claimGeneration().orElseThrow();
        assertThat(work.finishGenerationFailure(next, Failure.STATEMENT_LIMIT_EXCEEDED, false)).isTrue();
        authorized(owner, get(ROOT + "/" + subsequent)).andExpect(jsonPath("$.failureCode").value("STATEMENT_LIMIT_EXCEEDED"));
    }

    @Test
    void rendersRealEffectsWithFeesCutoffAndBothTransferLegs() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var foreign = actor(UserRole.CUSTOMER);
        UUID savings = open(owner, AccountType.SAVINGS);
        String savingsNumber = accountNumber(savings);
        jdbc.sql("SELECT setval('customer_account_number_seq', :value)")
                .param("value", Long.parseLong(savingsNumber) + 9_999).query(Long.class).single();
        UUID current = open(owner, AccountType.CURRENT);
        UUID unrelated = open(foreign, AccountType.SAVINGS);
        transferPolicy();
        var transfer = transfers.execute(owner, savings, current, Method.OWN_ACCOUNT, new BigDecimal("5.25"),
                "Sensitive synthetic remark", key());
        assertThat(transfer.status()).isEqualTo("SUCCESS");
        var postedAt = jdbc.sql("SELECT transaction_at FROM financial_transaction WHERE transaction_reference = :reference")
                .param("reference", transfer.transactionReference()).query(OffsetDateTime.class).single().toInstant();
        at(postedAt);
        var businessDate = postedAt.atZone(StatementRequest.BUSINESS_ZONE).toLocalDate();
        String payload = reportPayload(businessDate, "CSV", "ALL", savings, current);
        UUID request = requestId(authorized(owner, postRequest(key(), payload)).andExpect(status().isAccepted()).andReturn());

        var later = transfers.execute(foreign, unrelated, savings, Method.ACCOUNT_IFSC, new BigDecimal("1.00"),
                "Foreign data", key());
        assertThat(later.status()).isEqualTo("SUCCESS");
        var failed = transfers.execute(owner, savings, current, Method.OWN_ACCOUNT, new BigDecimal("40.00"), null, key());
        assertThat(failed.status()).isEqualTo("FAILED");
        Instant slot = StatementRequest.nextSlot(postedAt, 0);
        at(slot);
        var lease = work.claimGeneration().orElseThrow();
        assertThat(lease.id()).isEqualTo(request);
        Long effects = jdbc.sql("SELECT count(*) FROM transaction_account_effect").query(Long.class).single();
        String csv = new String(generate.generate(lease).orElseThrow().bytes(), StandardCharsets.UTF_8);
        assertThat(csv).contains("Apex Bank", "Cutoff filters posted event timestamps", "ACCOUNT_INITIAL_FUNDING")
                .contains("\"DEBIT\",\"6.00\",\"25.00\",\"19.00\"", "\"CREDIT\",\"5.25\",\"25.00\",\"30.25\"")
                .doesNotContain(later.transactionReference(), failed.transactionReference(), "Sensitive synthetic remark",
                        "Foreign data", accountNumber(savings), accountNumber(current), accountNumber(unrelated));
        String suffix = savingsNumber.substring(8);
        assertThat(csv).contains("A1 ****" + suffix, "A2 ****" + suffix);
        var references = csv.lines().filter(line -> line.contains(transfer.transactionReference())).toList();
        assertThat(references).hasSize(2);
        boolean savingsFirst = jdbc.sql("SELECT CAST(:savings AS uuid) < CAST(:current AS uuid)")
                .param("savings", savings).param("current", current).query(Boolean.class).single();
        assertThat(references.getFirst()).contains(savingsFirst ? "\"DEBIT\"" : "\"CREDIT\"");
        assertThat(jdbc.sql("SELECT count(*) FROM transaction_account_effect").query(Long.class).single()).isEqualTo(effects);
        assertThat(work.finishGenerationFailure(lease, Failure.STATEMENT_GENERATION_FAILED, false)).isTrue();

        String pdfPayload = reportPayload(businessDate, "PDF", "OUTGOING", savings, current);
        authorized(owner, postRequest(key(), pdfPayload)).andExpect(status().isAccepted());
        var pdfLease = work.claimGeneration().orElseThrow();
        try (var pdf = Loader.loadPDF(generate.generate(pdfLease).orElseThrow().bytes())) {
            String text = new PDFTextStripper().getText(pdf);
            assertThat(text).contains("Apex Bank Account Statement", transfer.transactionReference(), "DEBIT",
                            "6.00", "25.00", "19.00", "Page 1")
                    .doesNotContain("ACCOUNT_INITIAL_FUNDING", "CREDIT", later.transactionReference(),
                            failed.transactionReference(), accountNumber(unrelated));
        }
    }

    @Test
    void readsClosedAccountHistoryAndUsesAnExclusiveIndiaDateEnd() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID savings = open(owner, AccountType.SAVINGS);
        UUID current = open(owner, AccountType.CURRENT);
        transferPolicy();
        jdbc.sql("UPDATE bank_configuration SET own_account_fee = 0").update();
        assertThat(transfers.execute(owner, savings, current, Method.OWN_ACCOUNT, new BigDecimal("25.00"), null, key())
                .status()).isEqualTo("SUCCESS");
        var cooling = jdbc.sql("""
                UPDATE account SET status = 'CLOSURE_COOLING',
                    closure_cooling_ends_at = greatest(clock_timestamp(), created_at + interval '1 microsecond')
                WHERE id = :id RETURNING closure_cooling_ends_at, updated_at
                """).param("id", savings).query((row, index) -> List.of(
                        row.getObject("closure_cooling_ends_at", OffsetDateTime.class).toInstant(),
                        row.getObject("updated_at", OffsetDateTime.class).toInstant())).single();
        org.mockito.Mockito.doReturn(cooling.getFirst().plusSeconds(1)).when(databaseTime).now();
        accountExpiry.expire(savings, Status.CLOSURE_COOLING, cooling.getFirst(), cooling.getLast());
        assertThat(jdbc.sql("SELECT status FROM account WHERE id = :id").param("id", savings).query(String.class).single())
                .isEqualTo("CLOSED");
        Instant after = accountExpiry.now();
        var businessDate = jdbc.sql("""
                SELECT f.transaction_at FROM financial_transaction f JOIN transaction_account_effect e ON e.financial_transaction_id = f.id
                WHERE e.account_id = :account AND f.transaction_type = 'ACCOUNT_INITIAL_FUNDING'
                """).param("account", savings).query(OffsetDateTime.class).single().toInstant()
                .atZone(StatementRequest.BUSINESS_ZONE).toLocalDate();
        at(after);
        authorized(owner, postRequest(key(), reportPayload(businessDate.minusDays(1), "CSV", "INCOMING", savings)))
                .andExpect(status().isAccepted());
        at(StatementRequest.nextSlot(after, 0));
        var first = work.claimGeneration().orElseThrow();
        String empty = new String(generate.generate(first).orElseThrow().bytes(), StandardCharsets.UTF_8);
        assertThat(empty).contains("No posted account activity").doesNotContain("ACCOUNT_INITIAL_FUNDING");
        assertThat(work.finishGenerationFailure(first, Failure.STATEMENT_GENERATION_FAILED, false)).isTrue();
        authorized(owner, postRequest(key(), reportPayload(businessDate, "CSV", "INCOMING", savings)))
                .andExpect(status().isAccepted());
        String csv = new String(generate.generate(work.claimGeneration().orElseThrow()).orElseThrow().bytes(),
                StandardCharsets.UTF_8);
        assertThat(csv).contains("ACCOUNT_INITIAL_FUNDING", "\"CREDIT\",\"25.00\",\"0.00\",\"25.00\"")
                .doesNotContain("DEBIT");
    }

    @ParameterizedTest
    @EnumSource(StatementRequest.Format.class)
    void deliversDownloadsAndResendsTheSamePrivateBytes(StatementRequest.Format format, CapturedOutput output) throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var foreign = actor(UserRole.CUSTOMER);
        UUID account = open(owner, AccountType.SAVINGS);
        Instant requested = postedCutoff(account);
        at(requested);
        String createKey = key();
        var day = requested.atZone(StatementRequest.BUSINESS_ZONE).toLocalDate();
        String createPayload = reportPayload(day, format.name(), "ALL", account);
        var create = authorized(owner, postRequest(createKey, createPayload)).andExpect(status().isAccepted()).andReturn();
        UUID request = requestId(create);
        String file = ROOT + "/" + request + "/file";
        String resend = ROOT + "/" + request + "/resend";
        authorized(owner, get(file)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STATEMENT_NOT_READY"));
        authorized(foreign, get(file)).andExpect(status().isNotFound());
        authorized(manager, post(resend)).andExpect(status().isForbidden());
        authorized(owner, post(resend).contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"someone@example.test\"}"))
                .andExpect(status().isBadRequest());
        Instant slot = StatementRequest.nextSlot(requested, 0);
        tick(Kind.GENERATION);
        authorized(owner, get(ROOT + "/" + request)).andExpect(jsonPath("$.status").value("REQUESTED"));
        at(slot);
        worker.process(new StatementJobRequested(Kind.GENERATION, () -> 22_999));
        authorized(owner, get(ROOT + "/" + request)).andExpect(jsonPath("$.status").value("REQUESTED"));
        var original = new AtomicReference<byte[]>();
        storage.beforePut = (object, bytes) -> {
            var committed = jdbc.sql("""
                    SELECT content_sha256, expected_size, storage_account, storage_bucket FROM statement_object
                    WHERE id = :id AND state = 'INTENT'
                    """).param("id", object.id()).query().singleRow();
            assertThat(committed.get("content_sha256")).isEqualTo(StatementChecksum.compute(bytes).bytes());
            assertThat(committed.get("expected_size")).isEqualTo(bytes.length);
            assertThat(committed.get("storage_account")).isEqualTo(object.destination().account());
            assertThat(committed.get("storage_bucket")).isEqualTo(object.destination().bucket());
            original.set(bytes.clone());
        };
        tick(Kind.GENERATION);
        tick(Kind.GENERATION);
        assertThat(mail.count).isZero();
        authorized(owner, get(ROOT + "/" + request)).andExpect(jsonPath("$.status").value("PROCESSING"));
        tick(Kind.MAINTENANCE);
        tick(Kind.MAINTENANCE);
        assertThat(mail.count).isOne();
        var ready = work.readyCache(request).orElseThrow();
        assertThat(ready.expiresAt()).isEqualTo(slot.plusSeconds(86_400));
        byte[] expectedDigest = MessageDigest.getInstance("SHA-256").digest(original.get());
        assertThat(ready.object().checksum().bytes()).isEqualTo(expectedDigest);
        assertThat(ready.object()).isEqualTo(work.readyCache(request).orElseThrow().object());
        assertThat(ready.object().hashCode()).isEqualTo(work.readyCache(request).orElseThrow().object().hashCode());

        String cacheKey = "statement:file:" + request;
        String cooldownKey = "statement:cooldown:" + ready.customerId();
        assertThat(redis.get(cooldownKey)).hasValue(ready.expiresAt().toEpochMilli() + "|" + request);
        redis.set(cooldownKey, "corrupt", Duration.ofMinutes(5));
        redis.set(cacheKey, "corrupt|statements/someone-else.pdf", Duration.ofMinutes(5));
        byte[] download = ProductionHttpFixture.proxy(http).perform(get(file).header(HttpHeaders.AUTHORIZATION,
                "Bearer " + tokens.issueAccessToken(owner.userId(), UserRole.valueOf(owner.role())).tokenValue()))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + ready.object().filename() + "\""))
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, ready.object().mediaType()))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(redis.get(cacheKey)).hasValue(ready.expiresAt().toEpochMilli() + "|" + ready.object().key());
        assertThat(redis.get(cooldownKey)).hasValue(ready.expiresAt().toEpochMilli() + "|" + request);
        assertThat(download).isEqualTo(original.get());
        assertThat(latestAttachment(ready.object().filename(), ready.object().mediaType())).isEqualTo(download);
        if (format == StatementRequest.Format.PDF) {
            try (var document = Loader.loadPDF(download)) {
                assertThat(new PDFTextStripper().getText(document)).contains("Apex Bank Account Statement", "25.00");
            }
        } else {
            assertThat(new String(download, StandardCharsets.UTF_8)).contains("ACCOUNT_INITIAL_FUNDING", "\"25.00\"");
        }

        String command = key();
        var replies = race(() -> authorized(owner, post(resend).header("Idempotency-Key", command)).andReturn(),
                () -> authorized(owner, post(resend).header("Idempotency-Key", command)).andReturn());
        assertThat(replies).allSatisfy(reply -> assertThat(reply.getResponse().getStatus()).isEqualTo(202));
        assertThat(replies.getFirst().getResponse().getContentAsString())
                .isEqualTo(replies.getLast().getResponse().getContentAsString());
        var coalesced = authorized(owner, post(resend)).andExpect(status().isAccepted()).andReturn();
        assertThat(coalesced.getResponse().getContentAsString()).isEqualTo(replies.getFirst().getResponse().getContentAsString());
        tick(Kind.MAINTENANCE);
        tick(Kind.MAINTENANCE);
        assertThat(mail.count).isEqualTo(2);
        assertThat(latestAttachment(ready.object().filename(), ready.object().mediaType())).isEqualTo(download);
        authorized(owner, post(resend)).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.details.retryAfterSeconds").value(60));
        jdbc.sql("""
                UPDATE authentication_cleanup_schedule
                SET last_completed_slot = NULL, active_slot = NULL, active_cutoff = NULL
                """).update();
        var receipts = """
                SELECT operation_type, result_reference, expires_at FROM idempotency_record
                WHERE user_account_id = :owner AND operation_type IN ('STATEMENT_CREATE', 'STATEMENT_RESEND')
                ORDER BY operation_type
                """;
        var beforeCleanup = jdbc.sql(receipts).param("owner", owner.userId()).query().listOfRows();
        assertThat(beforeCleanup).hasSize(2);
        events.publishEvent(new AuthenticationCleanupRequested(() -> 60_000));
        assertThat(jdbc.sql("SELECT last_completed_slot IS NOT NULL FROM authentication_cleanup_schedule")
                .query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql(receipts).param("owner", owner.userId()).query().listOfRows()).isEqualTo(beforeCleanup);
        var replayedCreate = authorized(owner, postRequest(createKey, createPayload)).andExpect(status().isAccepted()).andReturn();
        assertThat(replayedCreate.getResponse().getContentAsString()).isEqualTo(create.getResponse().getContentAsString());
        storage.failGet = true;
        int calls = storage.calls().size();
        var replayedResend = authorized(owner, post(resend).header("Idempotency-Key", command))
                .andExpect(status().isAccepted()).andReturn();
        assertThat(replayedResend.getResponse().getContentAsString()).isEqualTo(replies.getFirst().getResponse().getContentAsString());
        assertThat(storage.calls()).hasSize(calls);
        authorized(owner, get(file).accept(MediaType.parseMediaType(ready.object().mediaType()))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("STATEMENT_SERVICE_UNAVAILABLE"));
        storage.failGet = false;
        redis.delete(cacheKey);
        assertThat(authorized(owner, get(file)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .isEqualTo(download);
        assertThat(redis.get(cacheKey)).isPresent();
        var emailAddress = jdbc.sql("SELECT email FROM customer WHERE id = :id")
                .param("id", ready.customerId()).query(String.class).single();
        assertThat(output.getAll()).doesNotContain(ready.object().key(), emailAddress, "PreconditionFailed", "SlowDown",
                HexFormat.of().formatHex(expectedDigest), Base64.getEncoder().encodeToString(expectedDigest));
        storage.remove(ready.object().key());
        authorized(owner, get(file)).andExpect(status().isGone());
        authorized(owner, post(resend)).andExpect(status().isGone());
        at(ready.expiresAt());
        int before = storage.calls().size();
        authorized(owner, get(file)).andExpect(status().isGone());
        assertThat(storage.calls()).hasSize(before);
        tick(Kind.MAINTENANCE);
        assertThat(mail.count).isEqualTo(2);
        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :id").param("id", owner.userId()).update();
        authorized(owner, get(file)).andExpect(status().isUnauthorized());
        authorized(owner, post(resend).header("Idempotency-Key", command)).andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsResendBeforeTheStatementIsReady() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID request = submit(owner, key(), open(owner, AccountType.SAVINGS));
        authorized(owner, post(ROOT + "/" + request + "/resend")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATEMENT_NOT_READY"));
    }

    @ParameterizedTest
    @CsvSource({"106000000,202", "105000001,202", "105000000,422", "104999999,422",
            "45000000,422", "44999999,422", "1,422", "0,410", "-1,410"})
    void enforcesTheStrictResendAdmissionBoundary(long remainingMicros, int expectedStatus) throws Exception {
        var statement = readyStatement(StatementRequest.Format.CSV, 0);
        at(statement.ready().expiresAt().minus(remainingMicros, ChronoUnit.MICROS));
        var response = authorized(statement.owner(), post(statement.resend())).andExpect(status().is(expectedStatus));
        if (expectedStatus == 422) {
            expectWindowClosed(response);
            authorized(statement.owner(), get(statement.file())).andExpect(status().isOk());
        } else if (expectedStatus == 410) {
            response.andExpect(jsonPath("$.code").value("STATEMENT_FILE_EXPIRED"));
        }
        assertThat(resendCount(statement.request())).isEqualTo(expectedStatus == 202 ? 1 : 0);
        assertThat(mail.count).isOne();
    }

    @Test
    void rechecksTheWindowAfterStorageAndRollsBackARejectedKey() throws Exception {
        var statement = readyStatement(StatementRequest.Format.CSV, 0);
        Instant boundary = statement.ready().expiresAt().minusSeconds(105);
        var owner = statement.owner();
        String command = key();
        at(boundary.minusNanos(1_000));
        storage.afterGet = () -> at(boundary);
        long auditCount = statementAuditCount(statement.request());
        expectWindowClosed(authorized(owner, post(statement.resend()).header("Idempotency-Key", command)));
        storage.afterGet = () -> {};
        assertThat(resendCount(statement.request())).isZero();
        assertThat(statementAuditCount(statement.request())).isEqualTo(auditCount);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM idempotency_record WHERE user_account_id = :user AND operation_type = 'STATEMENT_RESEND'
                """).param("user", owner.userId()).query(Long.class).single()).isZero();
        tick(Kind.MAINTENANCE);
        assertThat(mail.count).isOne();
        assertThat(work.readyCache(statement.request())).hasValue(statement.ready());
        authorized(owner, get(statement.file())).andExpect(status().isOk());

        // Reopen the window on the injected clock to exercise reuse of the very same key and fingerprint.
        at(boundary.minusNanos(1_000));
        authorized(owner, post(statement.resend()).header("Idempotency-Key", command)).andExpect(status().isAccepted());
        assertThat(resendCount(statement.request())).isOne();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rechecksTheWindowAfterWaitingForDatabaseLocks(boolean lockStatement) throws Exception {
        var statement = readyStatement(StatementRequest.Format.PDF, 0);
        Instant boundary = statement.ready().expiresAt().minusSeconds(105);
        at(boundary.minusNanos(1_000));
        var request = post(statement.resend());
        if (lockStatement) {
            request.header("Idempotency-Key", key());
        }
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var blocked = new TransactionTemplate(transactions).execute(tx -> {
                if (lockStatement) {
                    work.lockResendRequest(statement.ready().customerId(), statement.request());
                } else {
                    jdbc.sql("SELECT id FROM customer WHERE id = :id FOR UPDATE")
                            .param("id", statement.ready().customerId()).query(UUID.class).single();
                }
                int blocker = jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single();
                var response = threads.submit(() -> authorized(statement.owner(), request));
                awaitResendLock(blocker);
                at(boundary);
                return response;
            });
            expectWindowClosed(blocked.get(8, TimeUnit.SECONDS));
        }
        assertThat(resendCount(statement.request())).isZero();
        assertThat(mail.count).isOne();
    }

    @Test
    void pendingResendsCoalesceAndKeyedReceiptsReplayAfterTheWindowAndExpiry() throws Exception {
        var statement = readyStatement(StatementRequest.Format.PDF, 0);
        Instant expiry = statement.ready().expiresAt();
        String key = key();
        at(expiry.minusSeconds(106));
        var accepted = authorized(statement.owner(), post(statement.resend()).header("Idempotency-Key", key))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        at(expiry.minusSeconds(60));
        var coalesced = authorized(statement.owner(), post(statement.resend())).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        assertThat(coalesced).isEqualTo(accepted);
        int calls = storage.calls().size();
        assertThat(authorized(statement.owner(), post(statement.resend()).header("Idempotency-Key", key))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString()).isEqualTo(accepted);
        assertThat(storage.calls()).hasSize(calls);
        assertThat(work.claimResend()).isPresent().get().satisfies(send ->
                assertThat(send.lease().until()).isEqualTo(expiry));
        at(expiry);
        assertThat(authorized(statement.owner(), post(statement.resend()).header("Idempotency-Key", key))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString()).isEqualTo(accepted);
        assertThat(storage.calls()).hasSize(calls);
        authorized(statement.owner(), post(statement.resend())).andExpect(status().isGone());
        assertThat(resendCount(statement.request())).isOne();
    }

    @Test
    void workerSkipsAnImpossibleClaimAndPreservesTheNextActiveLease() throws Exception {
        var first = readyStatement(StatementRequest.Format.CSV, 0);
        var second = readyStatement(StatementRequest.Format.PDF, 30);
        assertThat(second.ready().expiresAt()).isAfter(first.ready().expiresAt());
        at(first.ready().expiresAt().minusSeconds(107));
        authorized(first.owner(), post(first.resend())).andExpect(status().isAccepted());
        at(first.ready().expiresAt().minusSeconds(106));
        authorized(second.owner(), post(second.resend())).andExpect(status().isAccepted());
        at(first.ready().expiresAt().minusSeconds(45));

        // Selection must skip the first row even when the expiry sweep has not run.
        var claim = work.claimResend().orElseThrow();
        assertThat(claim.artifact().requestId()).isEqualTo(second.request());
        assertThat(work.claimResend()).isEmpty();
        assertResendState(first.request(), "QUEUED", 0);
        // The second claim is still live. Expiry may fail the first row but must leave the live lease alone.
        assertThat(work.expireResends()).isOne();
        assertResendState(first.request(), "FAILED", 0);
        assertResendState(second.request(), "SENDING", 1);
        assertThat(work.startResendSend(claim.lease())).isPresent();
        at(second.ready().expiresAt());
        assertThat(work.expireResends()).isOne();
        assertResendState(second.request(), "AMBIGUOUS", 1);
        assertThat(mail.count).isEqualTo(2);
    }

    @Test
    void workerDeliversAtOneMicrosecondAboveItsBudgetWithoutUsingTheAdmissionCutoff() throws Exception {
        var statement = readyStatement(StatementRequest.Format.PDF, 0);
        Instant expires = statement.ready().expiresAt();
        at(expires.minusSeconds(106));
        authorized(statement.owner(), post(statement.resend())).andExpect(status().isAccepted());
        at(expires.minusSeconds(45).minusNanos(1_000));
        tick(Kind.MAINTENANCE);
        tick(Kind.MAINTENANCE);
        assertResendState(statement.request(), "ACCEPTED", 1);
        assertThat(mail.count).isEqualTo(2);
        assertThat(work.readyCache(statement.request())).hasValue(statement.ready());
    }

    @Test
    void delayedResendWakeFailsWithoutSendingAndRetainsTheOriginalExpiry() throws Exception {
        var statement = readyStatement(StatementRequest.Format.CSV, 0);
        Instant expiry = statement.ready().expiresAt();
        at(expiry.minusSeconds(106));
        try (var queue = demandQueue()) {
            authorized(statement.owner(), post(statement.resend())).andExpect(status().isAccepted());
            var resendWake = queue.messages.getFirst();
            at(expiry.minusSeconds(45));
            queue.deliver(resendWake, 150_000);
            queue.deliver(resendWake, 150_000);
            assertResendState(statement.request(), "FAILED", 0);
            assertThat(mail.count).isOne();
            assertThat(work.readyCache(statement.request())).hasValue(statement.ready());
            assertThat(queue.messages).singleElement().satisfies(wake -> assertThat(wake.due()).isEqualTo(expiry));
            at(expiry);
            queue.drain(expiry);
            assertThat(work.readyCache(statement.request())).isEmpty();
            assertThat(mail.count).isOne();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retryRequiresBothTheDelayAndStrictProcessingBudget(boolean storageFailure) throws Exception {
        var statement = readyStatement(StatementRequest.Format.CSV, 0);
        at(statement.ready().expiresAt().minusSeconds(106));
        authorized(statement.owner(), post(statement.resend())).andExpect(status().isAccepted());
        at(statement.ready().expiresAt().minusSeconds(105));
        storage.failGet = storageFailure;
        mail.override = AttachmentEmailSender.Outcome.RETRYABLE_REJECTION;
        tick(Kind.MAINTENANCE);
        assertResendState(statement.request(), "FAILED", 1);
        at(statement.ready().expiresAt().minusSeconds(45));
        tick(Kind.MAINTENANCE);
        assertResendState(statement.request(), "FAILED", 1);
        assertThat(mail.count).isEqualTo(storageFailure ? 1 : 2);
    }

    @Test
    void recoversUploadedIntentAndUsesTheOneAndFiveMinuteMailRetries() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = open(owner, AccountType.SAVINGS);
        Instant requested = postedCutoff(account);
        at(requested);
        UUID request = submitFormat(owner, account, StatementRequest.Format.CSV, requested);
        Instant slot = StatementRequest.nextSlot(requested, 0);
        at(slot);
        storage.losePutAcknowledgment = true;
        var original = new AtomicReference<byte[]>();
        var intent = new AtomicReference<StatementObject>();
        storage.beforePut = (object, contents) -> {
            intent.set(object);
            original.set(contents.clone());
        };
        int initialCalls = storage.calls().size();
        tick(Kind.GENERATION);
        assertThat(persistedDigest(intent.get())).isEqualTo(MessageDigest.getInstance("SHA-256").digest(original.get()));
        storage.losePutAcknowledgment = false;
        at(slot.plusSeconds(60));
        tick(Kind.GENERATION);
        var calls = storage.calls().subList(initialCalls, storage.calls().size());
        assertThat(calls.stream().filter(call -> call.startsWith("PUT "))).hasSize(1);
        mail.override = AttachmentEmailSender.Outcome.RETRYABLE_REJECTION;
        tick(Kind.MAINTENANCE);
        assertThat(mail.count).isOne();
        at(slot.plusSeconds(119));
        tick(Kind.MAINTENANCE);
        assertThat(mail.count).isOne();
        at(slot.plusSeconds(120));
        tick(Kind.MAINTENANCE);
        at(slot.plusSeconds(419));
        tick(Kind.MAINTENANCE);
        assertThat(mail.count).isEqualTo(2);
        mail.override = null;
        at(slot.plusSeconds(420));
        tick(Kind.MAINTENANCE);
        assertThat(mail.count).isEqualTo(3);
        var ready = work.readyCache(request).orElseThrow();
        assertThat(ready.object()).isEqualTo(intent.get());
        assertThat(latestAttachment(ready.object().filename(), ready.object().mediaType())).isEqualTo(original.get());
        at(ready.expiresAt());
        storage.failDelete = true;
        tick(Kind.MAINTENANCE);
        assertThat(storage.calls().getLast()).startsWith("DELETE ");
        int afterFailure = storage.calls().size();
        storage.failDelete = false;
        tick(Kind.MAINTENANCE);
        assertThat(storage.calls()).hasSize(afterFailure);
        at(ready.expiresAt().plusSeconds(60));
        tick(Kind.MAINTENANCE);
        assertThat(storage.calls()).hasSize(afterFailure + 1);
        assertThat(storage.get(ready.object())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void confirmationAndLostAcknowledgmentRecoveryRejectCorruptedUploads(boolean loseAcknowledgment) throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID request = scheduleStatement(owner, StatementRequest.Format.CSV);
        storage.corruptPut = true;
        storage.losePutAcknowledgment = loseAcknowledgment;
        var uploaded = new AtomicReference<StatementObject>();
        storage.beforePut = (object, bytes) -> uploaded.set(object);
        int before = storage.calls().size();
        tick(Kind.GENERATION);
        var artifact = uploaded.get();
        byte[] digest = artifact.checksum().bytes();
        if (loseAcknowledgment) {
            authorized(owner, get(ROOT + "/" + request)).andExpect(jsonPath("$.status").value("PROCESSING"));
            at(clock.instant().plusSeconds(60));
            storage.losePutAcknowledgment = false;
            tick(Kind.GENERATION);
        }
        assertThat(storage.calls().subList(before, storage.calls().size()).stream()
                .filter(call -> call.startsWith("PUT "))).hasSize(1);
        authorized(owner, get(ROOT + "/" + request)).andExpect(jsonPath("$.status").value("FAILED"));
        assertThat(persistedDigest(artifact)).isEqualTo(digest);
        assertThat(work.readyCache(request)).isEmpty();
        tick(Kind.MAINTENANCE);
        assertThat(mail.count).isZero();
        assertThat(storage.contains(artifact.key())).isTrue();
        at(clock.instant().plusSeconds(240));
        tick(Kind.MAINTENANCE);
        assertThat(storage.contains(artifact.key())).isFalse();
    }

    @Test
    void integrityFailureBeforeInitialSmtpIsTerminalAndTheStoredObjectIsCleanedUp() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID request = scheduleStatement(owner, StatementRequest.Format.PDF);
        var uploaded = new AtomicReference<StatementObject>();
        storage.beforePut = (object, bytes) -> uploaded.set(object);
        tick(Kind.GENERATION);
        var artifact = uploaded.get();
        storage.alterByte(artifact.key(), artifact.size() / 2);
        tick(Kind.MAINTENANCE);
        authorized(owner, get(ROOT + "/" + request)).andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureCode").value("STATEMENT_GENERATION_FAILED"));
        assertThat(mail.count).isZero();
        assertThat(storage.contains(artifact.key())).isFalse();
        assertThat(persistedDigest(artifact)).isEqualTo(artifact.checksum().bytes());
    }

    @ParameterizedTest
    @EnumSource(StatementRequest.Format.class)
    void corruptReadyObjectsFailDownloadPreflightAndQueuedDeliveryButStillExpireAndPurge(
            StatementRequest.Format format, CapturedOutput output) throws Exception {
        var statement = readyStatement(format, 0);
        var artifact = statement.ready().object();
        byte[] original = storage.get(artifact).orElseThrow();
        String digest = HexFormat.of().formatHex(artifact.checksum().bytes());
        String cacheKey = "statement:file:" + statement.request();
        assertThat(redis.get(cacheKey)).hasValue(statement.ready().expiresAt().toEpochMilli() + "|" + artifact.key());
        storage.alterByte(artifact.key(), artifact.size() / 2);
        expectIntegrityError(authorized(statement.owner(), get(statement.file()).accept(MediaType.parseMediaType(artifact.mediaType()))),
                artifact, digest);
        // An arbitrary Redis value must never act as the digest used to validate bytes.
        byte[] altered = original.clone();
        altered[artifact.size() / 2] ^= 1;
        redis.set(cacheKey, statement.ready().expiresAt().toEpochMilli() + "|" + artifact.key() + "|"
                + HexFormat.of().formatHex(StatementChecksum.compute(altered).bytes()), Duration.ofMinutes(5));
        expectIntegrityError(authorized(statement.owner(), post(statement.resend()).header("Idempotency-Key", key())), artifact, digest);
        assertThat(resendCount(statement.request())).isZero();

        storage.replaceBytes(artifact.key(), original);
        authorized(statement.owner(), post(statement.resend())).andExpect(status().isAccepted());
        storage.alterByte(artifact.key(), artifact.size() / 2);
        tick(Kind.MAINTENANCE);
        tick(Kind.MAINTENANCE);
        assertResendState(statement.request(), "FAILED", 1);
        assertThat(mail.count).isOne();
        assertThat(work.readyCache(statement.request())).hasValue(statement.ready());
        assertThat(persistedDigest(artifact)).isEqualTo(artifact.checksum().bytes());

        String photo = "profile-photos/" + UUID.randomUUID() + ".png";
        storage.seedProfilePhoto(photo, new byte[] {1, 2, 3});
        at(statement.ready().expiresAt());
        authorized(statement.owner(), get(statement.file())).andExpect(status().isGone());
        tick(Kind.MAINTENANCE);
        assertThat(storage.contains(artifact.key())).isFalse();
        assertThat(storage.contains(photo)).isTrue();
        assertThat(persistedDigest(artifact)).isEqualTo(artifact.checksum().bytes());
        at(statement.ready().expiresAt().plus(Duration.ofDays(6)));
        tick(Kind.MAINTENANCE);
        assertThat(jdbc.sql("SELECT count(*) FROM statement_object WHERE id = :id").param("id", artifact.id())
                .query(Long.class).single()).isZero();
        assertThat(resendCount(statement.request())).isZero();
        assertThat(storage.contains(photo)).isTrue();
        assertThat(output.getAll()).doesNotContain(digest, artifact.key());
        storage.remove(photo);
    }

    @Test
    void redisOutageKeepsThePostgresBackedDownloadAndResendPath() throws Exception {
        var statement = readyStatement(StatementRequest.Format.CSV, 0);
        var artifact = statement.ready().object();
        String cacheKey = "statement:file:" + statement.request();
        String cooldownKey = "statement:cooldown:" + statement.ready().customerId();
        doAnswer(_ -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            throw new RedisConnectionFailureException("Fixture statement cache unavailable");
        }).when(redis).get(cacheKey);
        for (String key : List.of(cacheKey, cooldownKey)) {
            doAnswer(_ -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                throw new RedisConnectionFailureException("Fixture statement cache unavailable");
            }).when(redis).setUntilIfCurrent(org.mockito.ArgumentMatchers.eq(key),
                    org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(Instant.class));
        }
        byte[] result = authorized(statement.owner(), get(statement.file())).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store, private"))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(artifact.checksum().matches(result)).isTrue();
        authorized(statement.owner(), post(statement.resend())).andExpect(status().isAccepted());
        tick(Kind.MAINTENANCE);
        assertThat(latestAttachment(artifact.filename(), artifact.mediaType())).isEqualTo(result);
    }

    @Test
    void suppressesRotatedResendAndNeverRetransmitsAmbiguousInitialMail() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = open(owner, AccountType.SAVINGS);
        Instant requested = postedCutoff(account);
        at(requested);
        UUID request = submitFormat(owner, account, StatementRequest.Format.PDF, requested);
        Instant slot = StatementRequest.nextSlot(requested, 0);
        at(slot);
        tick(Kind.GENERATION);
        tick(Kind.MAINTENANCE);
        authorized(owner, post(ROOT + "/" + request + "/resend")).andExpect(status().isAccepted());
        jdbc.sql("UPDATE customer SET email = 'new-destination@statements.test' WHERE id = :id")
                .param("id", customerId(owner)).update();
        tick(Kind.MAINTENANCE);
        assertThat(mail.count).isOne();
        assertThat(work.readyCache(request)).isPresent();

        var other = actor(UserRole.CUSTOMER);
        UUID another = open(other, AccountType.SAVINGS);
        UUID ambiguous = submitFormat(other, another, StatementRequest.Format.CSV, slot);
        mail.override = AttachmentEmailSender.Outcome.AMBIGUOUS;
        tick(Kind.GENERATION);
        tick(Kind.MAINTENANCE);
        tick(Kind.MAINTENANCE);
        assertThat(mail.count).isEqualTo(2);
        authorized(other, get(ROOT + "/" + ambiguous)).andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureCode").value("STATEMENT_GENERATION_FAILED"));
        assertThat(jdbc.sql("SELECT email_state FROM statement_request WHERE id = :id").param("id", ambiguous)
                .query(String.class).single()).isEqualTo("AMBIGUOUS");
        submitFormat(other, another, StatementRequest.Format.CSV, slot);
        at(slot.plusSeconds(86_400));
        tick(Kind.GENERATION);
        assertThat(work.expireGeneration()).isZero();
        assertThat(mail.count).isEqualTo(2);
    }

    private Instant postedCutoff(UUID account) {
        return jdbc.sql("""
                SELECT f.transaction_at FROM financial_transaction f JOIN transaction_account_effect e ON e.financial_transaction_id = f.id
                WHERE e.account_id = :account ORDER BY f.transaction_at DESC LIMIT 1
                """).param("account", account).query(OffsetDateTime.class).single().toInstant();
    }

    private ReadyStatement readyStatement(StatementRequest.Format format, long offsetSeconds) throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID request = scheduleStatement(owner, format);
        at(clock.instant().plusSeconds(offsetSeconds));
        tick(Kind.GENERATION);
        tick(Kind.MAINTENANCE);
        return new ReadyStatement(owner, request, work.readyCache(request).orElseThrow());
    }

    private UUID scheduleStatement(Actor owner, StatementRequest.Format format) throws Exception {
        UUID account = open(owner, AccountType.SAVINGS);
        Instant requested = postedCutoff(account);
        at(requested);
        UUID request = submitFormat(owner, account, format, requested);
        at(StatementRequest.nextSlot(requested, 0));
        return request;
    }

    private long resendCount(UUID request) {
        return jdbc.sql("SELECT count(*) FROM statement_resend WHERE request_id = :id")
                .param("id", request).query(Long.class).single();
    }

    private long statementAuditCount(UUID request) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :id")
                .param("id", request.toString()).query(Long.class).single();
    }

    private void assertResendState(UUID request, String state, int attempts) {
        var row = jdbc.sql("SELECT status, attempts FROM statement_resend WHERE request_id = :id")
                .param("id", request).query().singleRow();
        assertThat(row).containsEntry("status", state).containsEntry("attempts", attempts);
    }

    private byte[] persistedDigest(StatementObject object) {
        return jdbc.sql("SELECT content_sha256 FROM statement_object WHERE id = :id").param("id", object.id())
                .query(byte[].class).single();
    }

    private static void expectWindowClosed(ResultActions response) throws Exception {
        response.andExpect(status().is(422)).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.code").value("STATEMENT_RESEND_WINDOW_CLOSED"))
                .andExpect(jsonPath("$.message").value(
                        "The statement is too close to expiry to resend by email. You can still download it until it expires."))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
    }

    private static void expectIntegrityError(ResultActions response, StatementObject object, String digest) throws Exception {
        var rejected = response.andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("STATEMENT_SERVICE_UNAVAILABLE"))
                .andReturn().getResponse().getContentAsString();
        assertThat(rejected).doesNotContain(digest, object.key(), object.destination().account(), object.destination().bucket());
    }

    private void awaitResendLock(int blocker) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            if (jdbc.sql("""
                    SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND :blocker = ANY(pg_blocking_pids(pid)))
                    """).param("blocker", blocker).query(Boolean.class).single()) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(15));
        }
        throw new AssertionError("PostgreSQL did not report a resend waiting for the held lock");
    }

    private record ReadyStatement(Actor owner, UUID request, ReadyCache ready) {
        String file() { return ROOT + "/" + request + "/file"; }
        String resend() { return ROOT + "/" + request + "/resend"; }
    }

    private UUID submitFormat(Actor owner, UUID account, StatementRequest.Format format, Instant requested) throws Exception {
        var day = requested.atZone(StatementRequest.BUSINESS_ZONE).toLocalDate();
        return requestId(authorized(owner, postRequest(key(), reportPayload(day, format.name(), "ALL", account)))
                .andExpect(status().isAccepted()).andReturn());
    }

    private void tick(Kind kind) {
        worker.process(new StatementJobRequested(kind, () -> 120_000));
    }

    private static byte[] latestAttachment(String filename, String mediaType) throws Exception {
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build()) {
            var uri = URI.create("http://127.0.0.1:" + MAIL.getMappedPort(8025) + "/api/v1/message/latest/raw");
            var result = client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(result.statusCode()).isEqualTo(200);
            var message = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(result.body()));
            assertThat(message.getSubject()).isEqualTo("Your Apex Bank account statement");
            var parts = (Multipart) message.getContent();
            for (int index = 0; index < parts.getCount(); index++) {
                var item = parts.getBodyPart(index);
                if (filename.equals(item.getFileName())) {
                    assertThat(item.isMimeType(mediaType)).isTrue();
                    try (var content = item.getInputStream()) {
                        return content.readAllBytes();
                    }
                }
            }
            throw new AssertionError("Expected statement MIME attachment");
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class LocalProviders {
        @Bean
        @Primary
        StatementS3Fixture stubStorage() throws IOException {
            return new StatementS3Fixture();
        }

        @Bean
        @Primary
        MailProbe mailProbe(@Qualifier("attachmentEmailSender") AttachmentEmailSender delegate) {
            return new MailProbe(delegate);
        }
    }

    static class MailProbe implements AttachmentEmailSender {
        private final AttachmentEmailSender delegate;
        private int count;
        private Outcome override;

        MailProbe(AttachmentEmailSender delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean available() {
            return delegate.available();
        }

        @Override
        public Outcome send(String recipient, String filename, String mediaType, byte[] contents) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            count++;
            return override == null ? delegate.send(recipient, filename, mediaType, contents) : override;
        }
    }

    private String accountNumber(UUID id) {
        return jdbc.sql("SELECT account_number FROM account WHERE id = :id").param("id", id).query(String.class).single();
    }

    private void transferPolicy() {
        jdbc.sql("""
                UPDATE bank_configuration SET transfer_minimum = .01, transfer_maximum = 100,
                    transfer_daily_maximum = 100, transfer_otp_threshold = 100,
                    own_account_fee = .75, account_ifsc_fee = 0
                """).update();
    }

    private static String reportPayload(LocalDate date, String format, String direction, UUID... accounts) {
        var ids = java.util.Arrays.stream(accounts).map(id -> "\"" + id + "\"").toList();
        return """
                {"accountIds":%s,"format":"%s","direction":"%s","from":"%s","until":"%s"}
                """.formatted(ids, format, direction, date, date.plusDays(1));
    }

    private UUID tryResend(UUID customer, UUID request, UUID id) {
        var ready = work.readyCache(request).orElseThrow();
        return new TransactionTemplate(transactions).execute(tx -> {
            work.lockResendRequest(customer, request);
            return work.enqueueResend(ready, id, clock.instant());
        });
    }

    private StatementObject startTestUpload(StatementWorkStore.Lease lease, int size) {
        return work.startUpload(lease, StatementS3Fixture.DESTINATION, size, StatementChecksum.compute(new byte[size])).orElseThrow();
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
