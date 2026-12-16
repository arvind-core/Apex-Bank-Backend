package com.apexbank.modules.loan.api;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.trustscore.application.initialization.TrustScoreInitializationService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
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
import org.springframework.dao.DataIntegrityViolationException;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.organization.http-enabled=true",
        "apexbank.account.http-enabled=true",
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

    @Autowired @Qualifier("loanMail") private GenericContainer<?> mail;
    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private TestClock clock;
    @Autowired private TrustScoreInitializationService scores;
    @Autowired private DataSource dataSource;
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

    @BeforeEach
    void prepare() {
        clock.set(NOW);
        jdbc.sql("UPDATE bank_configuration SET initial_trust_score = 50 WHERE id = 1").update();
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
                jdbc.sql("UPDATE account SET branch_id = :branch WHERE id = :id")
                        .param("branch", otherBranch).param("id", account).update();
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
            var sender = new JavaMailSenderImpl();
            sender.setHost(container.getHost());
            sender.setPort(container.getMappedPort(1025));
            sender.getJavaMailProperties().setProperty("mail.smtp.timeout", "5000");
            sender.getJavaMailProperties().setProperty("mail.smtp.connectiontimeout", "5000");
            return sender;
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
