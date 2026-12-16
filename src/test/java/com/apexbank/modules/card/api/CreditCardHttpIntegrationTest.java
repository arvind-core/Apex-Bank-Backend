package com.apexbank.modules.card.api;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.application.CreditCardExpiry;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.configuration.domain.CreditCardPolicy;
import com.apexbank.modules.organization.application.configuration.ManageDebitCardConfiguration;
import com.apexbank.shared.email.EmailSender;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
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
@Import({TestcontainersConfiguration.class, DebitCardHttpIntegrationTest.RedisInfrastructure.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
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

    private void setPolicy(boolean requireOtp, boolean approval) {
        var policy = new CreditCardPolicy(18, 70, 60, 2, 24, 365,
                new CreditCardPolicy.CreditLimit(new BigDecimal("10"), new BigDecimal("100"), new BigDecimal("500")),
                new CreditCardPolicy.Security(CreditCardPolicy.ActivationVerification.SESSION, 4, 3, 60, requireOtp),
                24, approval, new BigDecimal("2"),
                new CreditCardPolicy.Billing(31, 15, null, null, null), null);
        long version = adminSettings.current(admin, DebitCardConfiguration.CREDIT_KEY).version();
        assertThat(adminSettings.update(admin, DebitCardConfiguration.CREDIT_KEY, policy, version, "Credit card test policy").value())
                .isEqualTo(policy);
        assertThat(configuration.getCreditCardPolicy()).isEqualTo(policy);
    }

    private Actor customerInBranch(int trust) {
        var customer = actor(UserRole.CUSTOMER);
        account(customer, AccountType.SAVINGS);
        jdbc.sql("""
                INSERT INTO trust_score (id, customer_id, current_score, created_at, updated_at)
                SELECT gen_random_uuid(), id, :score, now(), now() FROM customer WHERE user_account_id = :owner
                """).param("owner", customer.userId()).param("score", trust).update();
        return customer;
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
}
