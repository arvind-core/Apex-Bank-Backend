package com.apexbank.modules.card.api;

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
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.configuration.domain.CreditCardPolicy;
import com.apexbank.modules.organization.application.configuration.ManageDebitCardConfiguration;
import com.apexbank.shared.email.EmailSender;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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
        "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.organization.http-enabled=true",
        "apexbank.account.http-enabled=true",
        "apexbank.account.opening-retention=PT1H",
        "apexbank.auth.jwt.enabled=true",
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.rate-limit.issue-identity.max-requests=12",
        "apexbank.auth.otp.rate-limit.issue-ip.max-requests=200",
        "apexbank.auth.otp.rate-limit.verify-ip.max-requests=200",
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
    private static final Pattern OTP_CODE = Pattern.compile("verification code is: ([0-9]{6})");
    private final Map<String, String> codes = new ConcurrentHashMap<>();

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
    @Autowired private AdjustableClock clock;
    @Autowired private DataSource dataSource;
    @MockitoBean private EmailSender email;

    @DynamicPropertySource
    static void secrets(DynamicPropertyRegistry properties) {
        for (var name : List.of("apexbank.auth.jwt.access-signing-key", "apexbank.auth.jwt.refresh-signing-key",
                "apexbank.auth.otp.hmac-key", "apexbank.card.debit.encryption-key", "apexbank.card.debit.fingerprint-key",
                "apexbank.card.debit.pin-pepper")) {
            byte[] bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
            String encoded = Base64.getEncoder().encodeToString(bytes);
            properties.add(name, () -> encoded);
        }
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

        var decisions = race(authorized(branchManager, approve(id)), authorized(branchManager, approve(id)));
        assertThat(decisions).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(200, 409);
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
        var results = race(authorized(customer, purchase(card, "70", false, "1234", key(), null)),
                authorized(customer, purchase(card, "70", false, "1234", key(), null)));
        assertThat(results).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(200, 422);
        assertThat(jdbc.sql("SELECT outstanding_amount FROM credit_card WHERE id = :card").param("card", card)
                .query(BigDecimal.class).single()).isEqualByComparingTo("70.00");
        assertThat(jdbc.sql("SELECT status FROM financial_transaction WHERE credit_card_id = :card").param("card", card)
                .query(String.class).list()).containsExactlyInAnyOrder("SUCCESS", "FAILED");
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
        mvc.perform(authorized(actor(UserRole.MANAGER), get(managerPath))).andExpect(status().isForbidden());
        var decisions = race(authorized(branchManager, withBody(post(managerPath + "/decision"),
                Map.of("decision", "APPROVE", "approvedLimit", 150)).header("Idempotency-Key", key())),
                authorized(branchManager, withBody(post(managerPath + "/decision"),
                Map.of("decision", "APPROVE", "approvedLimit", 180)).header("Idempotency-Key", key())));
        assertThat(decisions).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(200, 409);
        mvc.perform(authorized(customer, get(path + "/" + request))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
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

        LocalDate statementDate = date(first, "cycle_end_date");
        clock.moveTo(statementDate.atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).plusMinutes(5).toInstant());
        var job = new CreditCardMaintenanceRequested(() -> 120_000);
        maintenance.run(job);
        maintenance.run(job);
        mvc.perform(authorized(customer, get(path + "/billing-cycles/" + first))).andExpect(status().isOk())
                .andExpect(jsonPath("$.statementAmount").value(10)).andExpect(jsonPath("$.minimumDue").value(0.50));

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
        setPolicy(false, true, new CreditCardPolicy.Rewards(1, new BigDecimal("0.25"), Map.of("GENERAL", BigDecimal.ONE)));
        assertThat(journal(body(payment).get("transactionReference").asString())).containsExactlyInAnyOrder(
                "CREDIT_CARD_RECEIVABLES:CREDIT:1.00", "CREDIT_CARD_REPAYMENT_BACKING:DEBIT:1.00",
                "CUSTOMER_DEPOSIT_LIABILITY:" + branch + ":DEBIT:1.00", "CUSTOMER_DEPOSIT_BACKING:" + branch + ":CREDIT:1.00");

        LocalDate dueDate = date(first, "due_date");
        clock.moveTo(dueDate.atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).plusMinutes(5).toInstant());
        payments.automatic(card, first);
        payments.automatic(card, first);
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
        assertThat(jdbc.sql("SELECT balance FROM account WHERE id = :source").param("source", source)
                .query(BigDecimal.class).single()).isEqualByComparingTo("10");

        var secondPurchase = mvc.perform(authorized(customer, purchase(card, "14.01", false, "1234", key(), null)))
                .andExpect(status().isOk()).andReturn();
        UUID second = UUID.fromString(body(secondPurchase).get("billingCycleId").asString());
        LocalDate secondEnd = date(second, "cycle_end_date");
        clock.moveTo(secondEnd.atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).plusMinutes(5).toInstant());
        billing.closeElapsed(card);
        LocalDate secondDue = date(second, "due_date");
        clock.moveTo(secondDue.atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).plusMinutes(5).toInstant());
        payments.automatic(card, second);
        mvc.perform(authorized(customer, get(path + "/billing-cycles/" + second))).andExpect(status().isOk())
                .andExpect(jsonPath("$.automaticPaymentOutcome").value("INSUFFICIENT_FUNDS"));
        clock.moveTo(secondDue.plusDays(1).atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).plusMinutes(5).toInstant());
        billing.assess(card, second);
        billing.assess(card, second);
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
        mvc.perform(authorized(customer, withBody(post(path + "/payments"), Map.of("sourceAccountId", other, "amount", 20))
                .header("Idempotency-Key", key()))).andExpect(status().isOk())
                .andExpect(jsonPath("$.allocations[0].billingCycleId").value(second.toString()))
                .andExpect(jsonPath("$.allocations[0].amount").value(14.01))
                .andExpect(jsonPath("$.allocations[1].billingCycleId").value(third.toString()))
                .andExpect(jsonPath("$.allocations[1].amount").value(5.99))
                .andExpect(jsonPath("$.outstandingAmount").value(494.43));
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
        var policy = new CreditCardPolicy(18, 70, 60, 2, 24, 365,
                new CreditCardPolicy.CreditLimit(new BigDecimal("10"), new BigDecimal("100"), new BigDecimal("500")),
                new CreditCardPolicy.Security(CreditCardPolicy.ActivationVerification.SESSION, 4, 3, 60, requireOtp, paymentOtp),
                24, approval, new BigDecimal("2"),
                new CreditCardPolicy.Billing(31, 15, null, null, null), rewards);
        long version = adminSettings.current(admin, DebitCardConfiguration.CREDIT_KEY).version();
        assertThat(adminSettings.update(admin, DebitCardConfiguration.CREDIT_KEY, policy, version, "Credit card test policy").value())
                .isEqualTo(policy);
        assertThat(configuration.getCreditCardPolicy()).isEqualTo(policy);
    }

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
        var id = body(mvc.perform(authorized(customer, application(branch, key()))).andExpect(status().isCreated()).andReturn())
                .get("applicationId").asString();
        return UUID.fromString(body(mvc.perform(authorized(branchManager, approve(id))).andExpect(status().isOk()).andReturn())
                .get("cardId").asString());
    }

    private UUID activeCard(Actor customer) throws Exception {
        var card = issue(customer);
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
        var recipient = jdbc.sql("SELECT email FROM customer WHERE user_account_id = :user")
                .param("user", customer.userId()).query(String.class).single();
        var code = codes.remove(recipient);
        assertThat(code).isNotNull();
        mvc.perform(authorized(customer, withBody(post(CARDS + "/" + card + "/challenges/" + action + "/" + proof + "/verify"),
                Map.of("code", code)))).andExpect(status().isOk());
        return proof;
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

        void moveTo(Instant time) {
            offset.set(Duration.between(Instant.now(), time));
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
            return Instant.now().plus(offset.get());
        }
    }

}
