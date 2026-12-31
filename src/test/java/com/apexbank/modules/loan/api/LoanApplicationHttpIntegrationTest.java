package com.apexbank.modules.loan.api;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.amazonaws.services.lambda.runtime.Context;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.infrastructure.scheduling.ScheduledJobsHandler;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.dashboard.application.PendingRequests;
import com.apexbank.modules.organization.application.management.ReplaceBranchManager;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.finance.application.central.LoanDisbursementPosting;
import com.apexbank.modules.finance.application.central.LoanDisbursementPosting.Funded;
import com.apexbank.modules.finance.application.central.LoanDisbursementPosting.InsufficientFunds;
import com.apexbank.modules.finance.application.history.TransactionHistory;
import com.apexbank.shared.money.Money;
import com.apexbank.modules.loan.application.LoanContracts;
import com.apexbank.modules.loan.application.LoanOfferRecovery;
import com.apexbank.modules.loan.application.LoanOffers;
import com.apexbank.modules.loan.application.LoanOffers.OfferResponse;
import com.apexbank.modules.loan.application.LoanReviews;
import com.apexbank.modules.loan.application.LoanReviews.ReviewRequest;
import com.apexbank.modules.loan.domain.LoanApplication.Decision;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationRepository;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationReadStore;
import com.apexbank.modules.loan.application.LoanApplicationExpiry;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.trustscore.application.initialization.TrustScoreInitializationService;
import com.apexbank.shared.exception.ApexBankException;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.organization.http-enabled=true",
        "apexbank.account.http-enabled=true",
        "apexbank.account.opening-retention=PT1H",
        "apexbank.auth.jwt.enabled=true",
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.rate-limit.issue-ip.max-requests=200",
        "apexbank.auth.otp.rate-limit.verify-ip.max-requests=200",
        "apexbank.upi.bank-suffix=loan.test"
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, LoanApplicationHttpIntegrationTest.LoanTestConfiguration.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LoanApplicationHttpIntegrationTest extends DebitCardFixtures {
    private static final String APPLICATIONS = "/api/v1/loan-applications";
    private static final String PRODUCTS = "/api/v1/admin/loan-products";
    private static final String SUBMISSION_PROOF = APPLICATIONS + "/disbursement-account-challenges";
    private static final Instant NOW = Instant.parse("2028-01-01T20:00:00Z");
    private static final String CODE = "381446";

    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired private PendingRequests pending;
    @Autowired @Qualifier("loanMail") private GenericContainer<?> mail;
    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private TestClock clock;
    @Autowired private TrustScoreInitializationService scores;
    @Autowired private DataSource dataSource;
    @Autowired private LoanApplicationExpiry expiry;
    @Autowired private LoanReviews reviews;
    @Autowired private LoanOffers offers;
    @Autowired private LoanApplicationRepository applications;
    @Autowired private LoanApplicationReadStore applicationReads;
    @Autowired private LoanContracts contracts;
    @Autowired private LoanOfferRecovery recovery;
    @Autowired private ConfigurableApplicationContext context;
    @Autowired private InjectCentralFunds centralFunds;
    @Autowired private AccountAccess accountAccess;
    @Autowired private LoanDisbursementPosting posting;
    @Autowired private TransactionHistory history;
    @Autowired private ReplaceBranchManager managerReplacement;
    @MockitoSpyBean private StringRedisTemplate redis;
    @MockitoSpyBean private SecureRandomOtpGenerator generator;
    @MockitoSpyBean private AuditRecorder audit;

    @DynamicPropertySource
    static void localIntegrations(DynamicPropertyRegistry properties) {
        for (String name : List.of("apexbank.auth.jwt.access-signing-key", "apexbank.auth.jwt.refresh-signing-key",
                "apexbank.auth.otp.hmac-key")) {
            byte[] bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
            String encoded = Base64.getEncoder().encodeToString(bytes);
            properties.add(name, () -> encoded);
        }
    }

    @BeforeAll
    void fundLoanFixtures() {
        centralFunds.inject(admin, key(), new BigDecimal("20000"), "Loan integration test funding");
    }

    @BeforeEach
    void prepare() {
        clock.set(NOW);
        jdbc.sql("UPDATE bank_configuration SET initial_trust_score = 50, account_closure_request_validity_hours = 24 WHERE id = 1")
                .update();
        doReturn(CODE).when(generator).generate(6);
    }

    @Test
    void freezesTermsAndDeadlineHidesOtherOwnersAndCancelsIdempotently() throws Exception {
        var owner = customer();
        zeroBalanceAccount(owner);
        var another = customer();
        UUID product = product(38, 38, 50);
        var body = submission(product, branch);
        String key = key();
        var created = create(owner, body, key);
        String id = created.path("applicationId").asString();
        assertThat(created.path("status").asString()).isEqualTo("PENDING_REVIEW");
        assertThat(created.path("validTill").asString()).isEqualTo(NOW.plus(Duration.ofDays(14)).toString());
        assertThat(created.path("disbursementAccountId").isNull()).isTrue();
        mvc.perform(get(APPLICATIONS + "/" + id).with(as(another))).andExpect(status().isNotFound());
        mvc.perform(get(APPLICATIONS).with(as(another))).andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(0));
        mvc.perform(get(APPLICATIONS).with(as(admin))).andExpect(status().isForbidden());
        mvc.perform(patch(PRODUCTS + "/" + product).with(as(admin)).header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":1,\"annualInterestRate\":15}"))
                .andExpect(status().isOk());
        mvc.perform(get(APPLICATIONS + "/" + id).with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.terms.annualInterestRate").value(0.0));
        assertThat(create(owner, body, key)).isEqualTo(created);
        mvc.perform(send(owner, APPLICATIONS, body.deepCopy().put("requestedAmount", 1300), key))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        String cancelKey = key();
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(post(APPLICATIONS + "/" + id + "/cancellation").with(as(owner))
                            .header("Idempotency-Key", cancelKey)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("CANCELLED"));
        }
        mvc.perform(post(APPLICATIONS + "/" + id + "/cancellation").with(as(owner)).header("Idempotency-Key", key()))
                .andExpect(status().isConflict());
        mvc.perform(send(owner, APPLICATIONS, body, key())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFIGURATION_VERSION_CONFLICT"));
    }

    @Test
    void usesLiveEligibilityAndAllowsIndependentProducts() throws Exception {
        var owner = customer();
        UUID product = product(18, 100, 50);
        var body = submission(product, branch);
        mvc.perform(send(owner, APPLICATIONS, body, key())).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("LOAN_NOT_ELIGIBLE"));
        zeroBalanceAccount(owner);
        UUID customer = customerId(owner);
        jdbc.sql("UPDATE trust_score SET current_score = 49 WHERE customer_id = :id").param("id", customer).update();
        mvc.perform(send(owner, APPLICATIONS, body, key())).andExpect(status().isUnprocessableContent());
        jdbc.sql("UPDATE trust_score SET current_score = 50 WHERE customer_id = :id").param("id", customer).update();
        create(owner, body, key());
        create(owner, submission(product(18, 100, 50), branch), key());
        mvc.perform(get(APPLICATIONS).with(as(owner)).param("loanProductId", product.toString()).param("pageSize", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.hasNext").value(false));
    }

    @Test
    void concurrentSubmissionsHaveOneWinnerAndExpiryIsExclusive() throws Exception {
        var owner = customer();
        zeroBalanceAccount(owner);
        UUID product = product(18, 100, 50);
        var body = submission(product, branch);
        String firstKey = key();
        String secondKey = key();
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> race(start, owner, body, firstKey));
            var second = executor.submit(() -> race(start, owner, body, secondKey));
            int firstStatus = first.get(15, TimeUnit.SECONDS);
            int secondStatus = second.get(15, TimeUnit.SECONDS);
            assertThat(List.of(firstStatus, secondStatus)).containsExactlyInAnyOrder(201, 409);
            String winningKey = firstStatus == 201 ? firstKey : secondKey;
            var original = create(owner, body, winningKey);
            UUID id = UUID.fromString(original.path("applicationId").asString());
            assertThatThrownBy(() -> duplicate(id)).isInstanceOf(DataIntegrityViolationException.class);
            clock.set(NOW.plus(Duration.ofDays(14)));
            mvc.perform(get(APPLICATIONS + "/" + id).with(as(owner))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("EXPIRED"));
            mvc.perform(post(APPLICATIONS + "/" + id + "/cancellation").with(as(owner)).header("Idempotency-Key", key()))
                    .andExpect(status().isConflict());
            assertThat(create(owner, body, key()).path("applicationId").asString()).isNotEqualTo(id.toString());
            mvc.perform(get(APPLICATIONS + "/" + id).with(as(owner))).andExpect(status().isNotFound());
            assertThat(create(owner, body, winningKey)).isEqualTo(original);
        }
    }

    @Test
    void selectedAccountNeedsCurrentEmailProofBoundToAmountAndOwnership() throws Exception {
        var owner = customer();
        UUID account = zeroBalanceAccount(owner);
        UUID foreign = zeroBalanceAccount(customer());
        UUID product = product(18, 100, 50);
        var body = submission(product, branch).put("disbursementAccountId", foreign.toString()).put("automaticEmiConsent", true);
        mvc.perform(send(owner, SUBMISSION_PROOF, body, key())).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("INVALID_PAYMENT_ACCOUNT"));
        body.put("disbursementAccountId", account.toString());
        String key = key();
        mvc.perform(send(owner, APPLICATIONS, body, key)).andExpect(status().isForbidden());
        UUID reference = proveSubmission(owner, body, key);
        var wrongAmount = body.deepCopy().put("requestedAmount", 1300).put("verificationChallengeId", reference.toString());
        mvc.perform(send(owner, APPLICATIONS, wrongAmount, key)).andExpect(status().isForbidden());
        var created = create(owner, body.deepCopy().put("verificationChallengeId", reference.toString()), key);
        assertThat(created.path("proposedEmiAccountId").asString()).isEqualTo(account.toString());
        assertThat(create(owner, body, key)).isEqualTo(created);
        assertThat(jdbc.sql("SELECT status FROM otp_challenge WHERE challenge_reference = :id").param("id", reference)
                .query(String.class).single()).isEqualTo("CONSUMED");
    }

    @Test
    void seesAccountBranchChangeAfterWaitingForTheAccountLock() throws Exception {
        var owner = customer();
        UUID account = zeroBalanceAccount(owner);
        UUID otherBranch = createBranchFor(actor(UserRole.MANAGER));
        var body = submission(product(18, 100, 50), branch);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var pending = new TransactionTemplate(transactions).execute(tx -> {
                assertThat(relocate(account, branch, otherBranch))
                        .isInstanceOf(com.apexbank.modules.account.application.branchtransfer.RelocateAccount.Relocated.class);
                var result = pool.submit(() -> mvc.perform(send(owner, APPLICATIONS, body, key()))
                        .andExpect(status().isUnprocessableContent()).andReturn());
                await().pollInSameThread().atMost(Duration.ofSeconds(8)).until(() -> jdbc.sql("""
                        SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                        """).query(Boolean.class).single());
                return result;
            });
            pending.get(10, TimeUnit.SECONDS);
        }
        mvc.perform(send(owner, APPLICATIONS, body.deepCopy().put("branchId", otherBranch.toString()), key()))
                .andExpect(status().isCreated());
    }

    @Test
    void applicationAndProofConsumptionRollBackTogether() throws Exception {
        var owner = customer();
        UUID destination = zeroBalanceAccount(owner);
        var body = submission(product(18, 100, 50), branch).put("disbursementAccountId", destination.toString())
                .put("automaticEmiConsent", true);
        String key = key();
        UUID proof = proveSubmission(owner, body, key);
        var target = (AuditRecorder) AopTestUtils.getUltimateTargetObject(audit);
        doThrow(new IllegalStateException("Injected loan audit failure")).doCallRealMethod().when(target)
                .recordActorEvent(eq(owner.userId()), eq("CUSTOMER"), eq(branch), eq("LOAN_APPLICATION_SUBMITTED"),
                        eq("LOAN_APPLICATION"), anyString());
        body.put("verificationChallengeId", proof.toString());
        mvc.perform(send(owner, APPLICATIONS, body, key)).andExpect(status().isInternalServerError());
        assertThat(jdbc.sql("SELECT status FROM otp_challenge WHERE challenge_reference = :id").param("id", proof)
                .query(String.class).single()).isEqualTo("VERIFIED");
        mvc.perform(get(APPLICATIONS).with(as(owner))).andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(0));
        create(owner, body, key);
    }

    @Test
    void upgradesPopulatedProductHistoryFromV59() {
        String schema = "application_upgrade_" + key().replace("-", "");
        var flyway = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            flyway.target("59").load().migrate();
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("SET LOCAL search_path TO " + schema).update();
                jdbc.sql("""
                        INSERT INTO loan_product (id, code, name, description, active, minimum_amount, maximum_amount,
                            annual_interest_rate, minimum_tenure_months, maximum_tenure_months, processing_fee_rate,
                            early_closure_fee_rate, minimum_age, maximum_age, minimum_trust_score, overdue_fee,
                            version, created_at, updated_at)
                        VALUES (gen_random_uuid(), 'UPGRADE', 'Historical product', '', true, 1, 2000, 0,
                            1, 24, 0, 0, 18, 100, 50, 0, 1, now(), now())
                        """).update();
            });
            String query = "SELECT terms::text FROM " + schema + ".loan_product_version";
            String preserved = jdbc.sql(query).query(String.class).single();
            var upgraded = flyway.target("60").load();
            assertThat(upgraded.migrate().migrationsExecuted).isOne();
            upgraded.validate();
            assertThat(jdbc.sql(query).query(String.class).single()).isEqualTo(preserved);
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".loan_application").query(Long.class).single()).isZero();
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    @Test
    void migratesPopulatedApplicationHistoryThroughReviewAndPostingSchemas() {
        String schema = "review_upgrade_" + key().replace("-", "");
        var flyway = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            flyway.target("60").load().migrate();
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("SET LOCAL search_path TO " + schema).update();
                UUID applicant = UUID.randomUUID();
                UUID user = UUID.randomUUID();
                UUID branchId = UUID.randomUUID();
                UUID funding = UUID.randomUUID();
                UUID productId = UUID.randomUUID();
                jdbc.sql("""
                        INSERT INTO user_account (id, login_id, password_hash, role, status, created_at, updated_at)
                        VALUES (:id, 'legacy-loan-customer', 'fixture-hash', 'CUSTOMER', 'ACTIVE', now(), now())
                        """).param("id", user).update();
                jdbc.sql("""
                        INSERT INTO customer (id, user_account_id, full_name, date_of_birth, email, phone_number,
                            address_line1, city, state, postal_code, country, created_at, updated_at)
                        VALUES (:id, :owner, 'Historical Applicant', '1990-01-01', 'legacy@example.test', '7100000000',
                            'Fixture Address', 'Indore', 'Madhya Pradesh', '452001', 'IN', now(), now())
                        """).param("id", applicant).param("owner", user).update();
                jdbc.sql("""
                        INSERT INTO branch (id, branch_code, name, address, status, created_at, updated_at)
                        VALUES (:id, 'HISTORICAL', 'Historical Branch', 'Fixture Address', 'INACTIVE', now(), now())
                        """).param("id", branchId).update();
                jdbc.sql("""
                        INSERT INTO ledger_account (id, branch_id, account_code, account_name, account_type, status,
                            balance, created_at, updated_at)
                        VALUES (:id, :branch, 'BRANCH_FUNDS:' || cast(:branch AS text), 'Branch Funds',
                            'ASSET', 'ACTIVE', 0, now(), now())
                        """).param("id", funding).param("branch", branchId).update();
                jdbc.sql("""
                        INSERT INTO branch_financial_position (branch_id, funding_account_id, customer_deposit_position,
                            created_at, updated_at)
                        VALUES (:branch, :funding, 0, now(), now())
                        """).param("branch", branchId).param("funding", funding).update();
                jdbc.sql("""
                        INSERT INTO loan_product (id, code, name, description, active, minimum_amount, maximum_amount,
                            annual_interest_rate, minimum_tenure_months, maximum_tenure_months, processing_fee_rate,
                            early_closure_fee_rate, minimum_age, maximum_age, minimum_trust_score, overdue_fee,
                            version, created_at, updated_at)
                        VALUES (:id, 'LEGACY', 'Historical product', '', true, 1, 2000, 5,
                            1, 24, 1, 0, 18, 100, 50, 0, 1, now(), now())
                        """).param("id", productId).update();
                jdbc.sql("""
                        INSERT INTO loan_application (id, customer_id, loan_product_id, product_version,
                            validity_policy_version, branch_id, requested_amount, requested_tenure_months, submitted_age,
                            submitted_trust_score, status, created_at, updated_at, valid_till)
                        SELECT gen_random_uuid(), :owner, :product, 1, version, :branch, 1200, 12, 38, 50,
                            'PENDING_REVIEW', now(), now(), now() + interval '336 hours'
                        FROM configuration_history WHERE setting_key = 'loanValidityPolicy'
                        """).param("owner", applicant).param("product", productId).param("branch", branchId).update();
            });
            String original = jdbc.sql("SELECT to_jsonb(a)::text FROM " + schema + ".loan_application a").query(String.class).single();
            var upgraded = flyway.target("61").load();
            assertThat(upgraded.migrate().migrationsExecuted).isOne();
            upgraded.validate();
            String preserved = jdbc.sql("""
                    SELECT (to_jsonb(a) - ARRAY['manager_decision', 'reviewing_manager_id', 'review_reason',
                        'reviewed_at', 'offer_id', 'offer_validity_policy_version', 'offer_valid_till', 'approved_amount',
                        'offer_responded_at'])::text
                    FROM %s.loan_application a
                    """.formatted(schema)).query(String.class).single();
            assertThat(preserved).isEqualTo(original);
            var postingUpgrade = flyway.target("62").load();
            assertThat(postingUpgrade.migrate().migrationsExecuted).isOne();
            postingUpgrade.validate();
            var contractUpgrade = flyway.target("63").load();
            assertThat(contractUpgrade.migrate().migrationsExecuted).isOne();
            contractUpgrade.validate();
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".loan").query(Long.class).single()).isZero();
            assertThat(jdbc.sql("""
                    SELECT count(*) FROM %s.loan_origination
                    """.formatted(schema)).query(Long.class).single()).isZero();
            assertThat(jdbc.sql("""
                    SELECT manager_decision IS NULL AND offer_id IS NULL AND reviewed_at IS NULL
                    FROM %s.loan_application
                    """.formatted(schema)).query(Boolean.class).single()).isTrue();
            String beforeServicing = jdbc.sql("SELECT to_jsonb(a)::text FROM " + schema + ".loan_application a").query(String.class).single();
            var servicingUpgrade = flyway.target("64").load();
            assertThat(servicingUpgrade.migrate().migrationsExecuted).isOne();
            servicingUpgrade.validate();
            assertThat(jdbc.sql("SELECT to_jsonb(a)::text FROM " + schema + ".loan_application a").query(String.class).single())
                    .isEqualTo(beforeServicing);
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".loan_payment").query(Long.class).single()).isZero();
            var collectionUpgrade = flyway.target("65").load();
            assertThat(collectionUpgrade.migrate().migrationsExecuted).isOne();
            collectionUpgrade.validate();
            assertThat(jdbc.sql("SELECT to_jsonb(a)::text FROM " + schema + ".loan_application a").query(String.class).single())
                    .isEqualTo(beforeServicing);
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".loan_collection_slot").query(Long.class).single()).isZero();
            var closureUpgrade = flyway.target("66").load();
            assertThat(closureUpgrade.migrate().migrationsExecuted).isOne();
            closureUpgrade.validate();
            assertThat(jdbc.sql("SELECT to_jsonb(a)::text FROM " + schema + ".loan_application a").query(String.class).single())
                    .isEqualTo(beforeServicing);
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    @Test
    void competingDestinationChangesConsumeOnlyTheWinningProof() throws Exception {
        var owner = customer();
        UUID firstAccount = account(owner, AccountType.SAVINGS);
        UUID secondAccount = account(owner, AccountType.CURRENT);
        var application = create(owner, submission(product(18, 100, 50), branch), key());
        String id = application.path("applicationId").asString();
        String path = destinationPath(id);
        String firstKey = key();
        String secondKey = key();
        var firstChange = destination(firstAccount);
        var secondChange = destination(secondAccount);
        UUID firstProof = proveChange(owner, path, firstChange, firstKey);
        UUID secondProof = proveChange(owner, path, secondChange, secondKey);
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> raceChange(start, owner, path, firstChange, firstKey, firstProof));
            var second = pool.submit(() -> raceChange(start, owner, path, secondChange, secondKey, secondProof));
            int firstStatus = first.get(12, TimeUnit.SECONDS);
            int secondStatus = second.get(12, TimeUnit.SECONDS);
            assertThat(List.of(firstStatus, secondStatus)).containsExactlyInAnyOrder(200, 403);
            boolean firstWon = firstStatus == 200;
            var winningAccount = firstWon ? firstAccount : secondAccount;
            var winningChange = firstWon ? firstChange : secondChange;
            String winningKey = firstWon ? firstKey : secondKey;
            mvc.perform(change(owner, path, winningChange, winningKey, null)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.proposedEmiAccountId").value(winningAccount.toString()));
            mvc.perform(change(owner, path, firstWon ? secondChange : firstChange, winningKey, null))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
            assertThat(proofStatus(firstWon ? firstProof : secondProof)).isEqualTo("CONSUMED");
            assertThat(proofStatus(firstWon ? secondProof : firstProof)).isEqualTo("VERIFIED");
            assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE action = 'LOAN_DISBURSEMENT_ACCOUNT_CHANGED' AND entity_id = :id")
                    .param("id", id).query(Long.class).single()).isOne();
        }
    }

    @Test
    void destinationProofNeedsCurrentRevisionCorrectOperationAndUnexpiredVerification() throws Exception {
        var owner = customer();
        UUID account = zeroBalanceAccount(owner);
        UUID product = product(18, 100, 50);
        String path = destinationPath(create(owner, submission(product, branch), key()).path("applicationId").asString());
        String key = key();
        var target = destination(account);
        var initial = submission(product, branch).put("disbursementAccountId", account.toString()).put("automaticEmiConsent", true);
        UUID wrongOperation = proveSubmission(owner, initial, key);
        mvc.perform(change(owner, path, target, key, wrongOperation)).andExpect(status().isForbidden());
        UUID staleRevision = proveChange(owner, path, target, key);
        jdbc.sql("UPDATE user_account SET auth_revision = auth_revision + 1 WHERE id = :id").param("id", owner.userId()).update();
        mvc.perform(change(owner, path, target, key, staleRevision)).andExpect(status().isForbidden());
        UUID expired = proveChange(owner, path, target, key);
        clock.set(NOW.plusSeconds(120));
        mvc.perform(change(owner, path, target, key, expired)).andExpect(status().isForbidden());
        assertThat(proofStatus(expired)).isEqualTo("VERIFIED");
    }

    @Test
    void rejectsWrongOwnerBranchAndPendingClosureAndFailsClosedWithoutRedis() throws Exception {
        var owner = customer();
        UUID anotherBranch = createBranchFor(actor(UserRole.MANAGER));
        UUID outside = account(owner, AccountType.CURRENT, anotherBranch);
        UUID active = zeroBalanceAccount(owner);
        var other = customer();
        UUID otherAccount = zeroBalanceAccount(other);
        String path = destinationPath(create(owner, submission(product(18, 100, 50), branch), key()).path("applicationId").asString());
        mvc.perform(send(other, path + "/challenges", destination(otherAccount), key())).andExpect(status().isNotFound());
        mvc.perform(send(owner, path + "/challenges", destination(outside), key())).andExpect(status().isUnprocessableContent());
        String changeKey = key();
        UUID proof = proveChange(owner, path, destination(active), changeKey);
        var closure = json.createObjectNode().put("accountId", active.toString()).put("reason", "Local closure fixture");
        mvc.perform(send(owner, "/api/v1/account-closure-requests", closure, key())).andExpect(status().isCreated());
        mvc.perform(change(owner, path, destination(active), changeKey, proof)).andExpect(status().isUnprocessableContent());
        doThrow(new RedisConnectionFailureException("Fixture Redis unavailable")).when(redis).execute(
                argThat(script -> script.getScriptAsString().contains("redis.call")), anyList(), any(Object[].class));
        mvc.perform(send(owner, path + "/challenges", destination(active), key())).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("OTP_RATE_LIMIT_UNAVAILABLE"));
    }

    @Test
    void expirySkipsLockedRowsThenDeletesOnlyExpiredNonfinalApplications() throws Exception {
        var owner = customer();
        UUID account = zeroBalanceAccount(owner);
        var submission = submission(product(18, 100, 50), branch);
        String submitKey = key();
        var original = create(owner, submission, submitKey);
        String id = original.path("applicationId").asString();
        String path = destinationPath(id);
        var destination = destination(account);
        String changeKey = key();
        UUID proof = proveChange(owner, path, destination, changeKey);
        var response = mvc.perform(change(owner, path, destination, changeKey, proof)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID offerBranch = lendingBranch("1200.00");
        UUID offerAccount = account(owner, AccountType.CURRENT, offerBranch);
        var revisedSubmission = submission(product(18, 100, 50), offerBranch)
                .put("disbursementAccountId", offerAccount.toString()).put("automaticEmiConsent", true);
        String revisedKey = key();
        var revisedProof = proveSubmission(owner, revisedSubmission, revisedKey);
        String accepted = create(owner, revisedSubmission.put("verificationChallengeId", revisedProof.toString()), revisedKey)
                .path("applicationId").asString();
        var offer = reviews.decide(branchManager, offerBranch, UUID.fromString(accepted),
                new ReviewRequest(Decision.APPROVE_WITH_DIFFERENT_AMOUNT, new BigDecimal("1000.00"), null), key());
        postLoan(fundedApplication(offerBranch, "0"), false);
        String acceptedPath = destinationPath(accepted);
        var proposedMandate = destination(offerAccount);
        String offerKey = key();
        UUID offerProof = proveChange(owner, acceptedPath, proposedMandate, offerKey);
        mvc.perform(change(owner, acceptedPath, proposedMandate, offerKey, offerProof)).andExpect(status().isOk());
        String acceptanceKey = key();
        var acceptance = new OfferResponse(UUID.fromString(accepted), offer.review().application().review().offerId(),
                LoanOffers.Response.ACCEPT, offerAccount, true);
        UUID wrongPurpose = proveChange(owner, acceptedPath, proposedMandate, acceptanceKey);
        assertThatThrownBy(() -> offers.respond(owner, acceptance, acceptanceKey, wrongPurpose))
                .hasMessageContaining("Current verification");
        assertThat(proofStatus(wrongPurpose)).isEqualTo("VERIFIED");
        var acceptanceProof = offers.startProof(owner, acceptance, acceptanceKey, "127.0.0.1").challengeId();
        offers.verifyProof(owner, acceptance, acceptanceKey, acceptanceProof, CODE, "127.0.0.1");
        assertThat(offers.respond(owner, acceptance, acceptanceKey, acceptanceProof).status().name())
                .isEqualTo("ACCEPTED_AWAITING_FUNDS");

        clock.set(NOW.plus(Duration.ofDays(14)));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var cancellation = new TransactionTemplate(transactions).execute(tx -> {
                jdbc.sql("SELECT id FROM loan_application WHERE id = cast(:id as uuid) FOR UPDATE")
                        .param("id", id).query(UUID.class).single();
                try {
                    pool.submit(expiry::removeExpiredBatch).get(8, TimeUnit.SECONDS);
                } catch (Exception failure) {
                    throw new IllegalStateException("Cleanup must skip locked records", failure);
                }
                assertThat(applicationExists(id)).isTrue();
                var result = pool.submit(() -> mvc.perform(post(APPLICATIONS + "/" + id + "/cancellation").with(as(owner))
                        .header("Idempotency-Key", key())).andExpect(status().isConflict()).andReturn());
                await().pollInSameThread().atMost(Duration.ofSeconds(8)).until(() -> jdbc.sql("""
                        SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                        """).query(Boolean.class).single());
                return result;
            });
            cancellation.get(8, TimeUnit.SECONDS);
        }
        WakeFixture.dispatchDue(transactions, jdbc, clock, "LOAN_APPLICATION_EXPIRY",
                () -> assertThat(expiry.removeExpiredBatch()).isPositive());
        assertThat(applicationExists(id)).isFalse();
        assertThat(applicationExists(accepted)).isTrue();
        recovery.recover(() -> 45_000);
        mvc.perform(get(APPLICATIONS + "/" + accepted).with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXPIRED"));
        assertThat(originationCount(UUID.fromString(accepted))).isZero();
        assertThat(create(owner, submission, submitKey)).isEqualTo(original);
        assertThat(mvc.perform(change(owner, path, destination, changeKey, null)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).isEqualTo(response);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE action = 'LOAN_APPLICATION_EXPIRED' AND entity_id = :id")
                .param("id", id).query(Long.class).single()).isOne();
    }

    @Test
    void managerReadsAreBranchScopedAndReviewRejectsWithoutDestination() throws Exception {
        var owner = customer();
        zeroBalanceAccount(owner);
        UUID product = product(18, 100, 50);
        var application = create(owner, submission(product, branch), key());
        UUID id = UUID.fromString(application.path("applicationId").asString());
        String queue = "/api/v1/manager/branches/" + branch + "/loan-applications";
        mvc.perform(get("/api/v1/manager/branches/" + branch + "/work-queue").with(as(branchManager))
                        .param("type", "LOAN_APPLICATION"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].requestId", org.hamcrest.Matchers.hasItem(id.toString())));
        mvc.perform(get(queue + "/" + id).with(as(owner))).andExpect(status().isForbidden());
        mvc.perform(get(queue + "/" + id).with(as(admin))).andExpect(status().isForbidden());
        mvc.perform(get(queue + "/" + id).with(as(actor(UserRole.MANAGER)))).andExpect(status().isForbidden());
        mvc.perform(get(queue).with(as(branchManager)).param("customerId", customerId(owner).toString())
                        .param("loanProductId", product.toString()).param("pageSize", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(1));
        mvc.perform(get(queue + "/" + id).with(as(branchManager))).andExpect(status().isOk())
                .andExpect(jsonPath("$.review.currentTrustScore").value(50))
                .andExpect(jsonPath("$.requestedPreview.regularEmi").value(100))
                .andExpect(jsonPath("$.review.email").doesNotExist());
        assertThatThrownBy(() -> jdbc.sql("UPDATE loan_application SET status = 'OFFER_PENDING' WHERE id = :id")
                .param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> reviews.decide(branchManager, branch, id,
                new ReviewRequest(Decision.APPROVE_WITH_DIFFERENT_AMOUNT, new BigDecimal("1200"), null), key()))
                .hasMessageContaining("Invalid loan review");
        assertThatThrownBy(() -> reviews.decide(branchManager, branch, id,
                new ReviewRequest(Decision.APPROVE_WITH_DIFFERENT_AMOUNT, new BigDecimal("1000"), null), key()))
                .hasMessageContaining("verify an eligible");
        var reject = new ReviewRequest(Decision.REJECT, null, "Application does not meet our lending criteria");
        String reviewKey = key();
        var rejected = reviews.decide(branchManager, branch, id, reject, reviewKey);
        assertThat(rejected.review().application().status().name()).isEqualTo("REJECTED");
        assertThat(reviews.decide(branchManager, branch, id, reject, reviewKey)).isEqualTo(rejected);
        assertThatThrownBy(() -> reviews.decide(branchManager, branch, id, reject, key()))
                .hasMessageContaining("no longer open");
        mvc.perform(send(owner, queue + "/" + id + "/decision", json.createObjectNode().put("decision", "APPROVE"), key()))
                .andExpect(status().isForbidden());
    }

    @Test
    void rejectedReviewAndCustomerCancellationResolveAtMostOnce() throws Exception {
        var owner = customer();
        zeroBalanceAccount(owner);
        UUID id = UUID.fromString(create(owner, submission(product(18, 100, 50), branch), key())
                .path("applicationId").asString());
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var manager = pool.submit(() -> {
                start.await(8, TimeUnit.SECONDS);
                try {
                    reviews.decide(branchManager, branch, id, new ReviewRequest(Decision.REJECT, null, "Outside policy"), key());
                    return 200;
                } catch (ApexBankException rejected) {
                    assertThat(rejected.getErrorCode()).isEqualTo("LOAN_APPLICATION_ALREADY_RESOLVED");
                    return rejected.getStatus().value();
                }
            });
            var customer = pool.submit(() -> {
                start.await(8, TimeUnit.SECONDS);
                return mvc.perform(post(APPLICATIONS + "/" + id + "/cancellation").with(as(owner))
                        .header("Idempotency-Key", key())).andReturn().getResponse().getStatus();
            });
            assertThat(List.of(manager.get(10, TimeUnit.SECONDS), customer.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
    }

    @Test
    void rejectionAndItsReceiptRollBackWhenAuditFails() throws Exception {
        var owner = customer();
        zeroBalanceAccount(owner);
        UUID id = UUID.fromString(create(owner, submission(product(18, 100, 50), branch), key())
                .path("applicationId").asString());
        String reviewKey = key();
        var request = new ReviewRequest(Decision.REJECT, null, "Outside policy");
        var target = (AuditRecorder) AopTestUtils.getUltimateTargetObject(audit);
        doThrow(new IllegalStateException("Injected review audit failure")).doCallRealMethod().when(target)
                .recordActorOutcome(eq(branchManager.userId()), eq("MANAGER"), eq(branch), eq("LOAN_APPLICATION_REJECTED"),
                        eq("LOAN_APPLICATION"), eq(id.toString()), any(), any(), eq(request.reason()), org.mockito.ArgumentMatchers.any());
        assertThatThrownBy(() -> reviews.decide(branchManager, branch, id, request, reviewKey))
                .hasMessageContaining("Injected review audit failure");
        assertThat(reviews.get(branchManager, branch, id).review().application().status().name()).isEqualTo("PENDING_REVIEW");
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.LOAN_APPLICATION_DECIDED, id);
        var decision = reviews.decide(branchManager, branch, id, request, reviewKey);
        assertThat(decision.review().application().status().name()).isEqualTo("REJECTED");
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expectAuditEmail(jdbc, "LOAN_APPLICATION_REJECTED",
                NotificationType.LOAN_APPLICATION_DECIDED, id, owner.userId());
        assertThat(reviews.decide(branchManager, branch, id, request, reviewKey)).isEqualTo(decision);
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expectAuditEmail(jdbc, "LOAN_APPLICATION_REJECTED",
                NotificationType.LOAN_APPLICATION_DECIDED, id, owner.userId());
    }

    @Test
    void replacedManagerLosesAccessToReviewsAndStoredDecisionReceipts() throws Exception {
        var owner = customer();
        var originalManager = actor(UserRole.MANAGER);
        var successor = actor(UserRole.MANAGER);
        UUID selectedBranch = createBranchFor(originalManager);
        createBranchFor(originalManager);
        account(owner, AccountType.SAVINGS, selectedBranch);
        var submitted = create(owner, submission(product(18, 100, 50), selectedBranch), key());
        UUID id = UUID.fromString(submitted.path("applicationId").asString());
        String path = "/api/v1/manager/branches/" + selectedBranch + "/loan-applications/" + id;
        String reviewKey = key();
        var reject = new ReviewRequest(Decision.REJECT, null, "Current lending criteria were not met");
        reviews.decide(originalManager, selectedBranch, id, reject, reviewKey);
        managerReplacement.replace(admin, selectedBranch, successor.employeeId(), "Fixture staffing change");

        mvc.perform(get(path).with(as(originalManager))).andExpect(status().isForbidden());
        assertThatThrownBy(() -> reviews.decide(originalManager, selectedBranch, id, reject, reviewKey))
                .hasMessage("Access denied.");
        mvc.perform(get(path).with(as(successor))).andExpect(status().isOk())
                .andExpect(jsonPath("$.review.reviewingManagerId").value(originalManager.employeeId().toString()));
        mvc.perform(get("/api/v1/manager/branches/" + UUID.randomUUID() + "/loan-applications").with(as(successor)))
                .andExpect(status().isForbidden());
    }

    @Test
    void disbursementWithholdsFeeAndReconcilesEveryPosting() throws Exception {
        UUID lendingBranch = lendingBranch("1200.00");
        var request = fundedApplication(lendingBranch, "2.5");
        var result = (Funded) postLoan(request, false);
        assertThat(result.net().value()).isEqualByComparingTo("1170.00");
        assertThat(branchFunds(lendingBranch)).isEqualByComparingTo("0.00");
        assertThat(jdbc.sql("""
                SELECT p.customer_deposit_position = 1190
                    AND (SELECT sum(balance) FROM account WHERE branch_id = p.branch_id) = 1190
                    AND (SELECT count(*) FROM branch_financial_movement WHERE financial_transaction_id = :event) = 2
                    AND NOT EXISTS (SELECT FROM central_ledger_movement WHERE financial_transaction_id = :event)
                FROM branch_financial_position p WHERE p.branch_id = :branch
                """).param("event", result.eventId()).param("branch", lendingBranch).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("""
                SELECT sum(amount) FILTER (WHERE entry_type = 'DEBIT') = 2400
                    AND sum(amount) FILTER (WHERE entry_type = 'CREDIT') = 2400 AND count(*) = 6
                FROM ledger_entry WHERE financial_transaction_id = :event
                """).param("event", result.eventId()).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("""
                SELECT (SELECT balance FROM ledger_account WHERE account_code = 'LOAN_RECEIVABLES') = sum(f.amount)
                    AND (SELECT balance FROM ledger_account WHERE account_code = 'LOAN_FEE_BACKING') = sum(f.fee_amount)
                FROM financial_transaction f JOIN loan_origination o ON o.financial_transaction_id = f.id
                """).query(Boolean.class).single()).isTrue();
        UUID owner = customerId(request.owner());
        var transaction = new TransactionTemplate(transactions).execute(tx -> history.get(owner, result.reference()));
        assertThat(transaction.transactionType()).isEqualTo("LOAN_DISBURSEMENT");
        assertThat(transaction.amount()).isEqualByComparingTo("1200");
        assertThat(transaction.fees()).isEqualByComparingTo("30");
        assertThat(transaction.accountEffects()).singleElement().satisfies(effect -> {
            assertThat(effect.previousBalance()).isEqualByComparingTo("20");
            assertThat(effect.resultingBalance()).isEqualByComparingTo("1190");
        });
        assertThatThrownBy(() -> jdbc.sql("UPDATE loan_origination SET destination_account_id = :id WHERE financial_transaction_id = :event")
                .param("id", request.account()).param("event", result.eventId()).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE ledger_account SET balance = balance + 0.01 WHERE account_code = 'LOAN_RECEIVABLES'")
                .update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void shortageLeavesNoEventAndAuditFailureRollsBackAllEffects() throws Exception {
        var shortBranch = lendingBranch("1199.99");
        var tooLarge = fundedApplication(shortBranch, "0");
        assertThat(postLoan(tooLarge, false)).isInstanceOf(InsufficientFunds.class);
        assertThat(branchFunds(shortBranch)).isEqualByComparingTo("1199.99");
        assertThat(originationCount(tooLarge.application())).isZero();

        var exactBranch = lendingBranch("1200.00");
        var request = fundedApplication(exactBranch, "0");
        assertThatThrownBy(() -> postLoan(request, true)).hasMessageContaining("Injected disbursement audit failure");
        assertThat(branchFunds(exactBranch)).isEqualByComparingTo("1200.00");
        assertThat(originationCount(request.application())).isZero();
        mvc.perform(get(APPLICATIONS + "/" + request.application()).with(as(request.owner())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING_REVIEW"));
        var result = (Funded) postLoan(request, false);
        assertThat(result.net().value()).isEqualByComparingTo("1200");
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entry WHERE financial_transaction_id = :event")
                .param("event", result.eventId()).query(Long.class).single()).isEqualTo(4);
        assertThat(originationCount(request.application())).isOne();
    }

    @Test
    void separateApplicationsCannotSpendTheSameBranchFunds() throws Exception {
        UUID branch = lendingBranch("1200.00");
        var first = fundedApplication(branch, "0");
        var second = fundedApplication(branch, "0");
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                start.await(8, TimeUnit.SECONDS);
                return postLoan(first, false);
            });
            var b = pool.submit(() -> {
                start.await(8, TimeUnit.SECONDS);
                return postLoan(second, false);
            });
            assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                    .anyMatch(Funded.class::isInstance).anyMatch(InsufficientFunds.class::isInstance);
        }
        assertThat(originationCount(first.application()) + originationCount(second.application())).isOne();
        assertThat(branchFunds(branch)).isEqualByComparingTo("0");
    }

    @Test
    void invalidPartyAndOverflowCannotCommitAnyDisbursement() throws Exception {
        UUID branch = lendingBranch("1200.00");
        var request = fundedApplication(branch, "1");
        assertThatThrownBy(() -> postLoan(request, false, instruction -> new LoanDisbursementPosting.Instruction(
                instruction.applicationId(), instruction.loanId(), instruction.customerId(), branch, "Wrong branch name",
                instruction.destination(), instruction.principal(), instruction.fee(), instruction.requestedAt())))
                .hasStackTraceContaining("Loan disbursement parties do not reconcile");
        assertThat(originationCount(request.application())).isZero();
        assertThat(branchFunds(branch)).isEqualByComparingTo("1200");

        assertThatThrownBy(() -> postLoan(request, false, instruction -> new LoanDisbursementPosting.Instruction(
                instruction.applicationId(), instruction.loanId(), instruction.customerId(), branch, instruction.branchName(),
                instruction.destination(), Money.positive(new BigDecimal("1100")), new Money(new BigDecimal("11")),
                instruction.requestedAt())))
                .hasStackTraceContaining("Loan disbursement effects do not reconcile");
        assertThat(originationCount(request.application())).isZero();
        assertThat(branchFunds(branch)).isEqualByComparingTo("1200");

        assertThatThrownBy(() -> postLoan(request, false, instruction -> new LoanDisbursementPosting.Instruction(
                instruction.applicationId(), instruction.loanId(), instruction.customerId(), branch, instruction.branchName(),
                new LoanDisbursementPosting.Destination(request.account(), instruction.destination().number(),
                        new Money(new BigDecimal("99999999999999999.99"))),
                instruction.principal(), instruction.fee(), instruction.requestedAt())))
                .hasMessageContaining("financial position would exceed");
        assertThat(originationCount(request.application())).isZero();

        new TransactionTemplate(transactions).executeWithoutResult(tx ->
                accountAccess.lockOwnedAccount(request.owner(), request.account()).suspend(Duration.ofDays(1), NOW));
        assertThatThrownBy(() -> postLoan(request, false)).hasMessageContaining("requires an active account");
        assertThat(originationCount(request.application())).isZero();
        assertThat(branchFunds(branch)).isEqualByComparingTo("1200");
    }

    @Test
    void managerApprovalPostsOnceAndPublishesOwnerOnlyContractAndEmis() throws Exception {
        clock.set(Instant.parse("2028-01-31T15:00:00Z"));
        UUID branch = lendingBranch("1200.00");
        var request = fundedApplication(branch, "2.50", "12");
        var decision = json.createObjectNode().put("decision", "APPROVE");
        String reviewKey = key();
        String path = decisionPath(branch, request.application());
        var first = parse(mvc.perform(send(branchManager, path, decision, reviewKey)).andExpect(status().isOk())
                .andExpect(jsonPath("$.review.application.status").value("DISBURSED"))
                .andReturn().getResponse().getContentAsString());
        UUID loan = UUID.fromString(first.path("review").path("application").path("loanId").asString());
        assertThat(parse(mvc.perform(send(branchManager, path, decision, reviewKey)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString())).isEqualTo(first);
        mvc.perform(send(branchManager, path, decision.deepCopy().put("reason", "Changed"), reviewKey))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        mvc.perform(send(branchManager, path, decision, key())).andExpect(status().isConflict());
        assertThat(originationCount(request.application())).isOne();
        var owner = request.owner();
        var stranger = customer();
        String loanPath = "/api/v1/loans/" + loan;
        mvc.perform(get("/api/v1/loans").with(as(owner)).param("pageSize", "1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].loanId").value(loan.toString()));
        mvc.perform(get(loanPath + "/summary").with(as(stranger))).andExpect(status().isNotFound());
        mvc.perform(get(loanPath).with(as(admin))).andExpect(status().isForbidden());
        mvc.perform(get(loanPath + "/summary").with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.loan.emiPaymentAccountId").value(request.account().toString()))
                .andExpect(jsonPath("$.loan.netProceeds").value(1170))
                .andExpect(jsonPath("$.summary.installmentsRemaining").value(12))
                .andExpect(jsonPath("$.summary.earlyClosure.amount").value(1200));
        var firstEmi = parse(mvc.perform(get(loanPath + "/emis").with(as(owner)).param("pageSize", "1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].dueDate").value("2028-02-29"))
                .andExpect(jsonPath("$.content[0].firstAttemptAt").value("2028-02-29T03:30:00Z"))
                .andReturn().getResponse().getContentAsString()).path("content").get(0).path("emiId").asString();
        mvc.perform(get(loanPath + "/emis").with(as(owner)).param("pageSize", "1").param("page", "11"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].dueDate").value("2029-01-31"))
                .andExpect(jsonPath("$.content[0].remainingPrincipal").value(0));
        mvc.perform(get(loanPath + "/emis/" + firstEmi).with(as(owner))).andExpect(status().isOk());
        mvc.perform(get(loanPath + "/emis/" + firstEmi).with(as(stranger))).andExpect(status().isNotFound());
        String product = first.path("review").path("application").path("loanProductId").asString();
        mvc.perform(patch(PRODUCTS + "/" + product).with(as(admin)).header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":2,\"annualInterestRate\":24}"))
                .andExpect(status().isOk());
        clock.set(Instant.parse("2028-02-15T15:00:00Z"));
        mvc.perform(get(loanPath + "/summary").with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.loan.annualInterestRate").value(12))
                .andExpect(jsonPath("$.summary.earlyClosure.earnedUnpaidInterest").value(6.21))
                .andExpect(jsonPath("$.summary.earlyClosure.amount").value(1206.21));
        assertThatThrownBy(() -> jdbc.sql("UPDATE account SET status = 'SUSPENDED', suspended_until = updated_at + interval '1 day' WHERE id = :id")
                .param("id", request.account()).update()).hasStackTraceContaining("active loan needs an active EMI payment account");
        assertThat(jdbc.sql("""
                SELECT (SELECT balance FROM ledger_account WHERE account_code = 'LOAN_RECEIVABLES')
                    = (SELECT sum(outstanding_principal) FROM loan)
                """).query(Boolean.class).single()).isTrue();
    }

    @Test
    void recoveryRollsBackACommitFailureAndContinuesThroughSpringDispatch() throws Exception {
        Instant latest = jdbc.sql("SELECT max(updated_at) FROM ledger_account").query(OffsetDateTime.class).single().toInstant();
        Instant start = latest.isAfter(NOW) ? latest : NOW;
        clock.set(start);
        UUID branch = lendingBranch("1200.00");
        var first = fundedApplication(branch, "0");
        var second = fundedApplication(branch, "0");
        var revision = new ReviewRequest(Decision.APPROVE_WITH_DIFFERENT_AMOUNT, new BigDecimal("1000.00"), null);
        var firstOffer = reviews.decide(branchManager, branch, first.application(), revision, key())
                .review().application().review().offerId();
        var secondOffer = reviews.decide(branchManager, branch, second.application(), revision, key())
                .review().application().review().offerId();
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.LOAN_OFFER_REVISED, firstOffer, first.owner().userId());
        NotificationAssertions.expect(jdbc, NotificationType.LOAN_OFFER_REVISED, secondOffer, second.owner().userId());
        postLoan(fundedApplication(branch, "0"), false);
        UUID firstProof = acceptAwaitingFunds(first, firstOffer);
        clock.set(start.plusSeconds(1));
        UUID secondProof = acceptAwaitingFunds(second, secondOffer);
        clock.set(recoveryDue(first));
        assertThat(recovery.recover(() -> 45_000)).isPositive();
        clock.set(recoveryDue(second));
        assertThat(recovery.recover(() -> 45_000)).isPositive();
        assertThat(originationCount(first.application())).isZero();
        assertThat(originationCount(second.application())).isZero();
        var firstDue = recoveryDue(first);
        var secondDue = recoveryDue(second);
        assertThat(firstDue).isBefore(secondDue);
        clock.set(secondDue);
        grantBranchFunding(submitBranchFunding(branch, 2000), 2000);

        assertThat(recovery.recover(() -> 14_999)).isZero();
        assertThatThrownBy(() -> new TransactionTemplate(transactions)
                .execute(tx -> recovery.recover(() -> 45_000)))
                .hasMessage("Loan origination recovery must run outside a transaction");
        assertThat(recoveryDue(first)).isEqualTo(firstDue);
        assertThat(recoveryDue(second)).isEqualTo(secondDue);
        var before = recoveryPostingCounts();
        var handler = new ScheduledJobsHandler();
        ReflectionTestUtils.setField(handler, "applicationContext", context);
        var lambda = mock(Context.class);
        when(lambda.getRemainingTimeInMillis()).thenReturn(15_000);
        byte[] event = "{\"type\":\"LOAN_ORIGINATION_RECOVERY\"}".getBytes(StandardCharsets.UTF_8);
        var output = new ByteArrayOutputStream();
        jdbc.sql("""
                CREATE FUNCTION reject_first_recovery_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'Synthetic recovery commit rejection' USING ERRCODE = '23514';
                END;
                $$
                """).update();
        try {
            jdbc.sql("""
                    CREATE CONSTRAINT TRIGGER reject_first_recovery_commit
                    AFTER INSERT ON loan_origination DEFERRABLE INITIALLY DEFERRED
                    FOR EACH ROW WHEN (NEW.application_id = '%s')
                    EXECUTE FUNCTION reject_first_recovery_commit()
                    """.formatted(first.application())).update();
            assertThatThrownBy(() -> handler.handleRequest(new ByteArrayInputStream(event), output, lambda))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Loan origination recovery incomplete (failed candidates: 1)")
                    .hasNoCause();
        } finally {
            jdbc.sql("DROP FUNCTION reject_first_recovery_commit() CASCADE").update();
        }
        assertThat(output.size()).isZero();
        assertThat(recoveryDue(first)).isEqualTo(firstDue);
        assertThat(originationCount(first.application())).isZero();
        assertThat(originationCount(second.application())).isOne();
        assertThat(accountBalance(first.account())).isEqualByComparingTo("20");
        assertThat(accountBalance(second.account())).isEqualByComparingTo("1020");
        assertThat(branchFunds(branch)).isEqualByComparingTo("1000");
        assertRecoveryPostingDelta(before, 1);
        assertThat(proofStatus(firstProof)).isEqualTo("CONSUMED");
        assertThat(proofStatus(secondProof)).isEqualTo("CONSUMED");

        WakeFixture.dispatchDue(transactions, jdbc, clock, "LOAN_ORIGINATION_RECOVERY",
                () -> assertThat(recovery.recover(() -> 45_000)).isPositive());
        handler.handleRequest(new ByteArrayInputStream(event), output, lambda);
        assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo("null");
        assertThat(recovery.recover(() -> 45_000)).isZero();
        assertThat(originationCount(first.application())).isOne();
        assertThat(originationCount(second.application())).isOne();
        assertThat(accountBalance(first.account())).isEqualByComparingTo("1020");
        assertThat(accountBalance(second.account())).isEqualByComparingTo("1020");
        assertThat(branchFunds(branch)).isEqualByComparingTo("0");
        assertRecoveryPostingDelta(before, 2);
    }

    private UUID acceptAwaitingFunds(PostingFixture fixture, UUID offer) {
        String acceptanceKey = key();
        var acceptance = new OfferResponse(fixture.application(), offer, LoanOffers.Response.ACCEPT, fixture.account(), true);
        UUID proof = offers.startProof(fixture.owner(), acceptance, acceptanceKey, "127.0.0.1").challengeId();
        offers.verifyProof(fixture.owner(), acceptance, acceptanceKey, proof, CODE, "127.0.0.1");
        assertThat(offers.respond(fixture.owner(), acceptance, acceptanceKey, proof).status().name())
                .isEqualTo("ACCEPTED_AWAITING_FUNDS");
        return proof;
    }

    private Instant recoveryDue(PostingFixture fixture) {
        return jdbc.sql("""
                SELECT next_origination_attempt_at FROM loan_application WHERE id = :id AND status = 'ACCEPTED_AWAITING_FUNDS'
                """).param("id", fixture.application()).query(OffsetDateTime.class).single().toInstant();
    }

    private BigDecimal accountBalance(UUID account) {
        return jdbc.sql("SELECT balance FROM account WHERE id = :id").param("id", account).query(BigDecimal.class).single();
    }

    private RecoveryPostingCounts recoveryPostingCounts() {
        return jdbc.sql("""
                SELECT (SELECT count(*) FROM loan) AS contracts,
                       (SELECT count(*) FROM loan_emi) AS installments,
                       (SELECT count(*) FROM audit_log WHERE action = 'LOAN_DISBURSED') AS audits,
                       (SELECT count(*) FROM financial_transaction WHERE transaction_type = 'LOAN_DISBURSEMENT') AS postings,
                       (SELECT count(*) FROM ledger_entry e JOIN financial_transaction f ON f.id = e.financial_transaction_id
                          WHERE f.transaction_type = 'LOAN_DISBURSEMENT') AS entries
                """).query((row, index) -> new RecoveryPostingCounts(row.getLong("contracts"), row.getLong("installments"),
                row.getLong("audits"), row.getLong("postings"), row.getLong("entries"))).single();
    }

    private void assertRecoveryPostingDelta(RecoveryPostingCounts before, int funded) {
        assertThat(recoveryPostingCounts()).isEqualTo(new RecoveryPostingCounts(before.contracts() + funded,
                before.installments() + 12L * funded, before.audits() + funded,
                before.postings() + funded, before.entries() + 4L * funded));
    }

    private record RecoveryPostingCounts(long contracts, long installments, long audits, long postings, long entries) {}

    @Test
    void ordinaryShortageRequiresNewReviewWhileAcceptedOfferRecoversWithoutManager() throws Exception {
        UUID branch = lendingBranch("1200.00");
        var revised = fundedApplication(branch, "0");
        var changed = json.createObjectNode().put("decision", "APPROVE_WITH_DIFFERENT_AMOUNT").put("approvedAmount", 1000);
        var offer = parse(mvc.perform(send(branchManager, decisionPath(branch, revised.application()), changed, key()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.review.application.status").value("OFFER_PENDING"))
                .andReturn().getResponse().getContentAsString()).path("review").path("application").path("review").path("offerId").asString();
        String workQueue = "/api/v1/manager/branches/" + branch + "/work-queue";
        mvc.perform(get(workQueue).with(as(branchManager)).param("type", "LOAN_APPLICATION"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        assertThat(pending.latest(revised.owner(), NOW).items()).singleElement()
                .satisfies(item -> {
                    assertThat(item.requestId()).isEqualTo(revised.application());
                    assertThat(item.status()).isEqualTo("OFFER_PENDING");
                    assertThat(item.cancellationAllowed()).isFalse();
                });
        postLoan(fundedApplication(branch, "0"), false);
        var ordinary = fundedApplication(branch, "0");
        var approve = json.createObjectNode().put("decision", "APPROVE");
        String oldReviewKey = key();
        mvc.perform(send(branchManager, decisionPath(branch, ordinary.application()), approve, oldReviewKey))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INSUFFICIENT_BRANCH_FUNDS"));

        var owner = revised.owner();
        String responsePath = APPLICATIONS + "/" + revised.application() + "/offer-acceptance";
        var consent = json.createObjectNode().put("offerId", offer).put("accountId", revised.account().toString())
                .put("automaticEmiConsent", true);
        String acceptanceKey = key();
        var proof = proveChange(owner, responsePath, consent, acceptanceKey);
        var accept = consent.deepCopy().put("decision", "ACCEPT").put("verificationChallengeId", proof.toString());
        mvc.perform(send(owner, responsePath, accept, acceptanceKey)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED_AWAITING_FUNDS"));
        mvc.perform(get(workQueue).with(as(branchManager)).param("type", "LOAN_APPLICATION"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].requestId",
                        org.hamcrest.Matchers.contains(ordinary.application().toString())));
        var accepted = pending.latest(owner, NOW);
        assertThat(accepted.totalElements()).isOne();
        assertThat(accepted.items()).singleElement().satisfies(item -> {
            assertThat(item.requestId()).isEqualTo(revised.application());
            assertThat(item.status()).isEqualTo("ACCEPTED_AWAITING_FUNDS");
            assertThat(item.cancellationAllowed()).isFalse();
            assertThat(pending.latest(owner, item.validTill()).items()).isEmpty();
        });
        assertThat(proofStatus(proof)).isEqualTo("CONSUMED");
        assertThat(originationCount(revised.application())).isZero();
        assertThat(originationCount(ordinary.application())).isZero();

        new TransactionTemplate(transactions).executeWithoutResult(tx ->
                accountAccess.lockOwnedAccount(owner, revised.account()).suspend(Duration.ofDays(1), NOW));
        clock.set(NOW.plusSeconds(31));
        recovery.recover(() -> 45_000);
        mvc.perform(get(APPLICATIONS + "/" + revised.application()).with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.replacementRequired").value(true));
        UUID substitute = account(owner, AccountType.CURRENT, branch);
        String changePath = destinationPath(revised.application().toString());
        String mandateKey = key();
        var newMandate = destination(substitute);
        var mandateProof = proveChange(owner, changePath, newMandate, mandateKey);
        mvc.perform(change(owner, changePath, newMandate, mandateKey, mandateProof)).andExpect(status().isOk())
                .andExpect(jsonPath("$.replacementRequired").value(false));

        grantBranchFunding(submitBranchFunding(branch, 2200), 2200);
        assertThat(branchFunds(branch)).isEqualByComparingTo("2200");
        assertThat(originationCount(revised.application())).isZero();
        assertThat(originationCount(ordinary.application())).isZero();
        mvc.perform(get(APPLICATIONS + "/" + revised.application()).with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED_AWAITING_FUNDS"));
        mvc.perform(send(branchManager, decisionPath(branch, ordinary.application()), approve, oldReviewKey))
                .andExpect(status().isConflict());
        assertThat(originationCount(ordinary.application())).isZero();
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var worker = pool.submit(() -> {
                start.await(8, TimeUnit.SECONDS);
                return recovery.recover(() -> 45_000);
            });
            var retry = pool.submit(() -> raceOffer(start, owner, responsePath, accept, acceptanceKey));
            assertThat(worker.get(10, TimeUnit.SECONDS)).isPositive();
            assertThat(retry.get(10, TimeUnit.SECONDS)).isEqualTo(200);
        }
        mvc.perform(send(owner, responsePath, accept, acceptanceKey)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED_AWAITING_FUNDS"));
        mvc.perform(get(APPLICATIONS + "/" + revised.application()).with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISBURSED"))
                .andExpect(jsonPath("$.disbursementAccountId").value(substitute.toString()));
        recovery.recover(() -> 45_000);
        assertThat(originationCount(revised.application())).isOne();
        assertThat(pending.latest(owner, NOW.plusSeconds(31)).items()).isEmpty();
        assertThat(branchFunds(branch)).isEqualByComparingTo("1200");
        mvc.perform(send(branchManager, decisionPath(branch, ordinary.application()), approve, key()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.review.application.status").value("DISBURSED"));
    }

    @Test
    void movesTheSelectedDisbursementAccountWithAnApprovedOfferAndRequiresFreshAcceptanceProof() throws Exception {
        UUID source = lendingBranch("1200.00");
        var incoming = actor(UserRole.MANAGER);
        UUID target = lendingBranch("1200.00", incoming);
        var fixture = fundedApplication(source, "0");
        UUID other = account(fixture.owner(), AccountType.CURRENT, source);
        String decisionKey = key();
        var change = json.createObjectNode().put("decision", "APPROVE_WITH_DIFFERENT_AMOUNT").put("approvedAmount", 1000);
        mvc.perform(send(branchManager, decisionPath(source, fixture.application()), change, decisionKey))
                .andExpect(status().isOk());
        String path = APPLICATIONS + "/" + fixture.application();
        var before = parse(mvc.perform(get(path).with(as(fixture.owner()))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        String offer = before.at("/review/offerId").asString();
        var consent = json.createObjectNode().put("offerId", offer).put("accountId", fixture.account().toString())
                .put("automaticEmiConsent", true);
        String acceptanceKey = key();
        clock.set(NOW.plusSeconds(1798));
        UUID oldProof = proveChange(fixture.owner(), path + "/offer-acceptance", consent, acceptanceKey);
        assertThat(moveApprovedAccount(fixture.owner(), fixture.account(), source, target, incoming, clock::set).status().name())
                .isEqualTo("COMPLETED");
        assertThat(jdbc.sql("SELECT branch_id FROM account WHERE id = :id").param("id", other).query(UUID.class).single())
                .isEqualTo(source);
        mvc.perform(get(path).with(as(fixture.owner()))).andExpect(status().isOk())
                .andExpect(jsonPath("$.branchId").value(target.toString()))
                .andExpect(jsonPath("$.review.offerId").value(offer))
                .andExpect(jsonPath("$.validTill").value(before.path("validTill").asString()));
        mvc.perform(send(branchManager, decisionPath(source, fixture.application()), change, decisionKey))
                .andExpect(status().isNotFound());
        String review = "/api/v1/manager/branches/" + target + "/loan-applications/" + fixture.application();
        mvc.perform(get(review).with(as(incoming))).andExpect(status().isOk())
                .andExpect(jsonPath("$.review.application.status").value("OFFER_PENDING"));
        var accept = consent.deepCopy().put("decision", "ACCEPT").put("verificationChallengeId", oldProof.toString());
        mvc.perform(send(fixture.owner(), path + "/offer-acceptance", accept, acceptanceKey)).andExpect(status().isForbidden());
        assertThat(proofStatus(oldProof)).isEqualTo("VERIFIED");
        UUID renewed = proveChange(fixture.owner(), path + "/offer-acceptance", consent, acceptanceKey);
        mvc.perform(send(fixture.owner(), path + "/offer-acceptance",
                accept.put("verificationChallengeId", renewed.toString()), acceptanceKey))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DISBURSED"));
        assertThat(jdbc.sql("""
                SELECT servicing_branch_id FROM loan WHERE disbursement_account_id = :account
                """).param("account", fixture.account()).query(UUID.class).single()).isEqualTo(target);
    }

    @Test
    void simultaneousOfferResponsesHaveOneWinnerAndConsumeOnlyTheWinningProof() throws Exception {
        UUID branch = lendingBranch("1200.00");
        var fixture = fundedApplication(branch, "0");
        var changed = json.createObjectNode().put("decision", "APPROVE_WITH_DIFFERENT_AMOUNT").put("approvedAmount", 1000);
        var offer = parse(mvc.perform(send(branchManager, decisionPath(branch, fixture.application()), changed, key()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.review.application.review.offerAmounts.netProceeds").value(1000))
                .andReturn().getResponse().getContentAsString()).path("review").path("application").path("review").path("offerId").asString();
        String path = APPLICATIONS + "/" + fixture.application() + "/offer-acceptance";
        String acceptKey = key();
        String declineKey = key();
        var mandate = json.createObjectNode().put("offerId", offer).put("accountId", fixture.account().toString())
                .put("automaticEmiConsent", true);
        UUID proof = proveChange(fixture.owner(), path, mandate, acceptKey);
        var accept = mandate.deepCopy().put("decision", "ACCEPT").put("verificationChallengeId", proof.toString());
        var decline = json.createObjectNode().put("decision", "DECLINE").put("offerId", offer);
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var accepted = pool.submit(() -> raceOffer(start, fixture.owner(), path, accept, acceptKey));
            var declined = pool.submit(() -> raceOffer(start, fixture.owner(), path, decline, declineKey));
            int acceptStatus = accepted.get(10, TimeUnit.SECONDS);
            assertThat(List.of(acceptStatus, declined.get(10, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
            assertThat(originationCount(fixture.application())).isEqualTo(acceptStatus == 200 ? 1 : 0);
            assertThat(proofStatus(proof)).isEqualTo(acceptStatus == 200 ? "CONSUMED" : "VERIFIED");
        }
    }

    private int raceOffer(CyclicBarrier start, Actor owner, String path, ObjectNode body, String key) throws Exception {
        start.await(8, TimeUnit.SECONDS);
        return mvc.perform(send(owner, path, body, key)).andReturn().getResponse().getStatus();
    }

    @Test
    void branchFundingAndLoanSpendingSerializeOnTheSameFinancialPosition() throws Exception {
        // Earlier cases can post beyond NOW. Start this application inside the journal's current timeline.
        Instant latestPosting = jdbc.sql("SELECT max(updated_at) FROM ledger_account")
                .query(OffsetDateTime.class).single().toInstant();
        clock.set(latestPosting.isAfter(NOW) ? latestPosting : NOW);
        UUID branch = lendingBranch("1200.00");
        UUID request = submitBranchFunding(branch, 50);
        var loan = fundedApplication(branch, "0");
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var grant = pool.submit(() -> {
                start.await(8, TimeUnit.SECONDS);
                grantBranchFunding(request, 50);
                return true;
            });
            var disbursement = pool.submit(() -> {
                start.await(8, TimeUnit.SECONDS);
                return mvc.perform(send(branchManager, decisionPath(branch, loan.application()),
                        json.createObjectNode().put("decision", "APPROVE"), key()))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.review.application.status").value("DISBURSED"));
            });
            assertThat(grant.get(10, TimeUnit.SECONDS)).isTrue();
            disbursement.get(10, TimeUnit.SECONDS);
        }
        assertThat(originationCount(loan.application())).isOne();
        assertThat(branchFunds(branch)).isEqualByComparingTo("50");
    }

    private UUID submitBranchFunding(UUID branch, int amount) throws Exception {
        var response = mvc.perform(send(branchManager, "/api/v1/manager/branches/" + branch + "/funding-requests",
                json.createObjectNode().put("requestedAmount", amount), key()))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return UUID.fromString(parse(response).path("requestId").asString());
    }

    private void grantBranchFunding(UUID request, int amount) throws Exception {
        mvc.perform(send(admin, "/api/v1/admin/funding-requests/" + request + "/decision",
                json.createObjectNode().put("decision", "APPROVE").put("approvedAmount", amount), key()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
    }

    private static String decisionPath(UUID branch, UUID application) {
        return "/api/v1/manager/branches/" + branch + "/loan-applications/" + application + "/decision";
    }

    private UUID lendingBranch(String funding) {
        return lendingBranch(funding, branchManager);
    }

    private UUID lendingBranch(String funding, Actor manager) {
        jdbc.sql("UPDATE bank_configuration SET initial_branch_funding = :funding WHERE id = 1")
                .param("funding", new BigDecimal(funding)).update();
        try {
            return createBranchFor(manager);
        } finally {
            jdbc.sql("UPDATE bank_configuration SET initial_branch_funding = 5 WHERE id = 1").update();
        }
    }

    private PostingFixture fundedApplication(UUID atBranch, String feeRate) throws Exception {
        return fundedApplication(atBranch, feeRate, "0");
    }

    private PostingFixture fundedApplication(UUID atBranch, String feeRate, String interestRate) throws Exception {
        var owner = customer();
        UUID destination = account(owner, AccountType.SAVINGS, atBranch);
        UUID product = product(18, 100, 50);
        mvc.perform(patch(PRODUCTS + "/" + product).with(as(admin)).header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\":1,\"processingFeeRate\":%s,\"annualInterestRate\":%s}"
                                .formatted(feeRate, interestRate)))
                .andExpect(status().isOk());
        var body = submission(product, atBranch).put("previewedProductVersion", 2)
                .put("disbursementAccountId", destination.toString()).put("automaticEmiConsent", true);
        String submissionKey = key();
        UUID proof = proveSubmission(owner, body, submissionKey);
        UUID application = UUID.fromString(create(owner, body.put("verificationChallengeId", proof.toString()), submissionKey)
                .path("applicationId").asString());
        return new PostingFixture(owner, atBranch, application, destination,
                new Money(new BigDecimal("1200").multiply(new BigDecimal(feeRate)).movePointLeft(2)
                        .setScale(2, java.math.RoundingMode.HALF_UP)));
    }

    private LoanDisbursementPosting.Outcome postLoan(PostingFixture request, boolean failAudit) {
        return postLoan(request, failAudit, UnaryOperator.identity());
    }

    private LoanDisbursementPosting.Outcome postLoan(PostingFixture request, boolean failAudit,
                                                      UnaryOperator<LoanDisbursementPosting.Instruction> prepare) {
        return new TransactionTemplate(transactions).execute(tx -> {
            UUID owner = accountAccess.lockCustomer(request.owner());
            var application = applications.lockOwned(request.application(), owner).orElseThrow();
            var destination = accountAccess.lockOwnedAccount(owner, request.account());
            String name = jdbc.sql("SELECT name FROM branch WHERE id = :branch").param("branch", request.branch())
                    .query(String.class).single();
            var target = new LoanDisbursementPosting.Destination(destination.getId(), destination.getAccountNumber(), destination.balance());
            var instruction = prepare.apply(new LoanDisbursementPosting.Instruction(request.application(), UUID.randomUUID(), owner,
                    request.branch(), name, target, Money.positive(new BigDecimal("1200.00")), request.fee(), clock.instant()));
            if (failAudit) {
                var auditTarget = (AuditRecorder) AopTestUtils.getUltimateTargetObject(audit);
                doThrow(new IllegalStateException("Injected disbursement audit failure")).doCallRealMethod().when(auditTarget)
                        .recordSystemEvent(eq("LOAN_DISBURSED"), eq("LOAN"), eq(instruction.loanId().toString()));
            }
            var result = posting.post(instruction, event -> {
                application.disburse(instruction.loanId(), branchManager.employeeId(), null, event.time());
                accountAccess.creditLoanProceeds(owner, destination.getId(), event.net(), event.time());
                contracts.issue(application, applicationReads.frozenTerms(application.getLoanProductId(), application.getProductVersion()),
                        application.getRequestedAmount(), event);
            });
            if (result instanceof Funded) {
                audit.recordSystemEvent("LOAN_DISBURSED", "LOAN", instruction.loanId().toString());
            }
            return result;
        });
    }

    private BigDecimal branchFunds(UUID branchId) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = :code")
                .param("code", "BRANCH_FUNDS:" + branchId).query(BigDecimal.class).single();
    }

    private long originationCount(UUID application) {
        return jdbc.sql("SELECT count(*) FROM loan_origination WHERE application_id = :id")
                .param("id", application).query(Long.class).single();
    }

    private record PostingFixture(Actor owner, UUID branch, UUID application, UUID account, Money fee) {}

    @Test
    void policyEditsDoNotExtendExistingRequests() throws Exception {
        var owner = customer();
        zeroBalanceAccount(owner);
        UUID product = product(18, 100, 50);
        var original = create(owner, submission(product, branch), key());
        String id = original.path("applicationId").asString();
        String policy = "/api/v1/admin/configuration/settings/loanValidityPolicy";
        long version = parse(mvc.perform(get(policy).with(as(admin))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("version").asLong();
        updatePolicy(policy, version, 90);
        try {
            clock.set(NOW.plus(Duration.ofDays(14)));
            expiry.removeExpiredBatch();
            assertThat(applicationExists(id)).isFalse();
            var later = create(owner, submission(product, branch), key());
            assertThat(later.path("validTill").asString()).isEqualTo(clock.instant().plus(Duration.ofDays(90)).toString());
        } finally {
            updatePolicy(policy, version + 1, 14);
        }
    }

    private void updatePolicy(String path, long version, int days) throws Exception {
        mvc.perform(patch(path).with(as(admin)).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", key())
                .content("""
                        {"expectedVersion":%d,"reason":"Simulated loan validity test",
                         "value":{"applicationValidityDays":%d,"revisedOfferValidityDays":7}}
                        """.formatted(version, days))).andExpect(status().isOk());
    }

    private boolean applicationExists(String id) {
        return jdbc.sql("SELECT EXISTS (SELECT FROM loan_application WHERE id = cast(:id as uuid))")
                .param("id", id).query(Boolean.class).single();
    }

    private int raceChange(CyclicBarrier start, Actor owner, String path, ObjectNode body, String key, UUID proof) throws Exception {
        start.await(8, TimeUnit.SECONDS);
        return mvc.perform(change(owner, path, body, key, proof)).andReturn().getResponse().getStatus();
    }

    private String proofStatus(UUID reference) {
        return jdbc.sql("SELECT status FROM otp_challenge WHERE challenge_reference = :id").param("id", reference)
                .query(String.class).single();
    }

    private UUID proveChange(Actor owner, String path, ObjectNode body, String key) throws Exception {
        var challenge = parse(mvc.perform(send(owner, path + "/challenges", body, key)).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString());
        UUID reference = UUID.fromString(challenge.path("challengeId").asString());
        mvc.perform(send(owner, path + "/challenges/" + reference + "/verify", body.deepCopy().put("code", CODE), key))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"));
        return reference;
    }

    private static String destinationPath(String id) {
        return APPLICATIONS + "/" + id + "/disbursement-account";
    }

    private ObjectNode destination(UUID account) {
        return json.createObjectNode().put("accountId", account.toString()).put("automaticEmiConsent", true);
    }

    private static MockHttpServletRequestBuilder change(Actor owner, String path, ObjectNode body, String key, UUID proof) {
        ObjectNode payload = body.deepCopy();
        if (proof != null) {
            payload.put("verificationChallengeId", proof.toString());
        }
        return put(path).with(as(owner)).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", key)
                .content(payload.toString());
    }

    protected UUID proveSubmission(Actor owner, ObjectNode body, String key) throws Exception {
        var challenge = parse(mvc.perform(send(owner, SUBMISSION_PROOF, body, key)).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString());
        UUID reference = UUID.fromString(challenge.path("challengeId").asString());
        try (var client = HttpClient.newHttpClient()) {
            URI latest = URI.create("http://" + mail.getHost() + ":" + mail.getMappedPort(8025) + "/api/v1/message/latest/raw");
            var delivered = client.send(HttpRequest.newBuilder(latest).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(delivered.statusCode()).isEqualTo(200);
            assertThat(delivered.body()).contains(CODE);
        }
        mvc.perform(send(owner, SUBMISSION_PROOF + "/" + reference + "/verify", body.deepCopy().put("code", CODE), key))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"));
        return reference;
    }

    private int race(CyclicBarrier start, Actor owner, ObjectNode body, String key) throws Exception {
        start.await(10, TimeUnit.SECONDS);
        return mvc.perform(send(owner, APPLICATIONS, body, key)).andReturn().getResponse().getStatus();
    }

    private void duplicate(UUID existing) {
        jdbc.sql("""
                INSERT INTO loan_application (id, customer_id, loan_product_id, product_version, validity_policy_version,
                    branch_id, requested_amount, requested_tenure_months, submitted_age, submitted_trust_score,
                    status, created_at, updated_at, valid_till)
                SELECT gen_random_uuid(), customer_id, loan_product_id, product_version, validity_policy_version,
                    branch_id, requested_amount, requested_tenure_months, submitted_age, submitted_trust_score,
                    status, created_at, updated_at, valid_till FROM loan_application WHERE id = :id
                """).param("id", existing).update();
    }

    protected Actor customer() {
        var owner = actor(UserRole.CUSTOMER);
        UUID id = customerId(owner);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> scores.initialize(id));
        return owner;
    }

    protected UUID customerId(Actor owner) {
        return jdbc.sql("SELECT id FROM customer WHERE user_account_id = :id").param("id", owner.userId())
                .query(UUID.class).single();
    }

    protected UUID product(int minimumAge, int maximumAge, int score) throws Exception {
        String code = "TEST-" + key();
        String body = """
                {"code":"%s","name":"Test","active":true,"minimumAmount":1,"maximumAmount":100000,
                 "annualInterestRate":0,"minimumTenureMonths":1,"maximumTenureMonths":36,
                 "minimumAge":%d,"maximumAge":%d,"minimumTrustScore":%d}
                """.formatted(code, minimumAge, maximumAge, score);
        var result = mvc.perform(post(PRODUCTS).with(as(admin)).contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", key()).content(body)).andExpect(status().isCreated()).andReturn();
        return UUID.fromString(parse(result.getResponse().getContentAsString()).path("productId").asString());
    }

    protected ObjectNode submission(UUID product, UUID branch) {
        return json.createObjectNode().put("loanProductId", product.toString()).put("branchId", branch.toString())
                .put("requestedAmount", 1200).put("requestedTenureMonths", 12).put("previewedProductVersion", 1);
    }

    protected JsonNode create(Actor owner, ObjectNode body, String key) throws Exception {
        return parse(mvc.perform(send(owner, APPLICATIONS, body, key)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }

    protected static RequestPostProcessor as(Actor actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    protected static MockHttpServletRequestBuilder send(Actor owner, String path, ObjectNode body, String key) {
        return post(path).with(as(owner)).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", key)
                .content(body.toString());
    }

    protected JsonNode parse(String body) {
        return json.readTree(body);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class LoanTestConfiguration {
        private static final String SMTP_TIMEOUT_MILLIS = "15000";

        @Bean @ServiceConnection(name = "redis")
        GenericContainer<?> loanRedis() {
            return new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);
        }

        @Bean
        GenericContainer<?> loanMail() {
            return new GenericContainer<>("axllent/mailpit:v1.33.1").withExposedPorts(1025, 8025)
                    .waitingFor(Wait.forHttp("/readyz").forPort(8025).forStatusCode(200));
        }

        @Bean
        JavaMailSenderImpl loanMailSender(@Qualifier("loanMail") GenericContainer<?> container) {
            String host = container.getHost();
            int port = container.getMappedPort(1025);
            awaitSmtpGreeting(host, port);

            var sender = new JavaMailSenderImpl();
            sender.setHost(host);
            sender.setPort(port);
            var properties = sender.getJavaMailProperties();
            properties.setProperty("mail.smtp.connectiontimeout", SMTP_TIMEOUT_MILLIS);
            properties.setProperty("mail.smtp.timeout", SMTP_TIMEOUT_MILLIS);
            properties.setProperty("mail.smtp.writetimeout", SMTP_TIMEOUT_MILLIS);
            return sender;
        }

        private static void awaitSmtpGreeting(String host, int port) {
            // HTTP readiness can precede an SMTP greeting on the mapped port.
            await("Loan Mailpit SMTP greeting")
                    .atMost(Duration.ofSeconds(30))
                    .ignoreException(IOException.class)
                    .until(() -> {
                        try (var socket = new Socket()) {
                            socket.connect(new InetSocketAddress(host, port), 1000);
                            socket.setSoTimeout(1000);
                            var response = new BufferedReader(new InputStreamReader(
                                    socket.getInputStream(), StandardCharsets.US_ASCII));
                            String greeting = response.readLine();
                            return greeting != null && greeting.startsWith("220 ");
                        }
                    });
        }

        @Bean @Primary
        TestClock loanClock() {
            return new TestClock();
        }
    }

    static class TestClock extends Clock {
        private final AtomicReference<Instant> time = new AtomicReference<>(NOW);

        void set(Instant instant) { time.set(instant); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return time.get(); }
    }
}
