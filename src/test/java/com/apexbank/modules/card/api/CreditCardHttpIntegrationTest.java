package com.apexbank.modules.card.api;

import com.apexbank.shared.security.ProductionHttpFixture;
import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.account.application.scheduled.CreditCardMaintenanceRequested;
import com.apexbank.modules.card.application.CreditCardMaintenance;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.application.CreditCardExpiry;
import com.apexbank.modules.card.application.CreditCardBilling;
import com.apexbank.modules.card.application.CreditCardPayments;
import com.apexbank.modules.card.application.CreditCardRewards;
import com.apexbank.modules.card.domain.CreditCardBillingCycle;
import com.apexbank.modules.card.application.DebitCardSecurity;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.configuration.domain.CreditCardPolicy;
import com.apexbank.modules.configuration.domain.TrustScorePolicy;
import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.organization.application.configuration.ManageDebitCardConfiguration;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.modules.organization.application.decommission.BranchDecommissionExecution;
import com.apexbank.modules.organization.application.decommission.BranchDecommissioning;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard.Dates;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Status;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Type;
import java.math.BigDecimal;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.finance.central-ledger.http-enabled=true",
        "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.organization.http-enabled=true",
        "apexbank.account.http-enabled=true",
        "apexbank.customer.profile.http-enabled=true",
        "server.forward-headers-strategy=none",
        "apexbank.account.opening-retention=PT1H",
        "apexbank.auth.jwt.enabled=true",
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.session.enabled=true",
        "apexbank.auth.session.rate-limit.max-requests=30",
        "apexbank.auth.session.rate-limit.window=PT1M",
        "apexbank.card.number-reveal.enabled=true",
        "apexbank.card.cvv-reveal.enabled=true",
        "apexbank.card.cvv-reveal.active-key-version=1",
        "apexbank.auth.otp.rate-limit.issue-identity.max-requests=12",
        "apexbank.auth.otp.rate-limit.issue-ip.max-requests=200",
        "apexbank.auth.otp.rate-limit.verify-ip.max-requests=200",
        "spring.datasource.hikari.maximum-pool-size=4",
        "apexbank.upi.bank-suffix=credit.test"
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, DebitCardHttpIntegrationTest.RedisInfrastructure.class, CreditCardHttpIntegrationTest.BillingClock.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CreditCardHttpIntegrationTest extends DebitCardFixtures {
    private static final String APPLICATIONS = "/api/v1/credit-card-applications";
    private static final String CARDS = "/api/v1/credit-cards";
    private static final Pattern OTP_CODE = Pattern.compile("verification code is: ([0-9]{4,8})");
    private final Map<String, String> codes = new ConcurrentHashMap<>();

    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired private BranchDecommissioning decommission;
    @Autowired private BranchDecommissionExecution decommissioning;
    @Autowired private MockMvc mvc;
    @Autowired private TokenOperations tokens;
    @Autowired private JsonMapper json;
    @Autowired private ManageDebitCardConfiguration adminSettings;
    @Autowired private BankConfigurationService configuration;
    @Autowired private CreditCardExpiry expiry;
    @Autowired private CreditCardMaintenance maintenance;
    @Autowired private CreditCardBilling billing;
    @Autowired private CreditCardPayments payments;
    @Autowired private CreditCardRewards rewards;
    @Autowired private DebitCardSecurity cardSecurity;
    @Autowired private InjectCentralFunds centralFunds;
    @Autowired private AdjustableClock clock;
    @Autowired private ReadFinancialDashboard financialDashboard;
    @Autowired private DataSource dataSource;
    @Autowired @Qualifier("debitCardRedis") private GenericContainer<?> redis;
    @MockitoBean private EmailSender email;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator otpGenerator;

    @DynamicPropertySource
    static void secrets(DynamicPropertyRegistry properties) {
        for (var name : List.of("apexbank.auth.jwt.access-signing-key", "apexbank.auth.jwt.refresh-signing-key",
                "apexbank.auth.otp.hmac-key", "apexbank.card.debit.encryption-key", "apexbank.card.debit.fingerprint-key",
                "apexbank.card.debit.pin-pepper", "apexbank.auth.session.rate-limit.hmac-key")) {
            byte[] bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
            String encoded = Base64.getEncoder().encodeToString(bytes);
            properties.add(name, () -> encoded);
        }
        byte[] cvvKey = new byte[32];
        new SecureRandom().nextBytes(cvvKey);
        String mapping = "1:" + Base64.getEncoder().encodeToString(cvvKey);
        properties.add("apexbank.card.cvv-reveal.derivation-keys", () -> mapping);
    }

    @BeforeEach
    void configure() {
        setPolicy(false, true);
        codes.clear();
        doAnswer(invocation -> {
            var code = OTP_CODE.matcher(invocation.getArgument(2, String.class));
            if (code.find()) {
                codes.put(invocation.getArgument(0), code.group(1));
            }
            return null;
        }).when(email).send(anyString(), anyString(), anyString());
    }

    @Test
    void creditRevealsAreIndependentAndCorruptCiphertextLeavesTheProofRetryable() throws Exception {
        clock.moveTo(Instant.now());
        var owner = customerInBranch(75);
        UUID card = activeCard(owner);
        String base = CARDS + "/" + card;
        String access = "Bearer " + tokens.issueCustomerSessionAccessToken(owner.userId(),
                tokens.issueRefreshToken(owner.userId(), persistedAuthRevision(owner)).tokenValue()).tokenValue();
        mvc.perform(get(base).header(HttpHeaders.AUTHORIZATION, access)).andExpect(status().isOk())
                .andExpect(jsonPath("$.cvvRevealAvailable").value(true)).andExpect(jsonPath("$.numberRevealAvailable").value(true))
                .andExpect(jsonPath("$.automaticPaymentAccountId").doesNotExist());

        String path = base + "/number-reveal";
        var proof = creditRevealProof(owner, access, path);
        byte[] original = jdbc.sql("SELECT number_ciphertext FROM credit_card WHERE id = :id").param("id", card)
                .query(byte[].class).single();
        byte[] corrupt = original.clone();
        corrupt[44] ^= 1;
        jdbc.sql("UPDATE credit_card SET number_ciphertext = :number WHERE id = :id")
                .param("number", corrupt).param("id", card).update();
        mvc.perform(withBody(post(path), proof).header(HttpHeaders.AUTHORIZATION, access))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("CARD_REVEAL_UNAVAILABLE"))
                .andExpect(jsonPath("$.cardNumber").doesNotExist());

        // CVV uses only immutable identity and the assigned key, even while the number ciphertext is corrupt.
        String cvvPath = base + "/cvv-reveal";
        var cvv = body(mvc.perform(withBody(post(cvvPath), creditRevealProof(owner, access, cvvPath))
                .header(HttpHeaders.AUTHORIZATION, access)).andExpect(status().isOk()).andReturn());
        assertThat(cvv.propertyNames()).containsExactlyInAnyOrder("cvv", "displayDurationSeconds");
        assertThat(cvv.get("cvv").asString().matches("[0-9]{3}")).isTrue();
        assertThat(cvv.get("displayDurationSeconds").asInt()).isEqualTo(30);

        jdbc.sql("UPDATE credit_card SET number_ciphertext = :number WHERE id = :id")
                .param("number", original).param("id", card).update();
        var number = body(ProductionHttpFixture.proxy(mvc).perform(withBody(post(path), proof).header(HttpHeaders.AUTHORIZATION, access))
                .andExpect(status().isOk()).andReturn());
        assertThat(number.propertyNames()).containsExactlyInAnyOrder("cardNumber", "displayDurationSeconds");
        assertThat(number.get("cardNumber").asString().matches("0[0-9]{15}")).isTrue();
        assertThat(number.get("displayDurationSeconds").asInt()).isEqualTo(30);
        assertThat(audits(card, "CREDIT_CARD_NUMBER_REVEALED")).isEqualTo(1);
        assertThat(audits(card, "CREDIT_CARD_CVV_REVEALED")).isEqualTo(1);
        mvc.perform(withBody(post(path), proof).header(HttpHeaders.AUTHORIZATION, access)).andExpect(status().isConflict());
    }

    @ParameterizedTest
    @ValueSource(strings = {"number-reveal", "cvv-reveal"})
    void creditChallengePreservesIssuedLengthAndAttemptCountThroughResend(String operation) throws Exception {
        clock.moveTo(Instant.now());
        var owner = customerInBranch(75);
        UUID card = activeCard(owner);
        String path = CARDS + "/" + card + "/" + operation;
        String access = "Bearer " + tokens.issueCustomerSessionAccessToken(owner.userId(),
                tokens.issueRefreshToken(owner.userId(), persistedAuthRevision(owner)).tokenValue()).tokenValue();
        var start = Map.of("requestId", UUID.randomUUID());
        int originalLength = jdbc.sql("SELECT otp_length FROM bank_configuration WHERE id = 1").query(Integer.class).single();
        jdbc.sql("UPDATE bank_configuration SET otp_length = 4 WHERE id = 1").update();
        org.mockito.Mockito.doReturn("0123", "0456").when(otpGenerator).generate(4);
        try {
            var pending = body(mvc.perform(withBody(post(path), start).header(HttpHeaders.AUTHORIZATION, access))
                    .andExpect(status().isAccepted()).andExpect(jsonPath("$.codeLength").value(4)).andReturn());
            String old = takeCode(owner);
            String challenge = pending.get("challengeId").asString();
            String verify = path + "/challenges/" + challenge + "/verify";
            mvc.perform(withBody(post(verify), Map.of("code", "synthetic-invalid"))
                    .header(HttpHeaders.AUTHORIZATION, access)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
            mvc.perform(withBody(post(verify), Map.of("code", "0000")).header(HttpHeaders.AUTHORIZATION, access))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OTP"));

            Instant cooldown = Instant.parse(pending.get("resendAvailableAt").asString());
            clock.freeze(cooldown.minusMillis(1));
            mvc.perform(withBody(post(path), start).header(HttpHeaders.AUTHORIZATION, access))
                    .andExpect(status().isAccepted()).andExpect(jsonPath("$.serverTime").isString());
            assertThat(codes).isEmpty();

            clock.freeze(cooldown);
            var rotated = body(mvc.perform(withBody(post(path), start).header(HttpHeaders.AUTHORIZATION, access))
                    .andExpect(status().isAccepted()).andReturn());
            String fresh = takeCode(owner);
            assertThat(rotated.get("challengeId")).isEqualTo(pending.get("challengeId"));
            assertThat(rotated.get("expiresAt")).isEqualTo(pending.get("expiresAt"));
            assertThat(Instant.parse(rotated.get("serverTime").asString())).isEqualTo(cooldown);
            assertThat(old.startsWith("0") && fresh.startsWith("0") && !old.equals(fresh)).isTrue();
            assertThat(jdbc.sql("SELECT attempt_count FROM otp_challenge WHERE challenge_reference = :id")
                    .param("id", UUID.fromString(challenge)).query(Integer.class).single()).isOne();
            mvc.perform(withBody(post(verify), Map.of("code", old)).header(HttpHeaders.AUTHORIZATION, access))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OTP"));
            var verified = body(mvc.perform(withBody(post(verify), Map.of("code", fresh))
                    .header(HttpHeaders.AUTHORIZATION, access)).andExpect(status().isOk()).andReturn());
            assertThat(verified.get("expiresAt")).isEqualTo(verified.get("consumptionExpiresAt"));
            clock.freeze(Instant.parse(verified.get("consumptionExpiresAt").asString()));
            mvc.perform(withBody(post(path), Map.of("requestId", start.get("requestId"), "verificationChallengeId", challenge))
                    .header(HttpHeaders.AUTHORIZATION, access)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("CARD_REVEAL_AUTHENTICATION_REQUIRED"));
        } finally {
            clock.moveTo(Instant.now());
            jdbc.sql("UPDATE bank_configuration SET otp_length = :length WHERE id = 1")
                    .param("length", originalLength).update();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ISSUED", "BLOCKED", "EXPIRED_BY_TIME", "CLOSED"})
    void creditRevealRequiresAnActivatedActiveUnexpiredCard(String state) throws Exception {
        clock.moveTo(Instant.now());
        var owner = customerInBranch(75);
        UUID card = "ISSUED".equals(state) ? issue(owner) : activeCard(owner);
        if ("EXPIRED_BY_TIME".equals(state)) {
            jdbc.sql("UPDATE credit_card SET expires_at = activated_at + interval '1 microsecond' WHERE id = :id")
                    .param("id", card).update();
        } else if (!"ISSUED".equals(state)) {
            jdbc.sql("UPDATE credit_card SET status = :status WHERE id = :id")
                    .param("status", state).param("id", card).update();
        }
        String access = "Bearer " + tokens.issueCustomerSessionAccessToken(owner.userId(),
                tokens.issueRefreshToken(owner.userId(), persistedAuthRevision(owner)).tokenValue()).tokenValue();
        String detail = CARDS + "/" + card;
        mvc.perform(get(detail).header(HttpHeaders.AUTHORIZATION, access)).andExpect(status().isOk())
                .andExpect(jsonPath("$.numberRevealAvailable").value(false))
                .andExpect(jsonPath("$.cvvRevealAvailable").value(false));
        for (String field : List.of("/number-reveal", "/cvv-reveal")) {
            mvc.perform(withBody(post(detail + field), Map.of("requestId", UUID.randomUUID()))
                    .header(HttpHeaders.AUTHORIZATION, access))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CARD_REVEAL_NOT_ALLOWED"));
        }
    }

    private Map<String, ?> creditRevealProof(Actor owner, String access, String path) throws Exception {
        UUID request = UUID.randomUUID();
        String challenge = body(mvc.perform(withBody(post(path), Map.of("requestId", request))
                .header(HttpHeaders.AUTHORIZATION, access)).andExpect(status().isAccepted()).andReturn())
                .get("challengeId").asString();
        mvc.perform(withBody(post(path + "/challenges/" + challenge + "/verify"), Map.of("code", takeCode(owner)))
                .header(HttpHeaders.AUTHORIZATION, access)).andExpect(status().isOk())
                .andExpect(jsonPath("$.cardNumber").doesNotExist()).andExpect(jsonPath("$.cvv").doesNotExist());
        return Map.of("requestId", request, "verificationChallengeId", challenge);
    }

    private long audits(UUID card, String action) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :card AND action = :action")
                .param("card", card.toString()).param("action", action).query(Long.class).single();
    }

    @Test
    void revelationQuotaIsSharedAcrossProductsAndProofsAreProductBound() throws Exception {
        clock.moveTo(Instant.now());
        activationPolicy("SESSION");
        var owner = customerInBranch(75);
        UUID credit = activeCard(owner);
        UUID account = jdbc.sql("""
                SELECT a.id FROM account a JOIN customer c ON c.id = a.customer_id WHERE c.user_account_id = :id
                """).param("id", owner.userId()).query(UUID.class).single();
        String debitCollection = "/api/v1/debit-cards";
        String debit = body(mvc.perform(authorized(owner, withBody(post(debitCollection), Map.of("accountId", account))
                .header("Idempotency-Key", key()))).andExpect(status().isCreated()).andReturn()).get("cardId").asString();
        String debitPath = debitCollection + "/" + debit;
        mvc.perform(authorized(owner, post(debitPath + "/activate"))).andExpect(status().isOk());
        String access = "Bearer " + tokens.issueCustomerSessionAccessToken(owner.userId(),
                tokens.issueRefreshToken(owner.userId(), persistedAuthRevision(owner)).tokenValue()).tokenValue();
        String creditPath = CARDS + "/" + credit;
        var creditProof = creditRevealProof(owner, access, creditPath + "/number-reveal");
        mvc.perform(withBody(post(debitPath + "/number-reveal"), creditProof).header(HttpHeaders.AUTHORIZATION, access))
                .andExpect(status().isForbidden());

        for (String route : List.of(debitPath + "/number-reveal", debitPath + "/cvv-reveal",
                creditPath + "/cvv-reveal", debitPath + "/cvv-reveal")) {
            mvc.perform(withBody(post(route), Map.of("requestId", UUID.randomUUID()))
                    .header(HttpHeaders.AUTHORIZATION, access)).andExpect(status().isAccepted());
        }
        mvc.perform(withBody(post(creditPath + "/number-reveal"), Map.of("requestId", UUID.randomUUID()))
                .header(HttpHeaders.AUTHORIZATION, access)).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
    }

    @Test
    void creditCvvConcurrentVerificationAndFinalRequestsProduceOneDisclosure() throws Exception {
        clock.moveTo(Instant.now());
        var owner = customerInBranch(75);
        UUID card = activeCard(owner);
        String access = "Bearer " + tokens.issueCustomerSessionAccessToken(owner.userId(),
                tokens.issueRefreshToken(owner.userId(), persistedAuthRevision(owner)).tokenValue()).tokenValue();
        String path = CARDS + "/" + card + "/cvv-reveal";
        UUID attempt = UUID.randomUUID();
        String challenge = body(mvc.perform(withBody(post(path), Map.of("requestId", attempt))
                .header(HttpHeaders.AUTHORIZATION, access)).andExpect(status().isAccepted()).andReturn())
                .get("challengeId").asString();
        String verify = path + "/challenges/" + challenge + "/verify";
        var code = Map.of("code", takeCode(owner));
        var verifications = race(withBody(post(verify), code).header(HttpHeaders.AUTHORIZATION, access),
                withBody(post(verify), code).header(HttpHeaders.AUTHORIZATION, access));
        assertThat(verifications).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(200, 400);
        assertThat(verifications).allSatisfy(result -> assertThat(body(result).has("cvv")).isFalse());

        var proof = Map.of("requestId", attempt, "verificationChallengeId", challenge);
        var disclosures = race(withBody(post(path), proof).header(HttpHeaders.AUTHORIZATION, access),
                withBody(post(path), proof).header(HttpHeaders.AUTHORIZATION, access));
        assertThat(disclosures).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(200, 409);
        assertThat(audits(card, "CREDIT_CARD_CVV_REVEALED")).isEqualTo(1);
    }

    @Test
    void applicationUsesVerifiedEligibilityAndSurvivesReplayAndConcurrentManagerApproval() throws Exception {
        var customer = customerInBranch(75);
        String idempotency = key();
        var submitted = mvc.perform(authorized(customer, application(branch, idempotency))).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("APPLICATION")).andReturn();
        var id = body(submitted).get("applicationId").asString();
        assertThat(body(mvc.perform(authorized(customer, application(branch, idempotency)))
                .andExpect(status().isCreated()).andReturn())).isEqualTo(body(submitted));
        mvc.perform(authorized(customer, application(branch, key()))).andExpect(status().isConflict());
        mvc.perform(authorized(actor(UserRole.CUSTOMER), get(APPLICATIONS + "/" + id))).andExpect(status().isNotFound());
        mvc.perform(authorized(actor(UserRole.MANAGER), get(reviewPath(id)))).andExpect(status().isForbidden());

        String workQueue = "/api/v1/manager/branches/" + branch + "/work-queue";
        mvc.perform(authorized(branchManager, get(workQueue).param("type", "CREDIT_CARD_APPLICATION")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].requestId", org.hamcrest.Matchers.hasItem(id)));
        var decisions = race(authorized(branchManager, approve(id)), authorized(branchManager, approve(id)));
        assertThat(decisions).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(200, 409);
        mvc.perform(authorized(branchManager, get(workQueue).param("type", "CREDIT_CARD_APPLICATION")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].requestId", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem(id))));
        UUID card = UUID.fromString(body(decisions.stream().filter(result -> result.getResponse().getStatus() == 200)
                .findFirst().orElseThrow()).get("cardId").asString());
        mvc.perform(authorized(customer, get(CARDS + "/" + card)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ISSUED"))
                .andExpect(jsonPath("$.onlineEnabled").value(false)).andExpect(jsonPath("$.internationalEnabled").value(false))
                .andExpect(jsonPath("$.outstandingAmount").value(0)).andExpect(jsonPath("$.creditBalance").value(0))
                .andExpect(jsonPath("$.numberCiphertext").doesNotExist()).andExpect(jsonPath("$.pinHash").doesNotExist());
        assertThat(jdbc.sql("SELECT count(*) FROM credit_card_billing_cycle WHERE credit_card_id = :card AND status = 'OPEN'")
                .param("card", card).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void rejectsMissingConfigurationBranchAccountAndInsufficientTrustScore() throws Exception {
        var eligible = customerInBranch(70);
        mvc.perform(authorized(eligible, application(UUID.randomUUID(), key()))).andExpect(status().isNotFound());
        mvc.perform(authorized(actor(UserRole.CUSTOMER), application(branch, key()))).andExpect(status().isUnprocessableContent());
        mvc.perform(authorized(customerInBranch(20), application(branch, key()))).andExpect(status().isUnprocessableContent());
        jdbc.sql("UPDATE bank_configuration SET credit_card_policy = NULL").update();
        mvc.perform(authorized(eligible, application(branch, key()))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CREDIT_CARD_POLICY_UNAVAILABLE"));
    }

    @Test
    void purchasesAndFeesPostBalancedEntriesWithoutMovingCustomerDepositsOrBankFunding() throws Exception {
        var customer = customerInBranch(75);
        var card = activeCard(customer);
        var balances = protectedBalances(customer);
        mvc.perform(authorized(customer, purchase(card, "15.55", true, "1234", key(), null)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CARD_INTERNATIONAL_DISABLED"));
        var path = CARDS + "/" + card + "/controls";
        var pending = mvc.perform(authorized(customer, withBody(patch(path), Map.of("internationalEnabled", true))))
                .andExpect(status().isAccepted()).andReturn();
        String proof = verify(customer, card, "CONTROLS", pending);
        mvc.perform(authorized(customer, withBody(patch(path), Map.of("internationalEnabled", true, "verificationChallengeId", proof))))
                .andExpect(status().isOk());
        String idempotency = key();
        var bought = mvc.perform(authorized(customer, purchase(card, "15.55", true, "1234", idempotency, null)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.feeAmount").value(0.31))
                .andExpect(jsonPath("$.outstandingAmount").value(15.86)).andReturn();
        assertThat(body(mvc.perform(authorized(customer, purchase(card, "15.55", true, "1234", idempotency, null)))
                .andExpect(status().isOk()).andReturn())).isEqualTo(body(bought));
        mvc.perform(authorized(customer, purchase(card, "15.54", true, "1234", idempotency, null))).andExpect(status().isConflict());
        String reference = body(bought).get("transactionReference").asString();
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        NotificationAssertions.expect(jdbc, NotificationType.CARD_PURCHASE_SUCCEEDED,
                NotificationAssertions.transaction(jdbc, reference), customer.userId());
        assertThat(journal(reference)).containsExactlyInAnyOrder(
                "CREDIT_CARD_RECEIVABLES:DEBIT:15.86", "MERCHANT_SETTLEMENT_CLEARING:CREDIT:15.55", "FEE_INCOME:CREDIT:0.31");
        assertThat(protectedBalances(customer)).isEqualTo(balances);
        mvc.perform(authorized(customer, get(CARDS + "/" + card + "/transactions").param("merchantCategory", "GENERAL")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        mvc.perform(authorized(actor(UserRole.CUSTOMER), get(CARDS + "/" + card + "/transactions"))).andExpect(status().isNotFound());
    }

    @Test
    void competingPurchasesCannotSpendTheSameAvailableCredit() throws Exception {
        var customer = customerInBranch(75);
        var card = activeCard(customer);
        String firstKey = key();
        String secondKey = key();
        var results = race(authorized(customer, purchase(card, "70", false, "1234", firstKey, null)),
                authorized(customer, purchase(card, "70", false, "1234", secondKey, null)));
        assertThat(results).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(200, 422);
        assertThat(jdbc.sql("SELECT outstanding_amount FROM credit_card WHERE id = :card").param("card", card)
                .query(BigDecimal.class).single()).isEqualByComparingTo("70.00");
        assertThat(jdbc.sql("SELECT status FROM financial_transaction WHERE credit_card_id = :card").param("card", card)
                .query(String.class).list()).containsExactlyInAnyOrder("SUCCESS", "FAILED");
        UUID declined = jdbc.sql("""
                SELECT id FROM financial_transaction WHERE credit_card_id = :card AND status = 'FAILED'
                """).param("card", card).query(UUID.class).single();
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        NotificationAssertions.expectEmail(jdbc, declined, NotificationType.CARD_PURCHASE_FAILED, declined,
                customer.userId());
        mvc.perform(authorized(customer, purchase(card, "70", false, "1234",
                results.getFirst().getResponse().getStatus() == 422 ? firstKey : secondKey, null)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_AVAILABLE_CREDIT"));
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        NotificationAssertions.expectEmail(jdbc, declined, NotificationType.CARD_PURCHASE_FAILED, declined,
                customer.userId());
    }

    @Test
    void purchaseProofIsBoundToPayloadAndCannotBeReusedForOtherOperations() throws Exception {
        setPolicy(true, true);
        var customer = customerInBranch(75);
        var card = activeCard(customer);
        var key = key();
        mvc.perform(authorized(customer, purchase(card, "5", false, "9999", key, null))).andExpect(status().isForbidden());
        var pending = mvc.perform(authorized(customer, purchase(card, "5", false, "1234", key, null)))
                .andExpect(status().isAccepted()).andReturn();
        var proof = verify(customer, card, "PURCHASE", pending);
        mvc.perform(authorized(customer, withBody(post(CARDS + "/" + card + "/block"),
                Map.of("verificationChallengeId", proof)))).andExpect(status().isForbidden());
        mvc.perform(authorized(customer, purchase(card, "6", false, "1234", key, proof))).andExpect(status().isForbidden());
        mvc.perform(authorized(customer, purchase(card, "5", false, "1234", key, proof))).andExpect(status().isOk());
        mvc.perform(authorized(customer, purchase(card, "5", false, "1234", key(), proof))).andExpect(status().isForbidden());
    }

    @Test
    void creditLimitApprovalIsBranchScopedAndConcurrentDecisionsKeepOneResult() throws Exception {
        var customer = customerInBranch(75);
        var card = activeCard(customer);
        String path = CARDS + "/" + card + "/limit-requests";
        String key = key();
        var pending = mvc.perform(authorized(customer, withBody(post(path), Map.of("requestedLimit", 200, "reason", "Business travel"))
                .header("Idempotency-Key", key))).andExpect(status().isAccepted()).andReturn();
        var proof = verify(customer, card, "LIMIT", pending);
        var submitted = mvc.perform(authorized(customer, withBody(post(path), Map.of("requestedLimit", 200,
                "reason", "Business travel", "verificationChallengeId", proof)).header("Idempotency-Key", key)))
                .andExpect(status().isCreated()).andReturn();
        var request = body(submitted).at("/request/requestId").asString();
        String managerPath = "/api/v1/manager/branches/" + branch + "/card-limit-requests/" + request;
        String workQueue = "/api/v1/manager/branches/" + branch + "/work-queue";
        mvc.perform(authorized(branchManager, get(workQueue).param("type", "CREDIT_CARD_LIMIT")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[?(@.requestId == '%s')].detailPath", request)
                        .value(org.hamcrest.Matchers.contains(managerPath)));
        mvc.perform(authorized(actor(UserRole.MANAGER), get(managerPath))).andExpect(status().isForbidden());
        var decisions = race(authorized(branchManager, withBody(post(managerPath + "/decision"),
                Map.of("decision", "APPROVE", "approvedLimit", 150)).header("Idempotency-Key", key())),
                authorized(branchManager, withBody(post(managerPath + "/decision"),
                Map.of("decision", "APPROVE", "approvedLimit", 180)).header("Idempotency-Key", key())));
        assertThat(decisions).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(200, 409);
        mvc.perform(authorized(branchManager, get(workQueue).param("type", "CREDIT_CARD_LIMIT")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].requestId", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem(request))));
        mvc.perform(authorized(customer, get(path + "/" + request))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
    }

    @Test
    void keepsPendingCreditLimitsUntilTheLastEligibleAccountMovesAndPreservesIssuanceAndAutopay() throws Exception {
        var initialOffset = clock.offset.get();
        var initialFreeze = clock.frozen.get();
        try {
            var policy = (ObjectNode) json.valueToTree(configuration.getCreditCardPolicy());
            policy.put("limitRequestValidityHours", 48);
            var active = adminSettings.current(admin, DebitCardConfiguration.CREDIT_KEY);
            adminSettings.update(admin, DebitCardConfiguration.CREDIT_KEY, json.treeToValue(policy, CreditCardPolicy.class),
                    active.version(), "Simulated review validity");
            var customer = actor(UserRole.CUSTOMER);
            UUID savings = zeroBalanceAccount(customer, AccountType.SAVINGS);
            UUID current = zeroBalanceAccount(customer, AccountType.CURRENT);
            trust(customer, 75);
            var card = activeCard(customer);
            String autopay = CARDS + "/" + card + "/automatic-payment-account";
            var challenge = mvc.perform(authorized(customer, withBody(put(autopay), Map.of("accountId", savings))))
                    .andExpect(status().isAccepted()).andReturn();
            mvc.perform(authorized(customer, withBody(put(autopay), Map.of("accountId", savings,
                    "verificationChallengeId", verify(customer, card, "AUTOPAY", challenge)))))
                    .andExpect(status().isOk());
            UUID request = submitLimitIncrease(customer, card);
            var incoming = actor(UserRole.MANAGER);
            UUID target = createBranchFor(incoming);
            String sourceQueue = "/api/v1/manager/branches/" + branch + "/card-limit-requests/" + request;
            String destinationQueue = "/api/v1/manager/branches/" + target + "/card-limit-requests/" + request;

            assertThat(moveApprovedAccount(customer, savings, branch, target, incoming, clock::freeze).status().name())
                    .isEqualTo("COMPLETED");
            mvc.perform(authorized(branchManager, get(sourceQueue))).andExpect(status().isOk());
            mvc.perform(authorized(incoming, get(destinationQueue))).andExpect(status().isNotFound());
            String sourceWork = "/api/v1/manager/branches/" + branch + "/work-queue";
            String destinationWork = "/api/v1/manager/branches/" + target + "/work-queue";
            mvc.perform(authorized(branchManager, get(sourceWork).param("type", "CREDIT_CARD_LIMIT")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].requestId", org.hamcrest.Matchers.hasItem(request.toString())));
            assertThat(moveApprovedAccount(customer, current, branch, target, incoming, clock::freeze).status().name())
                    .isEqualTo("COMPLETED");
            mvc.perform(authorized(branchManager, get(sourceQueue))).andExpect(status().isNotFound());
            mvc.perform(authorized(incoming, get(destinationQueue))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.submittedBranchId").value(branch.toString()))
                    .andExpect(jsonPath("$.reviewBranchId").value(target.toString()));
            mvc.perform(authorized(branchManager, get(sourceWork).param("type", "CREDIT_CARD_LIMIT")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].requestId",
                            org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem(request.toString()))));
            mvc.perform(authorized(incoming, get(destinationWork).param("type", "CREDIT_CARD_LIMIT")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].detailPath").value(destinationQueue));
            mvc.perform(authorized(incoming, withBody(post(destinationQueue + "/decision"),
                    Map.of("decision", "APPROVE", "approvedLimit", 150)).header("Idempotency-Key", key())))
                    .andExpect(status().isOk());
            assertThat(jdbc.sql("""
                    SELECT issuance_branch_id = :source AND automatic_payment_account_id = :account
                    FROM credit_card WHERE id = :card
                    """).param("source", branch).param("account", savings).param("card", card).query(Boolean.class).single()).isTrue();
        } finally {
            clock.offset.set(initialOffset);
            clock.frozen.set(initialFreeze);
        }
    }

    @Test
    void routesPendingCreditApplicationsBeforeIssuance() throws Exception {
        var initialOffset = clock.offset.get();
        var initialFreeze = clock.frozen.get();
        try {
            var customer = actor(UserRole.CUSTOMER);
            UUID account = zeroBalanceAccount(customer, AccountType.SAVINGS);
            trust(customer, 75);
            var submitted = body(mvc.perform(authorized(customer, application(branch, key())))
                    .andExpect(status().isCreated()).andReturn());
            String id = submitted.path("applicationId").asString();
            var incoming = actor(UserRole.MANAGER);
            UUID target = createBranchFor(incoming);
            assertThat(moveApprovedAccount(customer, account, branch, target, incoming, clock::freeze).status().name())
                    .isEqualTo("COMPLETED");
            mvc.perform(authorized(branchManager, get(reviewPath(id)))).andExpect(status().isNotFound());
            String path = "/api/v1/manager/branches/" + target + "/credit-card-applications/" + id;
            mvc.perform(authorized(incoming, get(path))).andExpect(status().isOk());
            mvc.perform(authorized(incoming, withBody(post(path + "/decision"), Map.of("decision", "APPROVE"))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
        } finally {
            clock.offset.set(initialOffset);
            clock.frozen.set(initialFreeze);
        }
    }

    @Test
    void closingABranchMovesCardReviewsAndPreservesTheIssuanceBranch() throws Exception {
        var initialOffset = clock.offset.get();
        var initialFreeze = clock.frozen.get();
        try {
            UUID source = createBranchFor(branchManager);
            var incoming = actor(UserRole.MANAGER);
            UUID destination = createBranchFor(incoming);
            var owner = actor(UserRole.CUSTOMER);
            UUID account = account(owner, AccountType.SAVINGS, source);
            trust(owner, 75);
            UUID card = activeCard(owner, source);
            UUID limit = submitLimitIncrease(owner, card);
            var applicant = actor(UserRole.CUSTOMER);
            account(applicant, AccountType.SAVINGS, source);
            trust(applicant, 75);
            var submitted = body(mvc.perform(authorized(applicant, application(source, key())))
                    .andExpect(status().isCreated()).andReturn());
            var request = decommission.schedule(admin, source, destination, "Consolidate card servicing", key());
            clock.freeze(request.scheduledAt());

            decommissioning.process(request.scheduledAt(), () -> 60_000);

            assertThat(decommission.status(admin, source, request.operationId()).status()).isEqualTo("COMPLETED");
            String oldQueue = "/api/v1/manager/branches/" + source + "/card-limit-requests/" + limit;
            String queue = "/api/v1/manager/branches/" + destination;
            mvc.perform(authorized(branchManager, get(oldQueue))).andExpect(status().isForbidden());
            String limitPath = queue + "/card-limit-requests/" + limit;
            mvc.perform(authorized(incoming, get(limitPath))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.submittedBranchId").value(source.toString()))
                    .andExpect(jsonPath("$.reviewBranchId").value(destination.toString()));
            mvc.perform(authorized(incoming, withBody(post(limitPath + "/decision"),
                    Map.of("decision", "APPROVE", "approvedLimit", 150)).header("Idempotency-Key", key())))
                    .andExpect(status().isOk());
            String app = queue + "/credit-card-applications/" + submitted.path("applicationId").asString();
            mvc.perform(authorized(incoming, withBody(post(app + "/decision"), Map.of("decision", "APPROVE"))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
            assertThat(jdbc.sql("""
                    SELECT issuance_branch_id = :source AND limit_review_branch_id = :destination
                    FROM credit_card WHERE id = :id
                    """).param("source", source).param("destination", destination).param("id", card)
                    .query(Boolean.class).single()).isTrue();
            assertThat(jdbc.sql("SELECT branch_id FROM account WHERE id = :id").param("id", account)
                    .query(UUID.class).single()).isEqualTo(destination);
        } finally {
            clock.offset.set(initialOffset);
            clock.frozen.set(initialFreeze);
        }
    }

    @Test
    void reviewReturnsNotFoundWhenExpiryDeletesWhileItWaitsForTheCard() throws Exception {
        var customer = customerInBranch(75);
        var card = activeCard(customer);
        UUID request = submitLimitIncrease(customer, card);
        clock.moveTo(Instant.now().plus(Duration.ofHours(25)));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var review = new TransactionTemplate(transactions).execute(tx -> {
                jdbc.sql("SELECT id FROM credit_card WHERE id = :id FOR UPDATE")
                        .param("id", card).query(UUID.class).single();
                var result = executor.submit(() -> mvc.perform(authorized(branchManager, approveLimit(request))).andReturn());
                awaitBlockedReview();
                expiry.expireBatch();
                return result;
            });
            var response = review.get(10, TimeUnit.SECONDS);
            assertThat(response.getResponse().getStatus()).isEqualTo(404);
            assertThat(body(response).get("code").asString()).isEqualTo("CARD_LIMIT_REQUEST_NOT_FOUND");
            assertThat(jdbc.sql("SELECT credit_limit FROM credit_card WHERE id = :id").param("id", card)
                    .query(BigDecimal.class).single()).isEqualByComparingTo("100.00");
        } finally {
            clock.moveTo(Instant.now());
        }
    }

    @Test
    void expirySkipsTheRequestLockedByAnInFlightReview() throws Exception {
        var customer = customerInBranch(75);
        var card = activeCard(customer);
        UUID request = submitLimitIncrease(customer, card);
        try (var executor = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                try {
                    mvc.perform(authorized(branchManager, approveLimit(request))).andExpect(status().isOk());
                    clock.moveTo(Instant.now().plus(Duration.ofHours(25)));
                    executor.submit(expiry::expireBatch).get(8, TimeUnit.SECONDS);
                } catch (Exception failure) {
                    throw new AssertionError("Approval and expiry must finish without waiting on each other", failure);
                }
            });
            expiry.expireBatch();
            assertThat(jdbc.sql("SELECT status FROM card_limit_request WHERE id = :id").param("id", request)
                    .query(String.class).single()).isEqualTo("APPROVED");
            assertThat(jdbc.sql("SELECT credit_limit FROM credit_card WHERE id = :id").param("id", card)
                    .query(BigDecimal.class).single()).isEqualByComparingTo("150.00");
        } finally {
            clock.moveTo(Instant.now());
        }
    }

    private UUID submitLimitIncrease(Actor customer, UUID card) throws Exception {
        String path = CARDS + "/" + card + "/limit-requests";
        String key = key();
        var payload = Map.of("requestedLimit", 200, "reason", "Business travel");
        var pending = mvc.perform(authorized(customer, withBody(post(path), payload).header("Idempotency-Key", key)))
                .andExpect(status().isAccepted()).andReturn();
        var proof = verify(customer, card, "LIMIT", pending);
        var submitted = mvc.perform(authorized(customer, withBody(post(path), Map.of("requestedLimit", 200,
                "reason", "Business travel", "verificationChallengeId", proof)).header("Idempotency-Key", key)))
                .andExpect(status().isCreated()).andReturn();
        return UUID.fromString(body(submitted).at("/request/requestId").asString());
    }

    private MockHttpServletRequestBuilder approveLimit(UUID request) {
        String path = "/api/v1/manager/branches/" + branch + "/card-limit-requests/" + request + "/decision";
        return withBody(post(path), Map.of("decision", "APPROVE", "approvedLimit", 150)).header("Idempotency-Key", key());
    }

    private void awaitBlockedReview() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            if (jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM pg_locks
                        WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                    """).query(Boolean.class).single()) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Review did not wait for the credit-card lock");
    }

    @Test
    void rejectionAndElapsedApplicationNeverIssueACard() throws Exception {
        var customer = customerInBranch(75);
        String rejected = body(mvc.perform(authorized(customer, application(branch, key()))).andExpect(status().isCreated()).andReturn())
                .get("applicationId").asString();
        mvc.perform(authorized(branchManager, withBody(post(reviewPath(rejected) + "/decision"),
                Map.of("decision", "REJECT", "reason", "Reviewed by manager")))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        mvc.perform(authorized(branchManager, approve(rejected))).andExpect(status().isConflict());
        String expired = body(mvc.perform(authorized(customer, application(branch, key()))).andExpect(status().isCreated()).andReturn())
                .get("applicationId").asString();
        jdbc.sql("""
                UPDATE credit_card_application SET created_at = now() - interval '2 days', valid_till = now() - interval '1 day'
                WHERE id = :id
                """).param("id", UUID.fromString(expired)).update();
        mvc.perform(authorized(branchManager, approve(expired))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CREDIT_CARD_APPLICATION_EXPIRED"));
        expiry.expireBatch();
        mvc.perform(authorized(customer, get(APPLICATIONS + "/" + expired))).andExpect(status().isNotFound());
        mvc.perform(authorized(customer, get(APPLICATIONS + "/" + rejected))).andExpect(status().isOk());
        mvc.perform(authorized(customer, get(CARDS))).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void pinChangeControlChangesAndBlockingInvalidateStalePurchaseProofs() throws Exception {
        setPolicy(true, true);
        var customer = customerInBranch(75);
        var card = activeCard(customer);
        String idempotency = key();
        var pending = mvc.perform(authorized(customer, purchase(card, "5", false, "1234", idempotency, null)))
                .andExpect(status().isAccepted()).andReturn();
        String purchaseProof = verify(customer, card, "PURCHASE", pending);

        String pinPath = CARDS + "/" + card + "/pin";
        var pendingPin = mvc.perform(authorized(customer, withBody(put(pinPath), Map.of("currentPin", "1234", "newPin", "5678"))))
                .andExpect(status().isAccepted()).andReturn();
        String pinProof = verify(customer, card, "CHANGE_PIN", pendingPin);
        mvc.perform(authorized(customer, withBody(put(pinPath), Map.of("currentPin", "1234", "newPin", "5678",
                "verificationChallengeId", pinProof)))).andExpect(status().isOk());
        mvc.perform(authorized(customer, purchase(card, "5", false, "5678", idempotency, purchaseProof)))
                .andExpect(status().isForbidden());

        for (String action : List.of("BLOCK", "UNBLOCK")) {
            var path = CARDS + "/" + card + "/" + action.toLowerCase(java.util.Locale.ROOT);
            var challenge = mvc.perform(authorized(customer, post(path))).andExpect(status().isAccepted()).andReturn();
            String proof = verify(customer, card, action, challenge);
            mvc.perform(authorized(customer, withBody(post(path), Map.of("verificationChallengeId", proof))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value(action.equals("BLOCK") ? "BLOCKED" : "ACTIVE"));
            if (action.equals("BLOCK")) {
                mvc.perform(authorized(customer, purchase(card, "5", false, "5678", key(), null))).andExpect(status().isConflict())
                        .andExpect(jsonPath("$.code").value("CARD_BLOCKED"));
            }
        }
    }

    @Test
    void creditPinLocksAfterRepeatedFailuresAndDoesNotAffectAnotherCard() throws Exception {
        var customer = customerInBranch(75);
        var card = activeCard(customer);
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(authorized(customer, purchase(card, "5", false, "9999", key(), null)))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("INVALID_CREDIT_CARD_PIN"));
        }
        mvc.perform(authorized(customer, purchase(card, "5", false, "9999", key(), null)))
                .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("PIN_OPERATION_BLOCKED"));
        mvc.perform(authorized(customer, purchase(card, "5", false, "1234", key(), null)))
                .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("PIN_OPERATION_BLOCKED"));
        var other = customerInBranch(75);
        mvc.perform(authorized(other, purchase(activeCard(other), "5", false, "1234", key(), null))).andExpect(status().isOk());
        assertThat(jdbc.sql("SELECT count(*) FROM financial_transaction WHERE credit_card_id = :card")
                .param("card", card).query(Long.class).single()).isZero();
    }

    @Test
    void creditCardPinAndOtpFailClosedWhileRedisCannotRespond() throws Exception {
        var customer = customerInBranch(75);
        var card = activeCard(customer);
        String access = "Bearer " + tokens.issueCustomerSessionAccessToken(customer.userId(),
                tokens.issueRefreshToken(customer.userId(), persistedAuthRevision(customer)).tokenValue()).tokenValue();
        var before = assessmentSnapshot(card);
        var beforeChallenges = jdbc.sql("SELECT count(*) FROM otp_challenge WHERE user_account_id = :user")
                .param("user", customer.userId()).query(Long.class).single();
        var docker = redis.getDockerClient();
        docker.pauseContainerCmd(redis.getContainerId()).exec();
        try {
            mvc.perform(authorized(customer, purchase(card, "5", false, "1234", key(), null)))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("CREDIT_CARD_PIN_UNAVAILABLE"));
            mvc.perform(authorized(customer, post(CARDS + "/" + card + "/block")))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("OTP_RATE_LIMIT_UNAVAILABLE"));
            mvc.perform(withBody(post(CARDS + "/" + card + "/number-reveal"), Map.of("requestId", UUID.randomUUID()))
                    .header(HttpHeaders.AUTHORIZATION, access))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("OTP_RATE_LIMIT_UNAVAILABLE"));
            mvc.perform(get(CARDS + "/" + card).header(HttpHeaders.AUTHORIZATION, access))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.numberRevealAvailable").value(false));
        } finally {
            docker.unpauseContainerCmd(redis.getContainerId()).exec();
        }
        assertThat(assessmentSnapshot(card)).isEqualTo(before);
        assertThat(jdbc.sql("SELECT count(*) FROM otp_challenge WHERE user_account_id = :user")
                .param("user", customer.userId()).query(Long.class).single()).isEqualTo(beforeChallenges);
        mvc.perform(authorized(customer, purchase(card, "5", false, "1234", key(), null))).andExpect(status().isOk());
    }

    @Test
    void creditCardAdminPolicyUpdatesAreVersionedValidatedAndAudited() throws Exception {
        String adminPath = "/api/v1/admin/configuration";
        String policyPath = adminPath + "/settings/creditCardPolicy";
        mvc.perform(authorized(branchManager, get(policyPath))).andExpect(status().isForbidden());
        var setting = body(mvc.perform(authorized(admin, get(policyPath))).andExpect(status().isOk()).andReturn());
        long previousVersion = setting.get("version").asLong();
        var policy = (tools.jackson.databind.node.ObjectNode) setting.get("value").deepCopy();
        ((tools.jackson.databind.node.ObjectNode) policy.get("billing")).put("minimumDuePercentage", 101);
        mvc.perform(authorized(admin, withBody(patch(policyPath), Map.of("value", policy,
                "expectedVersion", previousVersion, "reason", "Invalid test policy")))).andExpect(status().isUnprocessableContent());
        ((tools.jackson.databind.node.ObjectNode) policy.get("billing")).put("minimumDuePercentage", 7);
        var update = Map.of("value", policy, "expectedVersion", previousVersion, "reason", "Audited credit test policy");
        mvc.perform(authorized(admin, withBody(patch(policyPath), update))).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(previousVersion + 1)).andExpect(jsonPath("$.value.billing.minimumDuePercentage").value(7));
        mvc.perform(authorized(admin, withBody(patch(policyPath), update))).andExpect(status().isConflict());
        mvc.perform(authorized(admin, get(adminPath + "/history").param("settingKey", "creditCardPolicy")
                .param("version", String.valueOf(previousVersion + 1)))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].previousValue.billing.minimumDuePercentage").value(5))
                .andExpect(jsonPath("$[0].value.billing.minimumDuePercentage").value(7));
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :version AND action = 'BANK_CONFIGURATION_UPDATED'")
                .param("version", String.valueOf(previousVersion + 1)).query(Long.class).single()).isOne();
    }

    @Test
    void trustScorePolicyUsesAdminConfigurationAccessAndRetainsTheOriginalUpdate() throws Exception {
        String root = "/api/v1/admin/configuration";
        String path = root + "/settings/trustScorePolicy";
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(authorized(branchManager, get(path))).andExpect(status().isForbidden());
        mvc.perform(authorized(customerInBranch(50), get(path))).andExpect(status().isForbidden());
        mvc.perform(authorized(admin, get(root + "/categories/trust-score/settings")))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].settingKey").value("trustScorePolicy"));
        var current = body(mvc.perform(authorized(admin, get(path))).andExpect(status().isOk()).andReturn());
        long version = current.get("version").asLong();
        var weights = (tools.jackson.databind.node.ObjectNode) current.get("value");
        assertThat(weights.get("statementPaidInFull").asInt()).isOne();
        weights.put("statementPaidInFull", 2.5);
        String receipt = key();
        String reason = "Adjust simulation weights";
        var update = Map.of("value", weights, "expectedVersion", version, "reason", reason);
        mvc.perform(authorized(admin, withBody(patch(path), update).header("Idempotency-Key", receipt)))
                .andExpect(status().isUnprocessableContent());
        weights.put("statementPaidInFull", 7);
        mvc.perform(authorized(branchManager, withBody(patch(path), update).header("Idempotency-Key", receipt)))
                .andExpect(status().isForbidden());
        var committed = body(mvc.perform(authorized(admin, withBody(patch(path), update).header("Idempotency-Key", receipt)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(version + 1)).andReturn());
        assertThat(body(mvc.perform(authorized(admin, withBody(patch(path), update).header("Idempotency-Key", receipt)))
                .andExpect(status().isOk()).andReturn())).isEqualTo(committed);
        mvc.perform(authorized(admin, withBody(patch(path), update).header("Idempotency-Key", key())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFIGURATION_VERSION_CONFLICT"));
        weights.put("statementPaidInFull", 8);
        mvc.perform(authorized(admin, withBody(patch(path), update).header("Idempotency-Key", receipt)))
                .andExpect(status().isConflict());
        mvc.perform(authorized(admin, get(root + "/history").param("category", "trust-score")
                .param("beforeVersion", String.valueOf(version + 1))))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].actorId").doesNotExist())
                .andExpect(jsonPath("$[0].value.statementPaidInFull").value(1));
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :version AND action = 'BANK_CONFIGURATION_UPDATED'")
                .param("version", Long.toString(version + 1)).query(Long.class).single()).isOne();
        setFullStatementWeight(1);
    }

    @Test
    void expiredCardsAreRejectedBeforeCleanupRuns() throws Exception {
        var customer = customerInBranch(75);
        var card = activeCard(customer);
        var cardPath = CARDS + "/" + card;
        jdbc.sql("UPDATE credit_card SET expires_at = activated_at + interval '1 microsecond' WHERE id = :card")
                .param("card", card).update();
        mvc.perform(authorized(customer, get(cardPath))).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("EXPIRED"));
        mvc.perform(authorized(customer, purchase(card, "5", false, "1234", key(), null))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CARD_EXPIRED"));
        expiry.expireBatch();
        expiry.expireBatch();
        assertThat(jdbc.sql("SELECT status FROM credit_card WHERE id = :card").param("card", card)
                .query(String.class).single()).isEqualTo("EXPIRED");
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :id AND action = 'CREDIT_CARD_EXPIRY_RECORDED'")
                .param("id", card.toString()).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void upgradesFromV51WithNoCreditPolicyAndInitializesLedgerWithoutCreatingEvents() {
        String schema = "credit_upgrade_" + key().replace("-", "");
        var builder = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            builder.target("51").load().migrate();
            var upgraded = builder.target("53").load();
            assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(2);
            upgraded.validate();
            assertThat(jdbc.sql("SELECT balance FROM " + schema + ".ledger_account WHERE account_code = 'CREDIT_CARD_RECEIVABLES'")
                    .query(BigDecimal.class).single()).isEqualByComparingTo("0");
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".financial_transaction").query(Long.class).single()).isZero();
            var billing = builder.target("54").load();
            assertThat(billing.migrate().migrationsExecuted).isOne();
            billing.validate();
            assertThat(jdbc.sql("SELECT balance FROM " + schema + ".ledger_account WHERE account_code = 'CREDIT_CARD_REPAYMENT_BACKING'")
                    .query(BigDecimal.class).single()).isEqualByComparingTo("0");
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    @Test
    void v97PreservesPopulatedV96CardsOwnershipOtpAndFinancialHistory() throws IOException {
        String schema = "card_reveal_upgrade_" + key().replace("-", "");
        var migrations = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        var customer = actor(UserRole.CUSTOMER);
        UUID credit = UUID.randomUUID();
        UUID legacyOtp = UUID.randomUUID();
        try {
            migrations.target("51").load().migrate();
            seedV51DebitHistory(schema, customer);
            migrations.target("53").load().migrate();
            seedV53Card(schema, customer, credit, UUID.randomUUID(), true);
            migrations.target("96").load().migrate();
            jdbc.sql("INSERT INTO " + schema + ".otp_challenge " + """
                    (id, challenge_reference, purpose, context_payload, code_hash, status, attempt_count,
                     expires_at, created_at, updated_at, last_code_issued_at, code_length)
                    VALUES (:id, :id, 'FORGOT_USER_ID', '{}', 'test-only-hash', 'PENDING', 0,
                            now() + interval '5 minutes', now(), now(), now(), 6)
                    """).param("id", legacyOtp).update();
            List<String> tables = List.of("debit_card", "credit_card", "customer", "account",
                    "financial_transaction", "ledger_entry", "otp_challenge");
            var before = tables.stream().map(table -> v97Snapshot(schema, table)).toList();

            var upgraded = migrations.target("97").load();
            assertThat(upgraded.migrate().migrationsExecuted).isOne();
            upgraded.validate();
            assertThat(tables.stream().map(table -> v97Snapshot(schema, table)).toList().equals(before)).isTrue();
            for (String table : List.of("debit_card", "credit_card")) {
                assertThat(jdbc.sql("SELECT cvv_key_version FROM " + schema + "." + table)
                        .query(Integer.class).single()).isOne();
                assertThatThrownBy(() -> jdbc.sql("UPDATE " + schema + "." + table + " SET cvv_key_version = 2").update())
                        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            }
            assertThat(upgraded.info().current().getVersion().getVersion()).isEqualTo("97");
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private List<String> v97Snapshot(String schema, String table) {
        return jdbc.sql("SELECT (to_jsonb(row) - 'cvv_key_version')::text FROM " + schema + "." + table + " row ORDER BY row.id")
                .query(String.class).list();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void populatedV53UpgradeRequiresRecoverableTermsAndPreservesPurchaseDebt(boolean originalPolicyAvailable) throws IOException {
        String schema = "credit_terms_" + key().replace("-", "");
        var migrations = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        var customer = actor(UserRole.CUSTOMER);
        UUID card = UUID.randomUUID();
        UUID cycle = UUID.randomUUID();
        try {
            migrations.target("51").load().migrate();
            seedV51DebitHistory(schema, customer);
            migrations.target("53").load().migrate();
            seedV53Card(schema, customer, card, cycle, originalPolicyAvailable);
            migrations.target("54").load().migrate();
            assertThat(upgradeMinimumDueRate(schema, cycle)).isEqualByComparingTo("17");
            var upgrade = migrations.target("56").load();
            if (originalPolicyAvailable) {
                assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(2);
                upgrade.validate();
                assertThat(upgradeMinimumDueRate(schema, cycle)).isEqualByComparingTo("5");
                migrations.target("57").load().migrate();
                var closedScoring = migrations.target("58").load();
                assertThat(closedScoring.migrate().migrationsExecuted).isOne();
                closedScoring.validate();
                assertThat(jdbc.sql("SELECT closed_score_pending FROM " + schema + ".credit_card_billing_cycle WHERE id = :id")
                        .param("id", cycle).query(Boolean.class).single()).isFalse();
                assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".trust_score_history")
                        .query(Long.class).single()).isZero();
            } else {
                assertThatThrownBy(upgrade::migrate).isInstanceOf(FlywayException.class)
                        .hasStackTraceContaining("Cannot establish original credit-card billing terms from policy history");
                assertThat(upgradeMinimumDueRate(schema, cycle)).isEqualByComparingTo("17");
            }
            assertThat(jdbc.sql("SELECT outstanding_amount FROM " + schema + ".credit_card WHERE id = :id")
                    .param("id", card).query(BigDecimal.class).single()).isEqualByComparingTo("12.34");
            assertThat(jdbc.sql("SELECT remaining_principal FROM " + schema + ".credit_card_billing_cycle WHERE id = :id")
                    .param("id", cycle).query(BigDecimal.class).single()).isEqualByComparingTo("12.34");
            assertThat(jdbc.sql("SELECT balance FROM " + schema + ".ledger_account WHERE account_code = 'CREDIT_CARD_RECEIVABLES'")
                    .query(BigDecimal.class).single()).isEqualByComparingTo("12.34");
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".financial_transaction").query(Long.class).single()).isEqualTo(5);
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".ledger_entry").query(Long.class).single()).isEqualTo(14);
            assertThat(jdbc.sql("SELECT balance FROM " + schema + ".account").query(BigDecimal.class).single()).isEqualByComparingTo("16");
            assertThat(jdbc.sql("SELECT amount FROM " + schema + ".financial_transaction WHERE transaction_reference = 'FIXTURE-DEBIT'")
                    .query(BigDecimal.class).single()).isEqualByComparingTo("4");
            if (originalPolicyAvailable) {
                assertThatThrownBy(() -> jdbc.sql("UPDATE " + schema + ".ledger_account SET balance = balance + 1 "
                        + "WHERE account_code = 'CREDIT_CARD_RECEIVABLES'").update())
                        .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("requires matching entries");
            }
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private BigDecimal upgradeMinimumDueRate(String schema, UUID cycle) {
        return jdbc.sql("SELECT minimum_due_percentage FROM " + schema + ".credit_card_billing_cycle WHERE id = :id")
                .param("id", cycle).query(BigDecimal.class).single();
    }

    private void seedV51DebitHistory(String schema, Actor owner) throws IOException {
        var tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(status -> {
            migrationSearchPath(schema);
            jdbc.sql("""
                    INSERT INTO user_account (id, login_id, password_hash, role, status, last_login_at, created_at,
                        updated_at, auth_revision)
                    SELECT id, login_id, password_hash, role, status, last_login_at, created_at, updated_at, auth_revision
                    FROM public.user_account WHERE id IN (:owner, :admin, :manager)
                    """)
                    .param("owner", owner.userId()).param("admin", admin.userId()).param("manager", branchManager.userId()).update();
            jdbc.sql("""
                    INSERT INTO employee (id, user_account_id, employee_number, full_name, email, status,
                        deactivation_scheduled_at, created_at, updated_at, user_account_role, deactivation_schedule_id)
                    SELECT id, user_account_id, employee_number, full_name, email, status,
                        deactivation_scheduled_at, created_at, updated_at, user_account_role, deactivation_schedule_id
                    FROM public.employee WHERE id = :manager
                    """).param("manager", branchManager.employeeId()).update();
            jdbc.sql("""
                    INSERT INTO customer (id, user_account_id, full_name, date_of_birth, email, phone_number,
                        address_line1, address_line2, city, state, postal_code, country, created_at, updated_at)
                    SELECT id, user_account_id, full_name, date_of_birth, email, phone_number,
                        address_line1, address_line2, city, state, postal_code, country, created_at, updated_at
                    FROM public.customer WHERE user_account_id = :user
                    """).param("user", owner.userId()).update();
        });
        var script = new ClassPathResource("db-fixtures/v51-debit-history.sql").getContentAsString(StandardCharsets.UTF_8);
        var account = UUID.fromString("d0000000-0000-4000-8000-000000000020");
        var card = UUID.fromString("d0000000-0000-4000-8000-000000000030");
        var number = cardSecurity.generateNumber(card, account);
        for (var phase : script.split("(?m)^-- fixture transaction --$")) {
            tx.executeWithoutResult(status -> {
                migrationSearchPath(schema);
                if (phase.contains("FIXTURE-DEBIT")) {
                    jdbc.sql("""
                            INSERT INTO debit_card (id, account_id, number_ciphertext, number_fingerprint, last_four,
                                expires_at, status, activated_at, pin_hash, pin_revision, domestic_transaction_limit,
                                domestic_monthly_limit, international_transaction_limit, international_monthly_limit, created_at, updated_at)
                            VALUES (:card, :account, :ciphertext, :fingerprint, :suffix, now() + interval '1 year', 'ACTIVE',
                                now(), :pin, gen_random_uuid(), 20, 100, 0, 0, now(), now())
                            """).param("card", card).param("account", account).param("ciphertext", number.ciphertext())
                            .param("fingerprint", number.fingerprint()).param("suffix", number.lastFour())
                            .param("pin", cardSecurity.hashPin(card, "1234")).update();
                }
                ScriptUtils.executeSqlScript(DataSourceUtils.getConnection(dataSource), new ByteArrayResource(phase.getBytes(StandardCharsets.UTF_8)));
            });
        }
    }

    private void seedV53Card(String schema, Actor customer, UUID card, UUID cycle, boolean originalPolicyAvailable) {
        UUID owner = jdbc.sql("SELECT id FROM customer WHERE user_account_id = :user").param("user", customer.userId())
                .query(UUID.class).single();
        var number = cardSecurity.generateCreditCardNumber(card, owner);
        UUID legacyBranch = UUID.randomUUID();
        UUID branchFunding = UUID.randomUUID();
        var tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(status -> {
            migrationSearchPath(schema);
            jdbc.sql("""
                    INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                        otp_consumption_seconds, otp_resend_cooldown_seconds, created_at, updated_at)
                    SELECT id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                        otp_resend_cooldown_seconds, created_at, updated_at
                    FROM public.bank_configuration WHERE id = 1
                    """).update();
            jdbc.sql("""
                    UPDATE bank_configuration SET credit_card_policy = '{"billing":{"statementDay":31,"dueDateOffsetDays":15,"minimumDuePercentage":17}}'
                    WHERE id = 1
                    """).update();
            jdbc.sql("""
                    INSERT INTO configuration_history (version, setting_key, actor_id, value, reason, changed_at)
                    SELECT v.version, 'creditCardPolicy', :admin, jsonb_build_object('billing', jsonb_build_object(
                        'statementDay', 31, 'dueDateOffsetDays', 15, 'minimumDuePercentage', v.rate)), 'Migration fixture', v.changed_at
                    FROM (VALUES (1, 5, TIMESTAMPTZ '2030-01-01 00:00Z'), (2, 17, TIMESTAMPTZ '2030-01-06 00:00Z'))
                        AS v(version, rate, changed_at)
                    WHERE :withHistory OR v.version = 2
                    """).param("admin", admin.userId()).param("withHistory", originalPolicyAvailable).update();
            jdbc.sql("""
                    INSERT INTO branch (id, branch_code, name, address, status, created_at, updated_at)
                    VALUES (:branch, 'LEGACY', 'Migration fixture', 'Fixture address', 'INACTIVE', now(), now())
                    """).param("branch", legacyBranch).update();
            jdbc.sql("""
                    INSERT INTO ledger_account (id, account_code, account_name, account_type, status, balance, created_at, updated_at, branch_id)
                    VALUES (:funding, 'BRANCH_FUNDS:' || CAST(:branch AS text), 'Branch Funds', 'ASSET', 'ACTIVE', 0, now(), now(), :branch)
                    """).param("funding", branchFunding).param("branch", legacyBranch).update();
            jdbc.sql("""
                    INSERT INTO branch_financial_position (branch_id, funding_account_id, customer_deposit_position, created_at, updated_at)
                    VALUES (:branch, :funding, 0, now(), now())
                    """).param("funding", branchFunding).param("branch", legacyBranch).update();
            jdbc.sql("""
                    INSERT INTO credit_card (id, customer_id, issuance_branch_id, number_ciphertext, number_fingerprint,
                        last_four, status, expires_at, activated_at, pin_hash, pin_revision, authorization_revision, credit_limit,
                        created_at, updated_at)
                    VALUES (:card, :owner, :branch, :ciphertext, :fingerprint, :suffix, 'ACTIVE', '2031-01-05 00:00Z',
                        '2030-01-05 00:00Z', '$argon2id$fixture', gen_random_uuid(), gen_random_uuid(), 100,
                        '2030-01-05 00:00Z', '2030-01-05 00:00Z')
                    """).param("card", card).param("owner", owner).param("branch", legacyBranch)
                    .param("ciphertext", number.ciphertext()).param("fingerprint", number.fingerprint()).param("suffix", number.lastFour()).update();
            jdbc.sql("""
                    INSERT INTO credit_card_billing_cycle (id, credit_card_id, cycle_start_date, cycle_end_date, due_date, status, created_at)
                    VALUES (:cycle, :card, '2030-01-05', '2030-01-31', '2030-02-15', 'OPEN', '2030-01-05 00:00Z')
                    """).param("cycle", cycle).param("card", card).update();
        });
        UUID event = UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            migrationSearchPath(schema);
            jdbc.sql("""
                    INSERT INTO financial_transaction (id, transaction_reference, transaction_type, status, amount, payment_method,
                        transaction_at, created_at, credit_card_id, credit_card_customer_id, credit_card_billing_cycle_id,
                        credit_balance_applied_amount, merchant_category, is_international, online_purchase, applied_fee_rate)
                    VALUES (:event, :reference, 'CREDIT_CARD_PURCHASE', 'SUCCESS', 12.34, 'CREDIT_CARD',
                        '2030-01-07 00:00Z', '2030-01-07 00:00Z', :card, :owner, :cycle, 0, 'GENERAL', false, false, 0)
                    """).param("event", event).param("reference", "FT-" + event).param("card", card)
                    .param("owner", owner).param("cycle", cycle).update();
            jdbc.sql("""
                    INSERT INTO transaction_party (id, financial_transaction_id, party_type, party_reference, display_snapshot)
                    VALUES (gen_random_uuid(), :event, 'CREDIT_CARD', CAST(:card AS text), :masked),
                        (gen_random_uuid(), :event, 'EXTERNAL_MERCHANT', 'SIMULATED', 'Migration fixture')
                    """).param("event", event).param("card", card).param("masked", "************" + number.lastFour()).update();
            jdbc.sql("UPDATE credit_card SET outstanding_amount = 12.34 WHERE id = :card").param("card", card).update();
            jdbc.sql("UPDATE credit_card_billing_cycle SET spending = 12.34, remaining_principal = 12.34 WHERE id = :cycle")
                    .param("cycle", cycle).update();
            jdbc.sql("""
                    UPDATE ledger_account SET balance = balance + 12.34
                    WHERE account_code IN ('CREDIT_CARD_RECEIVABLES', 'MERCHANT_SETTLEMENT_CLEARING')
                    """).update();
            jdbc.sql("""
                    INSERT INTO ledger_entry (id, financial_transaction_id, ledger_account_id, entry_type, amount, entry_at)
                    SELECT gen_random_uuid(), :event, id, CASE WHEN account_type = 'ASSET' THEN 'DEBIT' ELSE 'CREDIT' END,
                        12.34, '2030-01-07 00:00Z' FROM ledger_account
                    WHERE account_code IN ('CREDIT_CARD_RECEIVABLES', 'MERCHANT_SETTLEMENT_CLEARING')
                    """).param("event", event).update();
        });
    }

    private void migrationSearchPath(String schema) {
        jdbc.sql("SELECT set_config('search_path', :schema, true)").param("schema", schema).query(String.class).single();
    }

    @Test
    void directWritesCannotMoveDebtLinkAnotherOwnersAccountOrCreateAnotherOpenCycle() throws Exception {
        var card = issue(customerInBranch(75));
        UUID other = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS);
        assertThatThrownBy(() -> jdbc.sql("UPDATE credit_card SET outstanding_amount = 1 WHERE id = :id")
                .param("id", card).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE credit_card SET credit_limit = 'NaN' WHERE id = :id")
                .param("id", card).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE credit_card SET automatic_payment_account_id = :account WHERE id = :id")
                .param("id", card).param("account", other).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO credit_card_billing_cycle (id, credit_card_id, cycle_start_date, cycle_end_date, due_date, status, created_at)
                VALUES (gen_random_uuid(), :id, DATE '2060-01-01', DATE '2060-01-31', DATE '2060-02-15', 'OPEN', now())
                """).param("id", card).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void dedicatedCardLedgerRejectsAnUnjournaledChange() {
        for (var position : List.of("CREDIT_CARD_RECEIVABLES", "CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY",
                "CREDIT_CARD_REPAYMENT_BACKING", "INTEREST_INCOME", "REWARDS_EXPENSE", "REWARDS_LIABILITY")) {
            assertThatThrownBy(() -> jdbc.sql("UPDATE ledger_account SET balance = balance + 1 WHERE account_code = :code")
                    .param("code", position).update()).isInstanceOf(DataIntegrityViolationException.class)
                    .hasStackTraceContaining("Credit card ledger change requires matching entries");
        }
    }

    @Test
    void expiredCardSettlementPreservesCreditUntilAFullAuthorizedPostingCommits() throws Exception {
        setPolicy(false, true, new CreditCardPolicy.Rewards(30, new BigDecimal("1000"), Map.of("GENERAL", BigDecimal.valueOf(2))));
        var customer = customerInBranch(75);
        var foreignAccount = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS);
        var alternate = account(customer, AccountType.CURRENT);
        UUID destination = jdbc.sql("""
                SELECT a.id FROM account a JOIN customer c ON c.id = a.customer_id
                WHERE c.user_account_id = :user AND a.account_type = 'SAVINGS'
                """).param("user", customer.userId()).query(UUID.class).single();
        var card = activeCard(customer);
        String path = CARDS + "/" + card;
        var purchase = mvc.perform(authorized(customer, purchase(card, "10", false, "1234", key(), null)))
                .andExpect(status().isOk()).andReturn();
        var purchaseReference = body(purchase).path("transactionReference").asString();
        var dates = new Dates(null, null);
        assertThat(activity(dates, Type.CREDIT_CARD_PURCHASE, null, Status.SUCCESS).items())
                .filteredOn(item -> item.transactionReference().equals(purchaseReference))
                .singleElement().satisfies(item -> {
                    assertThat(item.branchIds()).isEmpty();
                    assertThat(item.branchAttribution().name()).isEqualTo("BANK_ONLY");
                    assertThat(item.kind().name()).isEqualTo("CUSTOMER_ACTIVITY");
                    assertThat(item.amount()).isEqualByComparingTo("10.00");
                });
        mvc.perform(authorized(customer, withBody(post(path + "/rewards/redemptions"), Map.of("points", 20))
                .header("Idempotency-Key", key()))).andExpect(status().isOk()).andExpect(jsonPath("$.creditBalance").value(19990));
        jdbc.sql("UPDATE credit_card SET expires_at = activated_at + interval '1 microsecond' WHERE id = :id").param("id", card).update();
        mvc.perform(authorized(customer, post(path + "/closure"))).andExpect(status().isConflict());
        mvc.perform(authorized(customer, settleCredit(card, foreignAccount, 19990, key(), null))).andExpect(status().isNotFound());
        mvc.perform(accountLifecycleRequest("MANAGER", customer, alternate)).andExpect(status().isOk());
        mvc.perform(authorized(customer, settleCredit(card, alternate, 19990, key(), null))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_SETTLEMENT_ACCOUNT"));
        mvc.perform(authorized(branchManager, post("/api/v1/manager/branches/" + branch + "/accounts/" + alternate + "/reactivation")
                .header("Idempotency-Key", key()))).andExpect(status().isOk());
        mvc.perform(authorized(customer, settleCredit(card, destination, 19989, key(), null))).andExpect(status().isConflict());
        String idempotency = key();
        var pending = mvc.perform(authorized(customer, settleCredit(card, destination, 19990, idempotency, null)))
                .andExpect(status().isAccepted()).andReturn();
        var proof = verify(customer, card, "CREDIT_SETTLEMENT", pending);
        mvc.perform(authorized(customer, settleCredit(card, alternate, 19990, idempotency, proof))).andExpect(status().isForbidden());
        var before = settlementSnapshot(card, customer);
        mvc.perform(authorized(customer, settleCredit(card, destination, 19990, idempotency, proof)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CREDIT_CARD_SETTLEMENT_BACKING_UNAVAILABLE"));
        assertThat(settlementSnapshot(card, customer)).isEqualTo(before);

        assertThat(centralFunds.inject(admin, key(), new BigDecimal("25000"), "Prefund settlement fixture")
                .transactionReference()).isNotBlank();
        before = settlementSnapshot(card, customer);
        failAtJournalCommit("CREDIT_CARD_CREDIT_SETTLEMENT");
        try {
            mvc.perform(authorized(customer, settleCredit(card, destination, 19990, idempotency, proof)))
                    .andExpect(status().isInternalServerError());
            assertThat(settlementSnapshot(card, customer)).isEqualTo(before);
        } finally {
            removeJournalFailure();
        }

        var requests = race(authorized(customer, settleCredit(card, destination, 19990, idempotency, proof)),
                authorized(customer, settleCredit(card, destination, 19990, idempotency, proof)));
        assertThat(requests).extracting(result -> result.getResponse().getStatus()).containsExactly(200, 200);
        assertThat(body(requests.getFirst())).isEqualTo(body(requests.getLast()));
        var reference = body(requests.getFirst()).get("transactionReference").asString();
        var settlement = financialDashboard.branch(admin, branch, dates).activity().creditCardCreditSettlements();
        var settlements = activity(dates, Type.CREDIT_CARD_CREDIT_SETTLEMENT, branch, Status.SUCCESS);
        assertThat(settlements.totalElements()).isEqualTo(settlement.count());
        assertThat(settlements.items()).filteredOn(item -> item.transactionReference().equals(reference))
                .singleElement().satisfies(item -> assertThat(item.amount()).isEqualByComparingTo("19990.00"));
        assertThat(settlements.items().stream().map(item -> item.amount()).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo(settlement.amount());
        var bankSettlements = activity(dates, Type.CREDIT_CARD_CREDIT_SETTLEMENT, null, Status.SUCCESS);
        var bankSettlement = financialDashboard.bank(admin, dates).activity().creditCardCreditSettlements();
        assertThat(bankSettlements.totalElements()).isEqualTo(bankSettlement.count());
        assertThat(bankSettlements.items().stream().map(item -> item.amount()).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo(bankSettlement.amount());
        mvc.perform(authorized(admin, get("/api/v1/admin/ledger/central/movements").param("type", "CREDIT_CARD_CREDIT_SETTLEMENT")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].transactionReference", org.hamcrest.Matchers.hasItem(reference)));
        assertThat(journal(reference)).containsExactlyInAnyOrder("CENTRAL_FUNDING:CREDIT:19990.00",
                "CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY:DEBIT:19990.00",
                "CUSTOMER_DEPOSIT_BACKING:" + branch + ":DEBIT:19990.00",
                "CUSTOMER_DEPOSIT_LIABILITY:" + branch + ":CREDIT:19990.00");
        assertThat(jdbc.sql("""
                SELECT count(*) FROM financial_transaction f
                JOIN central_ledger_movement m ON m.financial_transaction_id = f.id
                JOIN transaction_account_effect e ON e.financial_transaction_id = f.id
                JOIN branch_financial_movement b ON b.financial_transaction_id = f.id
                WHERE f.credit_card_id = :card AND f.transaction_type = 'CREDIT_CARD_CREDIT_SETTLEMENT'
                    AND m.previous_balance - m.resulting_balance = 19990 AND e.account_id = :destination
                    AND e.direction = 'CREDIT' AND e.resulting_balance = 20010 AND b.direction = 'INCREASE' AND b.amount = 19990
                """).param("card", card).param("destination", destination).query(Long.class).single()).isOne();
        assertThat(jdbc.sql("SELECT credit_balance FROM credit_card WHERE id = :card").param("card", card)
                .query(BigDecimal.class).single()).isEqualByComparingTo("0.00");
        mvc.perform(authorized(customer, post(path + "/closure"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void redemptionAndSettlementSerializeAgainstTheExactCreditBalance(boolean settlementWins) throws Exception {
        var initialFreeze = clock.frozen.get();
        clock.freeze(postingFixtureTime());
        try (var executor = Executors.newSingleThreadExecutor()) {
            setPolicy(false, true, new CreditCardPolicy.Rewards(1, BigDecimal.ONE, Map.of("GENERAL", BigDecimal.valueOf(2))));
            var fixture = newCutoffCard();
            String rewardsPath = CARDS + "/" + fixture.card() + "/rewards/redemptions";
            mvc.perform(authorized(fixture.customer(), withBody(post(rewardsPath), Map.of("points", 12))
                    .header("Idempotency-Key", key()))).andExpect(status().isOk()).andExpect(jsonPath("$.creditBalance").value(2));
            String key = key();
            var issued = mvc.perform(authorized(fixture.customer(), settleCredit(fixture.card(), fixture.account(), 2, key, null)))
                    .andExpect(status().isAccepted()).andReturn();
            String proof = verify(fixture.customer(), fixture.card(), "CREDIT_SETTLEMENT", issued);
            var settle = authorized(fixture.customer(), settleCredit(fixture.card(), fixture.account(), 2, key, proof));
            var redeem = authorized(fixture.customer(), withBody(post(rewardsPath), Map.of("points", 8)).header("Idempotency-Key", key()));
            var other = new TransactionTemplate(transactions).execute(tx -> {
                try {
                    mvc.perform(settlementWins ? settle : redeem).andExpect(status().isOk());
                } catch (Exception failure) {
                    throw new AssertionError("First credit operation failed", failure);
                }
                var pending = executor.submit(() -> mvc.perform(settlementWins ? redeem : settle).andReturn());
                awaitBlockedReview();
                return pending;
            });
            var result = other.get(10, TimeUnit.SECONDS);
            assertThat(result.getResponse().getStatus()).isEqualTo(settlementWins ? 200 : 409);
            if (!settlementWins) {
                assertThat(body(result).get("code").asString()).isEqualTo("CREDIT_CARD_SETTLEMENT_BALANCE_CHANGED");
            }
            assertThat(jdbc.sql("SELECT credit_balance FROM credit_card WHERE id = :card").param("card", fixture.card())
                    .query(BigDecimal.class).single()).isEqualByComparingTo(settlementWins ? "8" : "10");
            assertThat(jdbc.sql("""
                    SELECT count(*) FROM financial_transaction WHERE credit_card_id = :card AND transaction_type = 'CREDIT_CARD_CREDIT_SETTLEMENT'
                    """).param("card", fixture.card()).query(Long.class).single()).isEqualTo(settlementWins ? 1 : 0);
        } finally {
            clock.frozen.set(initialFreeze);
        }
    }

    @Test
    void countBasedCardPagesKeepOwnershipLimitsAndOverflowSafeTotals() throws Exception {
        var customer = customerInBranch(75);
        var stranger = actor(UserRole.CUSTOMER);
        var card = activeCard(customer);
        for (String path : List.of("/billing-cycles", "/payments", "/rewards/history")) {
            String history = CARDS + "/" + card + path;
            mvc.perform(authorized(customer, get(history).param("to", "2000-01-01")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty())
                    .andExpect(jsonPath("$.page").value(0)).andExpect(jsonPath("$.pageSize").value(20))
                    .andExpect(jsonPath("$.totalElements").value(0)).andExpect(jsonPath("$.totalPages").value(0));
            for (String invalid : List.of("0", "101")) {
                mvc.perform(authorized(customer, get(history).param("pageSize", invalid))).andExpect(status().isBadRequest());
            }
            mvc.perform(authorized(stranger, get(history))).andExpect(status().isNotFound());
        }
        long count = Long.MAX_VALUE;
        long expected = count / 2 + 1;
        for (Object page : List.of(new CreditCardBilling.Page(List.of(), 0, 2, count),
                new CreditCardPayments.Page(List.of(), 0, 2, count), new CreditCardRewards.Page(List.of(), 0, 2, count))) {
            assertThat(json.valueToTree(page).path("totalPages").asLong()).isEqualTo(expected);
        }
    }

    @Test
    void rewardsKeepLotValuesAndExcessRedemptionFundsTheNextPurchase() throws Exception {
        setPolicy(false, true, new CreditCardPolicy.Rewards(30, new BigDecimal("0.25"), Map.of("GENERAL", BigDecimal.valueOf(2))));
        var customer = customerInBranch(75);
        var card = activeCard(customer);
        mvc.perform(authorized(customer, purchase(card, "10", false, "1234", key(), null))).andExpect(status().isOk());
        setPolicy(false, true, new CreditCardPolicy.Rewards(30, BigDecimal.ONE, Map.of("GENERAL", BigDecimal.valueOf(2))));
        mvc.perform(authorized(customer, purchase(card, "10", false, "1234", key(), null))).andExpect(status().isOk());
        String rewardPath = CARDS + "/" + card + "/rewards";
        mvc.perform(authorized(customer, get(rewardPath))).andExpect(status().isOk())
                .andExpect(jsonPath("$.availablePoints").value(40)).andExpect(jsonPath("$.availableValue").value(25));
        mvc.perform(authorized(customer, get(rewardPath + "/history").param("pageSize", "1").param("page", "2")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.page").value(2)).andExpect(jsonPath("$.pageSize").value(1))
                .andExpect(jsonPath("$.totalElements").value(2)).andExpect(jsonPath("$.totalPages").value(2));
        mvc.perform(authorized(customer, get(rewardPath + "/history").param("to", "2000-01-01")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0))
                .andExpect(jsonPath("$.totalPages").value(0));
        String redeemKey = key();
        var first = mvc.perform(authorized(customer, withBody(post(rewardPath + "/redemptions"), Map.of("points", 25))
                .header("Idempotency-Key", redeemKey))).andExpect(status().isOk())
                .andExpect(jsonPath("$.value").value(10)).andExpect(jsonPath("$.debtReduction").value(10)).andReturn();
        assertThat(journal(body(first).get("transactionReference").asString())).containsExactlyInAnyOrder(
                "REWARDS_LIABILITY:DEBIT:10.00", "CREDIT_CARD_RECEIVABLES:CREDIT:10.00");
        assertThat(body(mvc.perform(authorized(customer, withBody(post(rewardPath + "/redemptions"), Map.of("points", 25))
                .header("Idempotency-Key", redeemKey))).andExpect(status().isOk()).andReturn())).isEqualTo(body(first));
        var second = mvc.perform(authorized(customer, withBody(post(rewardPath + "/redemptions"), Map.of("points", 15))
                .header("Idempotency-Key", key()))).andExpect(status().isOk()).andExpect(jsonPath("$.creditBalance").value(5)).andReturn();
        assertThat(journal(body(second).get("transactionReference").asString())).containsExactlyInAnyOrder(
                "REWARDS_LIABILITY:DEBIT:15.00", "CREDIT_CARD_RECEIVABLES:CREDIT:10.00",
                "CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY:CREDIT:5.00");
        var purchase = mvc.perform(authorized(customer, purchase(card, "4", false, "1234", key(), null)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.creditBalanceAppliedAmount").value(4))
                .andExpect(jsonPath("$.outstandingAmount").value(0)).andReturn();
        assertThat(journal(body(purchase).get("transactionReference").asString())).containsExactlyInAnyOrder(
                "CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY:DEBIT:4.00", "MERCHANT_SETTLEMENT_CLEARING:CREDIT:4.00");
        mvc.perform(authorized(customer, post(CARDS + "/" + card + "/closure"))).andExpect(status().isConflict());
    }

    @Test
    void selectedPaymentSourceBlocksClosureUntilTheCustomerRemovesIt() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID source = zeroBalanceAccount(customer);
        trust(customer, 75);
        var card = issue(customer);
        String path = CARDS + "/" + card + "/automatic-payment-account";
        var linked = mvc.perform(authorized(customer, withBody(put(path), Map.of("accountId", source))))
                .andExpect(status().isAccepted()).andReturn();
        String linkProof = verify(customer, card, "AUTOPAY", linked);
        mvc.perform(authorized(customer, withBody(put(path), Map.of("accountId", source, "verificationChallengeId", linkProof))))
                .andExpect(status().isOk());
        mvc.perform(authorized(customer, withBody(post("/api/v1/account-closure-requests"), Map.of("accountId", source))
                .header("Idempotency-Key", key()))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ACCOUNT_NOT_ELIGIBLE_FOR_CLOSURE"));
        var removed = mvc.perform(authorized(customer, withBody(put(path), json.createObjectNode().putNull("accountId"))))
                .andExpect(status().isAccepted()).andReturn();
        String removeProof = verify(customer, card, "AUTOPAY", removed);
        mvc.perform(authorized(customer, withBody(put(path), json.createObjectNode().putNull("accountId")
                .put("verificationChallengeId", removeProof)))).andExpect(status().isOk());
        mvc.perform(authorized(customer, post(CARDS + "/" + card + "/closure"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
    }

    @ParameterizedTest
    @CsvSource({"CUSTOMER,true", "CUSTOMER,false", "MANAGER,true", "MANAGER,false", "CLOSURE,true", "CLOSURE,false"})
    void paymentSourceAssignmentSerializesWithAccountLifecycle(String operation, boolean assignmentWins) throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID source = zeroBalanceAccount(customer);
        trust(customer, 75);
        UUID card = issue(customer);
        String selectionPath = CARDS + "/" + card + "/automatic-payment-account";
        var challenge = mvc.perform(authorized(customer, withBody(put(selectionPath), Map.of("accountId", source))))
                .andExpect(status().isAccepted()).andReturn();
        String proof = verify(customer, card, "AUTOPAY", challenge);
        var assignment = authorized(customer, withBody(put(selectionPath), Map.of("accountId", source, "verificationChallengeId", proof)));
        var lifecycle = accountLifecycleRequest(operation, customer, source);
        var first = assignmentWins ? assignment : lifecycle;
        var second = assignmentWins ? lifecycle : assignment;
        var before = protectedBalances(customer);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var losingOperation = new TransactionTemplate(transactions).execute(tx -> {
                try {
                    mvc.perform(first).andExpect(status().isOk());
                } catch (Exception failure) {
                    throw new AssertionError("Expected the first operation to complete under the held account lock", failure);
                }
                var result = executor.submit(() -> mvc.perform(second).andReturn());
                awaitBlockedReview();
                return result;
            });
            var rejected = losingOperation.get(10, TimeUnit.SECONDS);
            assertThat(rejected.getResponse().getStatus()).isEqualTo(409);
            assertThat(body(rejected).get("code").asString()).isEqualTo(assignmentWins
                    ? operation.equals("CLOSURE") ? "ACCOUNT_NOT_ELIGIBLE_FOR_CLOSURE" : "ACCOUNT_SUSPENSION_NOT_ALLOWED"
                    : "INVALID_PAYMENT_ACCOUNT");
        }

        String expected = assignmentWins ? "ACTIVE" : operation.equals("CLOSURE") ? "CLOSURE_COOLING" : "SUSPENDED";
        assertThat(jdbc.sql("SELECT status FROM account WHERE id = :source").param("source", source).query(String.class).single())
                .isEqualTo(expected);
        assertThat(jdbc.sql("SELECT coalesce(automatic_payment_account_id::text, '') FROM credit_card WHERE id = :card")
                .param("card", card).query(String.class).single()).isEqualTo(assignmentWins ? source.toString() : "");
        assertThat(protectedBalances(customer)).isEqualTo(before);
    }

    private MockHttpServletRequestBuilder accountLifecycleRequest(String operation, Actor customer, UUID source) throws Exception {
        if (operation.equals("MANAGER")) {
            return authorized(branchManager, withBody(post("/api/v1/manager/branches/" + branch + "/accounts/" + source + "/suspension"),
                    Map.of("duration", Map.of("unit", "HOURS", "value", 24), "reason", "Concurrency fixture"))
                    .header("Idempotency-Key", key()));
        }
        if (operation.equals("CLOSURE")) {
            jdbc.sql("UPDATE bank_configuration SET account_closure_request_validity_hours = 24 WHERE id = 1").update();
            var request = mvc.perform(authorized(customer, withBody(post("/api/v1/account-closure-requests"), Map.of("accountId", source))
                    .header("Idempotency-Key", key()))).andExpect(status().isCreated()).andReturn();
            return authorized(branchManager, withBody(post("/api/v1/manager/branches/" + branch + "/account-closure-requests/"
                    + body(request).get("requestId").asString() + "/decision"), Map.of("decision", "APPROVE"))
                    .header("Idempotency-Key", key()));
        }
        String account = "/api/v1/accounts/" + source;
        String idempotency = key();
        var issued = mvc.perform(authorized(customer, withBody(post(account + "/lifecycle-verification"),
                Map.of("operation", "SUSPEND", "durationHours", 24)).header("Idempotency-Key", idempotency)))
                .andExpect(status().isOk()).andReturn();
        var challenge = body(issued).get("challengeId").asString();
        mvc.perform(authorized(customer, withBody(post(account + "/lifecycle-verification/" + challenge + "/verify"),
                Map.of("code", takeCode(customer))))).andExpect(status().isOk());
        return authorized(customer, withBody(post(account + "/suspend"), Map.of("durationHours", 24, "verificationChallengeId", challenge))
                .header("Idempotency-Key", idempotency));
    }

    @Test
    @Order(Integer.MAX_VALUE - 3)
    void dashboardShowsOnlyUnpaidBilledBalancesAndOrdersSameDayDues() throws Exception {
        clock.freeze(postingFixtureTime());
        var owner = customerInBranch(75);
        var first = newCutoffCard(owner);
        var second = newCutoffCard(owner);
        var foreign = newCutoffCard();
        assertThat(dashboard(owner).path("nearestDues").isEmpty()).isTrue();
        var day = date(first.cycle(), "cycle_end_date");
        var end = day.atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant();
        clock.freeze(end);
        for (var fixture : List.of(first, second, foreign)) {
            billing.closeElapsed(fixture.card());
        }
        payAt(first, "2.01", end.plusSeconds(1));
        var partial = dashboard(owner);
        assertThat(partial.path("creditCards").valueStream().map(card -> card.path("cardId").asString()).toList())
                .containsExactlyInAnyOrder(first.card().toString(), second.card().toString());
        assertThat(partial.path("dueTotals").path("creditCards").path("nonOverdueAmount").decimalValue())
                .isEqualByComparingTo("17.99");
        assertThat(partial.path("nearestDues").valueStream().map(due -> due.path("productId").asString()).toList())
                .containsExactlyElementsOf(java.util.stream.Stream.of(first.card(), second.card()).map(UUID::toString).sorted().toList());
        var firstDue = partial.path("nearestDues").valueStream()
                .filter(due -> due.path("productId").asString().equals(first.card().toString())).findFirst().orElseThrow();
        assertThat(firstDue.path("amount").decimalValue()).isEqualByComparingTo("7.99");
        assertThat(firstDue.path("overdue").asBoolean()).isFalse();
        String drillDown = firstDue.path("detailPath").asString();
        mvc.perform(authorized(owner, get(drillDown))).andExpect(status().isOk());
        mvc.perform(authorized(foreign.customer(), get(drillDown))).andExpect(status().isNotFound());

        var cutoff = date(first.cycle(), "due_date").plusDays(1).atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant();
        clock.freeze(cutoff);
        var overdue = dashboard(owner);
        assertThat(overdue.path("dueTotals").path("creditCards").path("overdueAmount").decimalValue()).isEqualByComparingTo("17.99");
        assertThat(overdue.path("dueTotals").path("creditCards").path("nonOverdueAmount").decimalValue()).isEqualByComparingTo("0.00");
        payAt(first, "7.99", cutoff.plusSeconds(1));
        var settled = dashboard(owner);
        assertThat(settled.path("nearestDues").valueStream().map(due -> due.path("obligationId").asString()).toList())
                .containsExactly(second.cycle().toString());
        assertThat(settled.path("creditCards").valueStream()
                .filter(card -> card.path("cardId").asString().equals(first.card().toString())).findFirst().orElseThrow()
                .path("nextUnpaidBill").isNull()).isTrue();
        clock.moveTo(cutoff.plusSeconds(2));
    }

    private JsonNode dashboard(Actor owner) throws Exception {
        return body(mvc.perform(authorized(owner, get("/api/v1/customers/me/dashboard")))
                .andExpect(status().isOk()).andReturn());
    }

    @Test
    @Order(Integer.MAX_VALUE - 2)
    void scoringUsesTheCutoffPolicyAndIncludesRewardSettlementBeforeClosure() throws Exception {
        setPolicy(false, true, new CreditCardPolicy.Rewards(90, BigDecimal.ONE, Map.of("GENERAL", BigDecimal.ONE)),
                false, new CreditCardPolicy.Billing(31, 15, null, BigDecimal.ZERO, BigDecimal.ZERO));
        var owner = customerInBranch(75);
        var full = newCutoffCard(owner);
        var partial = newCutoffCard(owner);
        var emptyOwner = customerInBranch(75);
        var empty = issue(emptyOwner);
        var statement = date(full.cycle(), "cycle_end_date").atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant();
        var cutoff = date(full.cycle(), "due_date").plusDays(1).atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant();

        clock.freeze(statement);
        billing.closeElapsed(full.card());
        billing.closeElapsed(partial.card());
        billing.closeElapsed(empty);
        assertThatThrownBy(() -> jdbc.sql("UPDATE credit_card_billing_cycle SET closed_score_pending = true WHERE id = :id")
                .param("id", full.cycle()).update()).isInstanceOf(DataIntegrityViolationException.class);
        mvc.perform(authorized(emptyOwner, post(CARDS + "/" + empty + "/closure"))).andExpect(status().isOk());

        clock.freeze(cutoff.minus(Duration.ofHours(1)));
        assertThat(payments.automatic(full.card(), full.cycle())).isEqualTo(CreditCardPayments.AutomaticRun.COMPLETED);
        payAt(partial, "0.20", cutoff.minusNanos(2000));
        payAt(partial, "0.30", cutoff.minusNanos(1000));
        var fullPath = CARDS + "/" + full.card();
        mvc.perform(authorized(owner, withBody(post(fullPath + "/rewards/redemptions"), Map.of("points", 10))
                .header("Idempotency-Key", key()))).andExpect(status().isOk());
        mvc.perform(authorized(owner, post(fullPath + "/closure"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
        assertThat(jdbc.sql("SELECT closed_score_pending FROM credit_card_billing_cycle WHERE id = :id")
                .param("id", full.cycle()).query(Boolean.class).single()).isTrue();
        assertThat(scoreDecision(full.cycle())).isEmpty();
        assertThat(scoreDecision(partial.cycle())).isEmpty();
        assertThat(trustValue(owner)).isEqualTo(75);
        int financialRows = financialRows(full.card(), partial.card(), empty);

        clock.freeze(cutoff.plusNanos(1000));
        var newerPolicy = setFullStatementWeight(9);
        try {
            var job = new CreditCardMaintenanceRequested(() -> Integer.MAX_VALUE);
            assertThatThrownBy(() -> jdbc.sql("UPDATE credit_card_billing_cycle SET closed_score_pending = false WHERE id = :id")
                    .param("id", full.cycle()).update()).isInstanceOf(DataIntegrityViolationException.class)
                    .hasStackTraceContaining("must match its card owner and cutoff outcome");
            try (var connection = dataSource.getConnection();
                 var lock = connection.prepareStatement("SELECT id FROM credit_card_billing_cycle WHERE id = ? FOR UPDATE")) {
                connection.setAutoCommit(false);
                lock.setObject(1, full.cycle());
                try (var locked = lock.executeQuery()) {
                    assertThat(locked.next()).isTrue();
                    assertThatThrownBy(() -> maintenance.run(job)).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("Credit card maintenance incomplete");
                    assertThat(scoreDecision(full.cycle())).isEmpty();
                } finally {
                    connection.rollback();
                }
            }
            var start = new CountDownLatch(1);
            try (var threads = Executors.newFixedThreadPool(2)) {
                var first = threads.submit(() -> {
                    start.await();
                    maintenance.run(job);
                    return null;
                });
                var second = threads.submit(() -> {
                    start.await();
                    maintenance.run(job);
                    return null;
                });
                start.countDown();
                first.get(15, TimeUnit.SECONDS);
                second.get(15, TimeUnit.SECONDS);
            }
            maintenance.run(job);
            var fullDecision = scoreDecision(full.cycle()).getFirst();
            assertThat(fullDecision.outcome()).isEqualTo("STATEMENT_PAID_IN_FULL");
            assertThat(fullDecision.weight()).isOne();
            assertThat(fullDecision.cutoff()).isEqualTo(cutoff);
            assertThat(fullDecision.policyVersion()).isLessThan(newerPolicy.version());
            assertThat(scoreDecision(partial.cycle())).singleElement().satisfies(decision -> {
                assertThat(decision.outcome()).isEqualTo("STATEMENT_MINIMUM_MET");
                assertThat(decision.weight()).isZero();
                assertThat(decision.policyVersion()).isEqualTo(fullDecision.policyVersion());
            });
            assertThat(trustValue(owner)).isEqualTo(76);
            assertThat(trustValue(emptyOwner)).isEqualTo(75);
            assertThat(jdbc.sql("""
                    SELECT closed_score_pending OR assessed_at IS NOT NULL FROM credit_card_billing_cycle WHERE id = :id
                    """).param("id", full.cycle()).query(Boolean.class).single()).isFalse();
            assertThat(assessedTerms(partial.cycle())).containsExactly("0.50", "9.50", "0", "0.00", "0.00");
            assertThat(financialRows(full.card(), partial.card(), empty)).isEqualTo(financialRows);
        } finally {
            setFullStatementWeight(1);
            clock.moveTo(cutoff.plusSeconds(1));
        }
    }

    @Test
    @Order(Integer.MAX_VALUE - 1)
    void laterEligibilityUsesCurrentScoreAndManagerStillSeesTheSubmittedScore() throws Exception {
        var owner = customerInBranch(60);
        var fixture = newCutoffCard(owner);
        var statement = date(fixture.cycle(), "cycle_end_date").atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant();
        var cutoff = date(fixture.cycle(), "due_date").plusDays(1).atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant();
        clock.freeze(statement);
        billing.closeElapsed(fixture.card());
        clock.freeze(cutoff.minusSeconds(60));
        String application = body(mvc.perform(authorized(owner, application(branch, key())))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.submittedTrustScore").doesNotExist())
                .andReturn()).get("applicationId").asString();
        clock.freeze(cutoff);
        billing.assess(fixture.card(), fixture.cycle());
        assertThat(trustValue(owner)).isEqualTo(55);
        mvc.perform(authorized(branchManager, get(reviewPath(application)))).andExpect(status().isOk())
                .andExpect(jsonPath("$.submittedTrustScore").value(60));
        mvc.perform(authorized(admin, get(reviewPath(application)))).andExpect(status().isForbidden());
        mvc.perform(authorized(branchManager, approve(application))).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("CARD_NOT_ELIGIBLE"));
        mvc.perform(authorized(owner, application(branch, key()))).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("CARD_NOT_ELIGIBLE"));
        mvc.perform(authorized(owner, get(CARDS + "/" + fixture.card())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
        clock.moveTo(cutoff.plusSeconds(1));
    }

    @Test
    @Order(Integer.MAX_VALUE)
    void billingRepaysOldestObligationsAssessesCutoffAndExpiresRewardLiability() throws Exception {
        setPolicy(false, true, new CreditCardPolicy.Rewards(1, new BigDecimal("0.25"), Map.of("GENERAL", BigDecimal.ONE)));
        var customer = customerInBranch(75);
        UUID source = jdbc.sql("""
                SELECT a.id FROM account a JOIN customer c ON c.id = a.customer_id WHERE c.user_account_id = :user
                """).param("user", customer.userId()).query(UUID.class).single();
        var card = activeCard(customer);
        String path = CARDS + "/" + card;
        var charged = mvc.perform(authorized(customer, purchase(card, "10", false, "1234", key(), null)))
                .andExpect(status().isOk()).andReturn();
        UUID first = UUID.fromString(body(charged).get("billingCycleId").asString());
        var lot = jdbc.sql("SELECT id FROM credit_card_reward_lot WHERE credit_card_id = :card")
                .param("card", card).query(UUID.class).single();

        String account = path + "/automatic-payment-account";
        var pending = mvc.perform(authorized(customer, withBody(put(account), Map.of("accountId", source))))
                .andExpect(status().isAccepted()).andReturn();
        var proof = verify(customer, card, "AUTOPAY", pending);
        mvc.perform(authorized(customer, withBody(put(account), Map.of("accountId", source, "verificationChallengeId", proof))))
                .andExpect(status().isOk());

        var competitor = customerInBranch(75);
        UUID raceSource = jdbc.sql("""
                SELECT a.id FROM account a JOIN customer c ON c.id = a.customer_id WHERE c.user_account_id = :user
                """).param("user", competitor.userId()).query(UUID.class).single();
        var raceCard = activeCard(competitor);
        String racePath = CARDS + "/" + raceCard;
        var racePurchase = mvc.perform(authorized(competitor, purchase(raceCard, "5", false, "1234", key(), null)))
                .andExpect(status().isOk()).andReturn();
        UUID raceCycle = UUID.fromString(body(racePurchase).get("billingCycleId").asString());
        var raceLinked = mvc.perform(authorized(competitor, withBody(put(racePath + "/automatic-payment-account"),
                Map.of("accountId", raceSource)))).andExpect(status().isAccepted()).andReturn();
        mvc.perform(authorized(competitor, withBody(put(racePath + "/automatic-payment-account"),
                Map.of("accountId", raceSource, "verificationChallengeId", verify(competitor, raceCard, "AUTOPAY", raceLinked)))))
                .andExpect(status().isOk());

        var lateCustomer = customerInBranch(75);
        UUID lateSource = jdbc.sql("SELECT id FROM account WHERE customer_id = (SELECT id FROM customer WHERE user_account_id = :user)")
                .param("user", lateCustomer.userId()).query(UUID.class).single();
        UUID lateCard = activeCard(lateCustomer);
        var latePurchase = mvc.perform(authorized(lateCustomer, purchase(lateCard, "7", false, "1234", key(), null)))
                .andExpect(status().isOk()).andReturn();
        UUID lateCycle = UUID.fromString(body(latePurchase).get("billingCycleId").asString());
        var early = newCutoffCard();
        var atCutoff = newCutoffCard();
        var afterCutoff = newCutoffCard();
        var suspendedSource = legacyAutomaticSource(false);
        var closedSource = legacyAutomaticSource(true);

        LocalDate statementDate = date(first, "cycle_end_date");
        clock.moveTo(statementDate.atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).plusMinutes(5).toInstant());
        var job = new CreditCardMaintenanceRequested(() -> 120_000);
        maintenance.run(job);
        maintenance.run(job);
        mvc.perform(authorized(customer, get(path + "/billing-cycles/" + first))).andExpect(status().isOk())
                .andExpect(jsonPath("$.statementAmount").value(10)).andExpect(jsonPath("$.minimumDue").value(0.50));
        mvc.perform(authorized(customer, get(path + "/billing-cycles").param("from", statementDate.toString())
                .param("to", statementDate.toString()).param("pageSize", "2").param("page", "1")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.totalElements").value(1)).andExpect(jsonPath("$.totalPages").value(1));
        setPolicy(false, true, new CreditCardPolicy.Rewards(1, BigDecimal.ONE, Map.of("GENERAL", BigDecimal.valueOf(2))));
        var closureRewards = newCutoffCard();
        String rewardClosurePath = CARDS + "/" + closureRewards.card();
        mvc.perform(authorized(closureRewards.customer(), withBody(post(rewardClosurePath + "/rewards/redemptions"), Map.of("points", 10))
                .header("Idempotency-Key", key()))).andExpect(status().isOk()).andExpect(jsonPath("$.creditBalance").value(0));
        mvc.perform(authorized(closureRewards.customer(), post(rewardClosurePath + "/closure"))).andExpect(status().isConflict());

        mvc.perform(authorized(customer, withBody(post(path + "/payments"), Map.of("sourceAccountId", source, "amount", 11))
                .header("Idempotency-Key", key()))).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("PAYMENT_EXCEEDS_OUTSTANDING"));
        setPolicy(false, true, null, true);
        var manualKey = key();
        var paymentBody = json.createObjectNode().put("sourceAccountId", source.toString()).put("amount", 1);
        var authorization = mvc.perform(authorized(customer, withBody(post(path + "/payments"), paymentBody)
                .header("Idempotency-Key", manualKey))).andExpect(status().isAccepted()).andReturn();
        paymentBody.put("verificationChallengeId", verify(customer, card, "REPAYMENT", authorization));
        var payment = mvc.perform(authorized(customer, withBody(post(path + "/payments"), paymentBody)
                .header("Idempotency-Key", manualKey))).andExpect(status().isOk()).andReturn();
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        NotificationAssertions.expect(jdbc, NotificationType.CARD_PAYMENT_SUCCEEDED,
                NotificationAssertions.transaction(jdbc, body(payment).get("transactionReference").asString()), customer.userId());
        setPolicy(false, true, new CreditCardPolicy.Rewards(1, new BigDecimal("0.25"), Map.of("GENERAL", BigDecimal.ONE)));
        assertThat(journal(body(payment).get("transactionReference").asString())).containsExactlyInAnyOrder(
                "CREDIT_CARD_RECEIVABLES:CREDIT:1.00", "CREDIT_CARD_REPAYMENT_BACKING:DEBIT:1.00",
                "CUSTOMER_DEPOSIT_LIABILITY:" + branch + ":DEBIT:1.00", "CUSTOMER_DEPOSIT_BACKING:" + branch + ":CREDIT:1.00");

        LocalDate dueDate = date(first, "due_date");
        clock.moveTo(dueDate.atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).plusMinutes(5).toInstant());
        payments.automatic(card, first);
        payments.automatic(card, first);
        assertIneligibleAutomaticSource(suspendedSource);
        assertIneligibleAutomaticSource(closedSource);
        mvc.perform(authorized(closureRewards.customer(), post(rewardClosurePath + "/closure"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
        var expiryReference = jdbc.sql("""
                SELECT transaction_reference FROM financial_transaction WHERE credit_card_id = :card AND transaction_type = 'CREDIT_CARD_REWARD_EXPIRY'
                """).param("card", closureRewards.card()).query(String.class).single();
        assertThat(journal(expiryReference)).containsExactlyInAnyOrder("REWARDS_LIABILITY:DEBIT:10.00", "REWARDS_EXPENSE:CREDIT:10.00");
        assertThat(payments.automatic(early.card(), early.cycle())).isEqualTo(CreditCardPayments.AutomaticRun.COMPLETED);
        mvc.perform(authorized(early.customer(), get(CARDS + "/" + early.card() + "/billing-cycles/" + early.cycle())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.automaticPaymentOutcome").value("NO_PAYMENT_ACCOUNT"));
        var start = new CountDownLatch(1);
        var manualRaceRequest = authorized(competitor, withBody(post(racePath + "/payments"),
                Map.of("sourceAccountId", raceSource, "amount", 5)).header("Idempotency-Key", key()));
        try (var threads = Executors.newFixedThreadPool(2)) {
            var automatic = threads.submit(() -> {
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Automatic payment did not start");
                payments.automatic(raceCard, raceCycle);
                return null;
            });
            var manual = threads.submit(() -> {
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Manual payment did not start");
                return mvc.perform(manualRaceRequest).andReturn();
            });
            start.countDown();
            assertThat(manual.get(10, TimeUnit.SECONDS).getResponse().getStatus()).isIn(200, 422);
            automatic.get(10, TimeUnit.SECONDS);
        }
        assertThat(jdbc.sql("SELECT balance FROM account WHERE id = :account").param("account", raceSource)
                .query(BigDecimal.class).single()).isEqualByComparingTo("15");
        assertThat(jdbc.sql("""
                SELECT count(*) FROM financial_transaction WHERE credit_card_id = :card
                    AND transaction_type = 'CREDIT_CARD_PAYMENT' AND status = 'SUCCESS'
                """).param("card", raceCard).query(Long.class).single()).isOne();
        mvc.perform(authorized(customer, get(path + "/billing-cycles/" + first))).andExpect(status().isOk())
                .andExpect(jsonPath("$.paidAmount").value(10)).andExpect(jsonPath("$.automaticPaymentOutcome").value("PAID"));
        for (String rail : List.of("CREDIT_CARD_MANUAL_PAYMENT", "CREDIT_CARD_AUTOMATIC_PAYMENT")) {
            mvc.perform(authorized(customer, get("/api/v1/accounts/" + source + "/transactions")
                    .param("transactionType", "CREDIT_CARD_PAYMENT").param("transferMethod", rail)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                    .andExpect(jsonPath("$.items[0].transferMethod").value(rail));
        }
        assertThat(jdbc.sql("SELECT balance FROM account WHERE id = :source").param("source", source)
                .query(BigDecimal.class).single()).isEqualByComparingTo("10");

        Instant cutoff = dueDate.plusDays(1).atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant();
        payAt(early, "10.00", cutoff.minusNanos(1000));
        payAt(atCutoff, "0.50", cutoff);
        payAt(afterCutoff, "0.50", cutoff.plusNanos(1000));
        billing.assess(early.card(), early.cycle());
        billing.assess(atCutoff.card(), atCutoff.cycle());
        clock.freeze(cutoff.plusSeconds(2));
        setPolicy(false, true, null, false, new CreditCardPolicy.Billing(31, 15, null, new BigDecimal("10"), new BigDecimal("700")));
        clock.freeze(cutoff.plusSeconds(30));
        billing.assess(afterCutoff.card(), afterCutoff.cycle());
        var onTimeTerms = assessedTerms(atCutoff.cycle());
        assertThat(assessedTerms(afterCutoff.cycle())).isEqualTo(onTimeTerms);
        assertThat(onTimeTerms).containsExactly("0.00", "10.00", "3", "0.30", "500.00");
        assertThat(assessedTerms(early.cycle())).containsExactly("10.00", "0.00", "3", "0.00", "0.00");
        assertThat(scoreDecision(early.cycle())).singleElement().extracting(ScoreDecision::weight).isEqualTo(1);
        assertThat(scoreDecision(atCutoff.cycle())).singleElement().extracting(ScoreDecision::weight).isEqualTo(-5);
        assertThat(scoreDecision(afterCutoff.cycle())).singleElement().extracting(ScoreDecision::weight).isEqualTo(-5);
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.CARD_PAYMENT_OVERDUE, afterCutoff.cycle(),
                afterCutoff.customer().userId());
        mvc.perform(authorized(early.customer(), post(CARDS + "/" + early.card() + "/closure")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CLOSED"));
        assertThat(jdbc.sql("SELECT closed_score_pending FROM credit_card_billing_cycle WHERE id = :id")
                .param("id", early.cycle()).query(Boolean.class).single()).isFalse();
        assertThat(scoreDecision(early.cycle())).hasSize(1);
        setPolicy(false, true, new CreditCardPolicy.Rewards(1, new BigDecimal("0.25"), Map.of("GENERAL", BigDecimal.ONE)));
        clock.moveTo(cutoff.plusSeconds(31));

        var secondPurchase = mvc.perform(authorized(customer, purchase(card, "14.01", false, "1234", key(), null)))
                .andExpect(status().isOk()).andReturn();
        UUID second = UUID.fromString(body(secondPurchase).get("billingCycleId").asString());
        LocalDate secondEnd = date(second, "cycle_end_date");
        clock.moveTo(secondEnd.atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).plusMinutes(5).toInstant());
        billing.closeElapsed(card);
        mvc.perform(authorized(lateCustomer, withBody(post(CARDS + "/" + lateCard + "/payments"),
                Map.of("sourceAccountId", lateSource, "amount", 7)).header("Idempotency-Key", key()))).andExpect(status().isOk());
        assertThat(payments.automatic(lateCard, lateCycle)).isEqualTo(CreditCardPayments.AutomaticRun.MISSED_WINDOW);
        assertThat(payments.automatic(lateCard, lateCycle)).isEqualTo(CreditCardPayments.AutomaticRun.COMPLETED);
        mvc.perform(authorized(lateCustomer, get(CARDS + "/" + lateCard + "/billing-cycles/" + lateCycle)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.automaticPaymentOutcome").value("MISSED_WINDOW"));
        assertThat(jdbc.sql("SELECT balance FROM account WHERE id = :account").param("account", lateSource)
                .query(BigDecimal.class).single()).isEqualByComparingTo("13");
        LocalDate secondDue = date(second, "due_date");
        clock.moveTo(secondDue.atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).plusMinutes(5).toInstant());
        payments.automatic(card, second);
        mvc.perform(authorized(customer, get(path + "/billing-cycles/" + second))).andExpect(status().isOk())
                .andExpect(jsonPath("$.automaticPaymentOutcome").value("INSUFFICIENT_FUNDS"));
        mvc.perform(authorized(customer, get(path + "/payments").param("status", "FAILED")
                .param("method", "CREDIT_CARD_AUTOMATIC_PAYMENT").param("sourceAccountId", source.toString())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.totalPages").value(1))
                .andExpect(jsonPath("$.items[0].failureCode").value("INSUFFICIENT_FUNDS"));
        mvc.perform(authorized(customer, get(path + "/payments").param("status", "FAILED").param("page", "1")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.totalElements").value(1)).andExpect(jsonPath("$.totalPages").value(1));
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        UUID declinedPayment = jdbc.sql("""
                SELECT id FROM financial_transaction WHERE credit_card_id = :card AND credit_card_billing_cycle_id = :cycle
                    AND transaction_type = 'CREDIT_CARD_PAYMENT' AND status = 'FAILED'
                """).param("card", card).param("cycle", second).query(UUID.class).single();
        NotificationAssertions.expect(jdbc, NotificationType.CARD_PAYMENT_FAILED, declinedPayment, customer.userId());
        mvc.perform(authorized(competitor, get(path + "/payments").param("sourceAccountId", raceSource.toString())))
                .andExpect(status().isNotFound());
        mvc.perform(authorized(customer, get(path + "/payments").param("status", "WAITING")))
                .andExpect(status().isBadRequest());
        clock.moveTo(secondDue.plusDays(1).atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).plusMinutes(5).toInstant());
        UUID openAtAssessment = jdbc.sql("SELECT id FROM credit_card_billing_cycle WHERE credit_card_id = :card AND status = 'OPEN'")
                .param("card", card).query(UUID.class).single();
        UUID purchaseEvent = jdbc.sql("""
                SELECT id FROM financial_transaction WHERE credit_card_billing_cycle_id = :cycle
                    AND transaction_type = 'CREDIT_CARD_PURCHASE' AND status = 'SUCCESS'
                """).param("cycle", second).query(UUID.class).single();
        var beforeAssessment = assessmentSnapshot(card);
        rejectAssessmentWithoutMatchingEvent(second, null);
        rejectAssessmentWithoutMatchingEvent(second, purchaseEvent);
        assertThat(assessmentSnapshot(card)).isEqualTo(beforeAssessment);

        failAtJournalCommit("CREDIT_CARD_ASSESSMENT");
        try {
            assertThatThrownBy(() -> billing.assess(card, second)).isInstanceOf(DataIntegrityViolationException.class)
                    .hasStackTraceContaining("test journal failure");
            assertThat(assessmentSnapshot(card)).isEqualTo(beforeAssessment);
            assertThat(scoreDecision(second)).isEmpty();
        } finally {
            removeJournalFailure();
        }

        jdbc.sql("""
                ALTER TABLE trust_score_history ADD CONSTRAINT test_reject_statement_score
                CHECK (source_id <> '%s'::uuid)
                """.formatted(second)).update();
        try {
            assertThatThrownBy(() -> billing.assess(card, second)).isInstanceOf(DataIntegrityViolationException.class)
                    .hasStackTraceContaining("test_reject_statement_score");
            assertThat(assessmentSnapshot(card)).isEqualTo(beforeAssessment);
            assertThat(scoreDecision(second)).isEmpty();
        } finally {
            jdbc.sql("ALTER TABLE trust_score_history DROP CONSTRAINT test_reject_statement_score").update();
        }

        injectBalancedExtraAssessmentEntries();
        try {
            assertThatThrownBy(() -> billing.assess(card, second)).isInstanceOf(DataIntegrityViolationException.class)
                    .hasStackTraceContaining("Invalid credit card journal");
            assertThat(assessmentSnapshot(card)).isEqualTo(beforeAssessment);
        } finally {
            jdbc.sql("DROP TRIGGER test_extra_assessment_entries ON financial_transaction").update();
            jdbc.sql("DROP FUNCTION test_extra_assessment_entries()").update();
        }

        billing.assess(card, second);
        var afterAssessment = assessmentSnapshot(card);
        billing.assess(card, second);
        assertThat(assessmentSnapshot(card)).isEqualTo(afterAssessment);
        assertThat(scoreDecision(second)).singleElement().extracting(ScoreDecision::weight).isEqualTo(-5);
        String assessmentReference = jdbc.sql("""
                SELECT f.transaction_reference FROM credit_card_billing_cycle c
                JOIN financial_transaction f ON f.id = c.assessment_transaction_id
                WHERE c.id = :cycle AND f.credit_card_billing_cycle_id = :open AND f.credit_card_id = :card
                    AND f.transaction_type = 'CREDIT_CARD_ASSESSMENT' AND f.status = 'SUCCESS'
                """).param("cycle", second).param("open", openAtAssessment).param("card", card).query(String.class).single();
        assertThat(journal(assessmentReference)).containsExactlyInAnyOrder(
                "CREDIT_CARD_RECEIVABLES:DEBIT:500.42", "INTEREST_INCOME:CREDIT:0.42", "FEE_INCOME:CREDIT:500.00");
        mvc.perform(authorized(customer, get(path + "/billing-cycles/" + second))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OVERDUE")).andExpect(jsonPath("$.assessedInterest").value(0.42))
                .andExpect(jsonPath("$.assessedLateFee").value(500)).andExpect(jsonPath("$.statementAmount").value(14.01));
        assertThat(jdbc.sql("SELECT outstanding_amount FROM credit_card WHERE id = :card").param("card", card)
                .query(BigDecimal.class).single()).isEqualByComparingTo("514.43");
        assertThat(jdbc.sql("""
                SELECT sum(remaining_principal + remaining_charges) FROM credit_card_billing_cycle WHERE credit_card_id = :card
                """).param("card", card).query(BigDecimal.class).single()).isEqualByComparingTo("514.43");
        rewards.expire(card, lot);
        rewards.expire(card, lot);
        assertThat(jdbc.sql("SELECT remaining_points FROM credit_card_reward_lot WHERE id = :lot")
                .param("lot", lot).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM credit_card_reward WHERE credit_card_id = :card AND event_type = 'EXPIRE'")
                .param("card", card).query(Long.class).single()).isOne();
        String expiredRewardReference = jdbc.sql("""
                SELECT f.transaction_reference FROM financial_transaction f JOIN credit_card_reward r
                    ON r.financial_transaction_id = f.id
                WHERE r.credit_card_id = :card AND r.event_type = 'EXPIRE'
                """).param("card", card).query(String.class).single();
        assertThat(journal(expiredRewardReference)).containsExactlyInAnyOrder(
                "REWARDS_LIABILITY:DEBIT:2.50", "REWARDS_EXPENSE:CREDIT:2.50");

        UUID third = jdbc.sql("SELECT id FROM credit_card_billing_cycle WHERE credit_card_id = :card AND status = 'OPEN'")
                .param("card", card).query(UUID.class).single();
        clock.moveTo(date(third, "cycle_end_date").atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).plusMinutes(5).toInstant());
        billing.closeElapsed(card);
        var other = account(customer, AccountType.CURRENT);
        UUID payingBranch = jdbc.sql("SELECT branch_id FROM account WHERE id = :account")
                .param("account", other).query(UUID.class).single();
        LocalDate day = LocalDate.ofInstant(clock.instant(), CreditCardBillingCycle.BUSINESS_ZONE);
        var dates = new Dates(day, day);
        var before = financialDashboard.branch(admin, payingBranch, dates);
        var bankBefore = financialDashboard.bank(admin, dates).activity().creditCardPayments();
        mvc.perform(authorized(customer, withBody(post(path + "/payments"), Map.of("sourceAccountId", other, "amount", 20))
                .header("Idempotency-Key", key()))).andExpect(status().isOk())
                .andExpect(jsonPath("$.allocations[0].billingCycleId").value(second.toString()))
                .andExpect(jsonPath("$.allocations[0].amount").value(14.01))
                .andExpect(jsonPath("$.allocations[1].billingCycleId").value(third.toString()))
                .andExpect(jsonPath("$.allocations[1].amount").value(5.99))
                .andExpect(jsonPath("$.outstandingAmount").value(494.43));
        var after = financialDashboard.branch(admin, payingBranch, dates);
        var bankAfter = financialDashboard.bank(admin, dates).activity().creditCardPayments();
        assertThat(bankAfter.count()).isEqualTo(bankBefore.count() + 1);
        assertThat(bankAfter.amount()).isEqualByComparingTo(bankBefore.amount().add(new BigDecimal("20.00")));
        assertThat(after.activity().creditCardPayments().count()).isEqualTo(before.activity().creditCardPayments().count() + 1);
        assertThat(after.activity().creditCardPayments().amount())
                .isEqualByComparingTo(before.activity().creditCardPayments().amount().add(new BigDecimal("20.00")));
        var activity = activity(dates, Type.CREDIT_CARD_PAYMENT, payingBranch, Status.SUCCESS);
        assertThat(activity.totalElements()).isEqualTo(after.activity().creditCardPayments().count());
        assertThat(activity.items().stream().map(item -> item.amount()).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo(after.activity().creditCardPayments().amount());
        var bankActivity = activity(dates, Type.CREDIT_CARD_PAYMENT, null, Status.SUCCESS);
        assertThat(bankActivity.totalElements()).isEqualTo(bankAfter.count());
        assertThat(bankActivity.items().stream().map(item -> item.amount()).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo(bankAfter.amount());
        assertThat(after.positions().customerDepositPosition())
                .isEqualByComparingTo(before.positions().customerDepositPosition().subtract(new BigDecimal("20.00")));
        assertThat(jdbc.sql("""
                SELECT
                    (SELECT balance FROM ledger_account WHERE account_code = 'CREDIT_CARD_RECEIVABLES')
                        = (SELECT sum(outstanding_amount) FROM credit_card)
                AND (SELECT balance FROM ledger_account WHERE account_code = 'CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY')
                        = (SELECT sum(credit_balance) FROM credit_card)
                AND (SELECT balance FROM ledger_account WHERE account_code = 'REWARDS_LIABILITY')
                        = (SELECT sum(l.remaining_points * r.earned_inr_per_point)
                           FROM credit_card_reward_lot l JOIN credit_card_reward r ON r.id = l.id)
                """).query(Boolean.class).single()).isTrue();
        verifiesRolloverPurchaseRacesAndLongCatchUp();
    }

    private void verifiesRolloverPurchaseRacesAndLongCatchUp() throws Exception {
        setPolicy(false, true);
        var rolloverFirst = newCutoffCard();
        var purchaseFirst = newCutoffCard();
        var boundary = date(rolloverFirst.cycle(), "cycle_end_date");
        clock.freeze(boundary.atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant());
        verifyRolloverRace(rolloverFirst, true);
        verifyRolloverRace(purchaseFirst, false);

        var originalNext = jdbc.sql("SELECT id FROM credit_card_billing_cycle WHERE credit_card_id = :card AND status = 'OPEN'")
                .param("card", rolloverFirst.card()).query(UUID.class).single();
        var originalEnd = date(originalNext, "cycle_end_date");
        clock.freeze(boundary.plusDays(2).atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant());
        setPolicy(false, true, null, false, new CreditCardPolicy.Billing(12, 7, BigDecimal.TEN, null, null));
        var recoveryDate = boundary.plusMonths(16);
        clock.freeze(recoveryDate.atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant());
        assertThat(billing.closeElapsed(rolloverFirst.card())).isFalse();
        assertThat(billing.closeElapsed(rolloverFirst.card())).isTrue();
        assertThat(billing.closeElapsed(rolloverFirst.card())).isTrue();
        assertThat(date(originalNext, "cycle_end_date")).isEqualTo(originalEnd);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM credit_card_billing_cycle WHERE credit_card_id = :card AND billed_at IS NOT NULL
                """).param("card", rolloverFirst.card()).query(Long.class).single()).isGreaterThan(12);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM credit_card_billing_cycle WHERE credit_card_id = :card AND status = 'OPEN'
                    AND extract(day from cycle_end_date) = 12 AND due_date = cycle_end_date + 7 AND minimum_due_percentage = 10
                """).param("card", rolloverFirst.card()).query(Long.class).single()).isOne();
        assertThat(jdbc.sql("""
                SELECT sum(remaining_principal + remaining_charges) FROM credit_card_billing_cycle WHERE credit_card_id = :card
                """).param("card", rolloverFirst.card()).query(BigDecimal.class).single()).isEqualByComparingTo("11.00");
    }

    private void verifyRolloverRace(CutoffCard fixture, boolean rolloverWins) throws Exception {
        var charge = authorized(fixture.customer(), purchase(fixture.card(), "1", false, "1234", key(), null));
        try (var executor = Executors.newFixedThreadPool(2)) {
            var competing = new TransactionTemplate(transactions).execute(tx -> {
                if (rolloverWins) {
                    assertThat(billing.closeElapsed(fixture.card())).isTrue();
                    var purchase = executor.submit(() -> {
                        mvc.perform(charge).andExpect(status().isOk());
                        return null;
                    });
                    awaitBlockedReview();
                    return List.of(purchase);
                } else {
                    jdbc.sql("SELECT id FROM ledger_account WHERE account_code = 'MERCHANT_SETTLEMENT_CLEARING' FOR UPDATE")
                            .query(UUID.class).single();
                    var purchase = executor.submit(() -> {
                        mvc.perform(charge).andExpect(status().isOk());
                        return null;
                    });
                    awaitBlockedReview();
                    var closing = executor.submit(() -> {
                        assertThat(billing.closeElapsed(fixture.card())).isTrue();
                        return null;
                    });
                    awaitRolloverBehindPurchase();
                    return List.of(purchase, closing);
                }
            });
            for (var finished : competing) {
                finished.get(10, TimeUnit.SECONDS);
            }
        }
        assertThat(jdbc.sql("""
                SELECT count(*) FROM financial_transaction f JOIN credit_card_billing_cycle c ON c.id = f.credit_card_billing_cycle_id
                WHERE f.credit_card_id = :card AND f.transaction_type = 'CREDIT_CARD_PURCHASE' AND f.amount = 1
                    AND c.status = 'OPEN' AND c.id <> :previous
                """).param("card", fixture.card()).param("previous", fixture.cycle()).query(Long.class).single()).isOne();
    }

    private void awaitRolloverBehindPurchase() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            if (jdbc.sql("""
                    SELECT EXISTS (SELECT FROM pg_locks purchase JOIN pg_locks rollover
                        ON purchase.pid = ANY(pg_blocking_pids(rollover.pid))
                        WHERE NOT purchase.granted AND NOT rollover.granted
                        AND pg_backend_pid() = ANY(pg_blocking_pids(purchase.pid)))
                    """).query(Boolean.class).single()) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Rollover did not wait behind the purchasing transaction");
    }

    private LocalDate date(UUID cycle, String column) {
        return jdbc.sql("SELECT " + column + " FROM credit_card_billing_cycle WHERE id = :cycle")
                .param("cycle", cycle).query(LocalDate.class).single();
    }

    private void setPolicy(boolean requireOtp, boolean approval) {
        setPolicy(requireOtp, approval, null);
    }

    private void setPolicy(boolean requireOtp, boolean approval, CreditCardPolicy.Rewards rewards) {
        setPolicy(requireOtp, approval, rewards, false);
    }

    private void setPolicy(boolean requireOtp, boolean approval, CreditCardPolicy.Rewards rewards, boolean paymentOtp) {
        setPolicy(requireOtp, approval, rewards, paymentOtp, new CreditCardPolicy.Billing(31, 15, null, null, null));
    }

    private void setPolicy(boolean requireOtp, boolean approval, CreditCardPolicy.Rewards rewards, boolean paymentOtp,
                           CreditCardPolicy.Billing billingPolicy) {
        var policy = new CreditCardPolicy(18, 70, 60, 2, 24, 365,
                new CreditCardPolicy.CreditLimit(new BigDecimal("10"), new BigDecimal("100"), new BigDecimal("500")),
                new CreditCardPolicy.Security(CreditCardPolicy.ActivationVerification.SESSION, 4, 3, 60, requireOtp, paymentOtp),
                24, approval, new BigDecimal("2"),
                billingPolicy, rewards);
        long version = adminSettings.current(admin, DebitCardConfiguration.CREDIT_KEY).version();
        assertThat(adminSettings.update(admin, DebitCardConfiguration.CREDIT_KEY, policy, version, "Credit card test policy").value())
                .isEqualTo(policy);
        assertThat(configuration.getCreditCardPolicy()).isEqualTo(policy);
    }

    private CutoffCard newCutoffCard() throws Exception {
        return newCutoffCard(customerInBranch(75));
    }

    private Instant postingFixtureTime() {
        // Earlier tests can advance the shared ledger beyond the current test clock.
        Instant latestPosting = jdbc.sql("SELECT max(updated_at) FROM ledger_account")
                .query(OffsetDateTime.class).single().toInstant();
        Instant now = clock.instant();
        return latestPosting.isAfter(now) ? latestPosting : now;
    }

    private CutoffCard newCutoffCard(Actor customer) throws Exception {
        UUID account = jdbc.sql("SELECT id FROM account WHERE customer_id = (SELECT id FROM customer WHERE user_account_id = :user)")
                .param("user", customer.userId()).query(UUID.class).single();
        var card = activeCard(customer);
        var purchase = mvc.perform(authorized(customer, purchase(card, "10", false, "1234", key(), null)))
                .andExpect(status().isOk()).andReturn();
        return new CutoffCard(customer, account, card, UUID.fromString(body(purchase).get("billingCycleId").asString()));
    }

    private DebitCardConfiguration.Setting setFullStatementWeight(int weight) {
        var current = adminSettings.current(admin, DebitCardConfiguration.TRUST_SCORE_KEY);
        var old = (TrustScorePolicy) current.value();
        var policy = new TrustScorePolicy(weight, old.statementMinimumMet(), old.statementMinimumMissed(),
                old.installmentPaidOnTime(), old.installmentMissed(), old.loanPaidOffCleanly());
        return adminSettings.update(admin, DebitCardConfiguration.TRUST_SCORE_KEY, policy, current.version(),
                "Set full statement weight", key());
    }

    private List<ScoreDecision> scoreDecision(UUID cycle) {
        return jdbc.sql("SELECT reason, weight, policy_version, effective_at FROM trust_score_history WHERE source_id = :cycle")
                .param("cycle", cycle).query((row, index) -> new ScoreDecision(row.getString(1), row.getInt(2),
                        row.getLong(3), row.getObject(4, java.time.OffsetDateTime.class).toInstant())).list();
    }

    private int trustValue(Actor customer) {
        return jdbc.sql("""
                SELECT t.current_score FROM trust_score t JOIN customer c ON t.customer_id = c.id
                WHERE c.user_account_id = :user
                """).param("user", customer.userId()).query(Integer.class).single();
    }

    private int financialRows(UUID... cards) {
        return jdbc.sql("SELECT count(*) FROM financial_transaction WHERE credit_card_id IN (:cards)")
                .param("cards", List.of(cards)).query(Integer.class).single();
    }

    private record ScoreDecision(String outcome, int weight, long policyVersion, Instant cutoff) {}

    private CutoffCard legacyAutomaticSource(boolean closed) throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        var source = zeroBalanceAccount(customer);
        trust(customer, 75);
        var card = activeCard(customer);
        var charged = mvc.perform(authorized(customer, purchase(card, "5", false, "1234", key(), null)))
                .andExpect(status().isOk()).andReturn();
        String path = CARDS + "/" + card + "/automatic-payment-account";
        var pending = mvc.perform(authorized(customer, withBody(put(path), Map.of("accountId", source))))
                .andExpect(status().isAccepted()).andReturn();
        mvc.perform(authorized(customer, withBody(put(path), Map.of("accountId", source,
                "verificationChallengeId", verify(customer, card, "AUTOPAY", pending))))).andExpect(status().isOk());
        // Simulate a legacy link that was left behind before lifecycle coordination existed.
        var instant = clock.instant().atOffset(ZoneOffset.UTC);
        jdbc.sql(closed ? "UPDATE account SET status = 'CLOSED', closed_at = :now, updated_at = :now WHERE id = :id"
                : "UPDATE account SET status = 'SUSPENDED', suspended_until = :now + interval '90 days', updated_at = :now WHERE id = :id")
                .param("now", instant).param("id", source).update();
        return new CutoffCard(customer, source, card, UUID.fromString(body(charged).get("billingCycleId").asString()));
    }

    private void assertIneligibleAutomaticSource(CutoffCard fixture) throws Exception {
        assertThat(payments.automatic(fixture.card(), fixture.cycle())).isEqualTo(CreditCardPayments.AutomaticRun.COMPLETED);
        mvc.perform(authorized(fixture.customer(), get(CARDS + "/" + fixture.card() + "/billing-cycles/" + fixture.cycle())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.automaticPaymentOutcome").value("INVALID_PAYMENT_ACCOUNT"));
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expectAuditEmail(jdbc, "CREDIT_CARD_AUTOMATIC_PAYMENT_INVALID_PAYMENT_ACCOUNT",
                NotificationType.CARD_PAYMENT_SOURCE_UNAVAILABLE, fixture.cycle(), fixture.customer().userId());
        assertThat(payments.automatic(fixture.card(), fixture.cycle())).isEqualTo(CreditCardPayments.AutomaticRun.COMPLETED);
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expectAuditEmail(jdbc, "CREDIT_CARD_AUTOMATIC_PAYMENT_INVALID_PAYMENT_ACCOUNT",
                NotificationType.CARD_PAYMENT_SOURCE_UNAVAILABLE, fixture.cycle(), fixture.customer().userId());
        assertThat(jdbc.sql("""
                SELECT count(*) FROM financial_transaction WHERE credit_card_id = :card AND transaction_type = 'CREDIT_CARD_PAYMENT'
                """).param("card", fixture.card()).query(Long.class).single()).isZero();
    }

    private void payAt(CutoffCard fixture, String amount, Instant time) throws Exception {
        clock.freeze(time);
        var receipt = mvc.perform(authorized(fixture.customer(), withBody(post(CARDS + "/" + fixture.card() + "/payments"),
                Map.of("sourceAccountId", fixture.account(), "amount", new BigDecimal(amount))).header("Idempotency-Key", key())))
                .andExpect(status().isOk()).andReturn();
        assertThat(Instant.parse(body(receipt).get("transactionAt").asString())).isEqualTo(time);
    }

    private List<String> assessedTerms(UUID cycle) {
        return jdbc.sql("""
                SELECT paid_at_cutoff, principal_at_cutoff, applied_interest_rate, assessed_interest, assessed_late_fee
                FROM credit_card_billing_cycle WHERE id = :id
                """).param("id", cycle).query((row, index) -> List.of(
                        row.getBigDecimal(1).setScale(2).toPlainString(), row.getBigDecimal(2).setScale(2).toPlainString(),
                        row.getBigDecimal(3).stripTrailingZeros().toPlainString(), row.getBigDecimal(4).setScale(2).toPlainString(),
                        row.getBigDecimal(5).setScale(2).toPlainString())).single();
    }

    private record CutoffCard(Actor customer, UUID account, UUID card, UUID cycle) {}

    private Actor customerInBranch(int trust) {
        var customer = actor(UserRole.CUSTOMER);
        account(customer, AccountType.SAVINGS);
        trust(customer, trust);
        return customer;
    }

    private void trust(Actor customer, int trust) {
        jdbc.sql("""
                INSERT INTO trust_score (id, customer_id, current_score, created_at, updated_at)
                SELECT gen_random_uuid(), id, :score, now(), now() FROM customer WHERE user_account_id = :owner
                """).param("owner", customer.userId()).param("score", trust).update();
    }

    private UUID issue(Actor customer) throws Exception {
        return issue(customer, branch);
    }

    private UUID issue(Actor customer, UUID applicationBranch) throws Exception {
        var id = body(mvc.perform(authorized(customer, application(applicationBranch, key())))
                .andExpect(status().isCreated()).andReturn()).get("applicationId").asString();
        String path = "/api/v1/manager/branches/" + applicationBranch + "/credit-card-applications/" + id + "/decision";
        return UUID.fromString(body(mvc.perform(authorized(branchManager,
                withBody(post(path), Map.of("decision", "APPROVE")))).andExpect(status().isOk()).andReturn())
                .get("cardId").asString());
    }

    private UUID activeCard(Actor customer) throws Exception {
        return activeCard(customer, branch);
    }

    private UUID activeCard(Actor customer, UUID applicationBranch) throws Exception {
        var card = issue(customer, applicationBranch);
        mvc.perform(authorized(customer, post(CARDS + "/" + card + "/activate"))).andExpect(status().isOk());
        var path = CARDS + "/" + card + "/pin";
        var pending = mvc.perform(authorized(customer, withBody(put(path), Map.of("newPin", "1234"))))
                .andExpect(status().isAccepted()).andReturn();
        String proof = verify(customer, card, "SET_PIN", pending);
        mvc.perform(authorized(customer, withBody(put(path), Map.of("newPin", "1234", "verificationChallengeId", proof))))
                .andExpect(status().isOk());
        return card;
    }

    private String verify(Actor customer, UUID card, String action, MvcResult pending) throws Exception {
        var proof = body(pending).get("challengeId").asString();
        mvc.perform(authorized(customer, withBody(post(CARDS + "/" + card + "/challenges/" + action + "/" + proof + "/verify"),
                Map.of("code", takeCode(customer))))).andExpect(status().isOk());
        return proof;
    }

    private String takeCode(Actor customer) {
        var recipient = jdbc.sql("SELECT email FROM customer WHERE user_account_id = :user")
                .param("user", customer.userId()).query(String.class).single();
        var code = codes.remove(recipient);
        assertThat(code).isNotNull();
        return code;
    }

    private MockHttpServletRequestBuilder purchase(UUID card, String amount, boolean international, String pin, String key, String proof) {
        var body = json.createObjectNode().put("amount", new BigDecimal(amount)).put("merchantName", "Test Merchant")
                .put("merchantCategory", "GENERAL").put("isInternational", international).put("onlinePurchase", false).put("pin", pin);
        if (proof != null) {
            body.put("verificationChallengeId", proof);
        }
        return withBody(post(CARDS + "/" + card + "/purchases"), body).header("Idempotency-Key", key);
    }

    private MockHttpServletRequestBuilder application(UUID branchId, String idempotency) {
        return withBody(post(APPLICATIONS), Map.of("branchId", branchId)).header("Idempotency-Key", idempotency);
    }

    private String reviewPath(String id) {
        return "/api/v1/manager/branches/" + branch + "/credit-card-applications/" + id;
    }

    private MockHttpServletRequestBuilder approve(String id) {
        return withBody(post(reviewPath(id) + "/decision"), Map.of("decision", "APPROVE"));
    }

    private MockHttpServletRequestBuilder authorized(Actor actor, MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issueAccessToken(actor.userId(),
                UserRole.valueOf(actor.role())).tokenValue());
    }

    private MockHttpServletRequestBuilder withBody(MockHttpServletRequestBuilder request, Object body) {
        return request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    }

    private JsonNode body(MvcResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private List<String> protectedBalances(Actor customer) {
        return jdbc.sql("""
                SELECT account_code || ':' || balance FROM ledger_account
                WHERE account_code = 'CENTRAL_FUNDING' OR branch_id = :branch
                UNION ALL
                SELECT 'ACCOUNT:' || a.balance FROM account a JOIN customer c ON c.id = a.customer_id WHERE c.user_account_id = :owner
                ORDER BY 1
                """).param("branch", branch).param("owner", customer.userId()).query(String.class).list();
    }

    private List<String> journal(String reference) {
        return jdbc.sql("""
                SELECT a.account_code || ':' || e.entry_type || ':' || e.amount
                FROM financial_transaction f JOIN ledger_entry e ON e.financial_transaction_id = f.id
                JOIN ledger_account a ON a.id = e.ledger_account_id WHERE f.transaction_reference = :reference
                """).param("reference", reference).query(String.class).list();
    }

    private void rejectAssessmentWithoutMatchingEvent(UUID cycle, UUID transaction) {
        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE credit_card_billing_cycle SET assessed_at = :assessedAt, minimum_due_missed = true,
                    paid_at_cutoff = 0, principal_at_cutoff = 14.01, applied_interest_rate = 3,
                    configured_late_fee = 500, assessed_interest = 0.42, assessed_late_fee = 500,
                    assessment_transaction_id = CAST(:transaction AS uuid)
                WHERE id = :cycle
                """).param("assessedAt", clock.instant().atOffset(ZoneOffset.UTC)).param("transaction", transaction)
                .param("cycle", cycle).update()).isInstanceOf(DataIntegrityViolationException.class)
                .hasStackTraceContaining("Credit card assessment must reconcile to its billed cycle and posting");
    }

    private MockHttpServletRequestBuilder settleCredit(UUID card, UUID destination, int amount, String key, String proof) {
        var body = json.createObjectNode().put("destinationAccountId", destination.toString()).put("amount", amount);
        if (proof != null) {
            body.put("verificationChallengeId", proof);
        }
        return withBody(post(CARDS + "/" + card + "/credit-balance-settlements"), body).header("Idempotency-Key", key);
    }

    private List<String> settlementSnapshot(UUID card, Actor owner) {
        return List.of(assessmentSnapshot(card), protectedBalances(owner).toString(), jdbc.sql("""
                SELECT balance FROM ledger_account WHERE account_code = 'CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY'
                """).query(BigDecimal.class).single().toPlainString());
    }

    private void failAtJournalCommit(String transactionType) {
        jdbc.sql("""
                CREATE FUNCTION test_reject_card_journal() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF EXISTS (SELECT FROM financial_transaction WHERE id = NEW.financial_transaction_id
                        AND transaction_type = '%s') THEN
                        RAISE EXCEPTION 'test journal failure' USING ERRCODE = '23514';
                    END IF;
                    RETURN NEW;
                END;
                $$
                """.formatted(transactionType)).update();
        jdbc.sql("""
                CREATE CONSTRAINT TRIGGER test_reject_card_journal
                    AFTER INSERT ON ledger_entry DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                    EXECUTE FUNCTION test_reject_card_journal()
                """).update();
    }

    private void removeJournalFailure() {
        jdbc.sql("DROP TRIGGER test_reject_card_journal ON ledger_entry").update();
        jdbc.sql("DROP FUNCTION test_reject_card_journal()").update();
    }

    private void injectBalancedExtraAssessmentEntries() {
        jdbc.sql("""
                CREATE FUNCTION test_extra_assessment_entries() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO ledger_entry (id, financial_transaction_id, ledger_account_id, entry_type, amount, entry_at)
                    SELECT gen_random_uuid(), NEW.id, a.id, s.side, 1, NEW.transaction_at
                    FROM ledger_account a CROSS JOIN (VALUES ('DEBIT'), ('CREDIT')) s(side) WHERE a.account_code = 'FEE_INCOME';
                    RETURN NEW;
                END;
                $$
                """).update();
        jdbc.sql("""
                CREATE TRIGGER test_extra_assessment_entries AFTER INSERT ON financial_transaction FOR EACH ROW
                    WHEN (NEW.transaction_type = 'CREDIT_CARD_ASSESSMENT') EXECUTE FUNCTION test_extra_assessment_entries()
                """).update();
    }

    private String assessmentSnapshot(UUID card) {
        return jdbc.sql("""
                SELECT jsonb_build_object(
                    'card', (SELECT to_jsonb(c) FROM credit_card c WHERE id = :card),
                    'cycles', (SELECT jsonb_agg(c ORDER BY c.id) FROM credit_card_billing_cycle c WHERE credit_card_id = :card),
                    'positions', (SELECT jsonb_agg(a ORDER BY a.id) FROM ledger_account a WHERE account_code IN
                        ('CREDIT_CARD_RECEIVABLES', 'INTEREST_INCOME', 'FEE_INCOME')),
                    'events', (SELECT jsonb_agg(f ORDER BY f.id) FROM financial_transaction f WHERE credit_card_id = :card),
                    'journal', (SELECT jsonb_agg(e ORDER BY e.id) FROM ledger_entry e JOIN financial_transaction f
                        ON f.id = e.financial_transaction_id WHERE f.credit_card_id = :card),
                    'allocations', (SELECT jsonb_agg(a ORDER BY a.id) FROM credit_card_cycle_payment_allocation a
                        WHERE credit_card_id = :card),
                    'audit', (SELECT jsonb_agg(a ORDER BY a.id) FROM audit_log a JOIN credit_card_billing_cycle c
                        ON c.id::text = a.entity_id WHERE c.credit_card_id = :card)
                )::text
                """).param("card", card).query(String.class).single();
    }

    private List<MvcResult> race(MockHttpServletRequestBuilder first, MockHttpServletRequestBuilder second) throws Exception {
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var left = executor.submit(() -> {
                start.await();
                return mvc.perform(first).andReturn();
            });
            var right = executor.submit(() -> {
                start.await();
                return mvc.perform(second).andReturn();
            });
            start.countDown();
            return List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
        }
    }
    @TestConfiguration(proxyBeanMethods = false)
    static class BillingClock {
        @Bean
        @Primary
        AdjustableClock adjustableCreditCardClock() {
            return new AdjustableClock();
        }
    }

    static final class AdjustableClock extends Clock {
        private final AtomicReference<Duration> offset = new AtomicReference<>(Duration.ZERO);
        private final AtomicReference<Instant> frozen = new AtomicReference<>();

        void moveTo(Instant time) {
            offset.set(Duration.between(Instant.now(), time));
            frozen.set(null);
        }

        void freeze(Instant time) {
            frozen.set(time);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.offset(Clock.system(zone), offset.get());
        }

        @Override
        public Instant instant() {
            var fixed = frozen.get();
            return fixed == null ? Instant.now().plus(offset.get()) : fixed;
        }
    }

}
