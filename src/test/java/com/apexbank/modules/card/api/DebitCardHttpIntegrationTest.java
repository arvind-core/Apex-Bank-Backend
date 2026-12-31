package com.apexbank.modules.card.api;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.application.session.SessionService;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.card.application.DebitCards;
import com.apexbank.modules.card.application.DebitCardLifecycle;
import com.apexbank.modules.card.application.DebitCardServicing;
import com.apexbank.modules.card.application.DebitCardServicing.BlockReason;
import com.apexbank.modules.card.application.DebitCardPinVerification;
import com.apexbank.modules.finance.application.history.DebitCardPurchaseHistory;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.email.EmailSender;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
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
        "apexbank.auth.session.enabled=true",
        "apexbank.auth.session.rate-limit.max-requests=30",
        "apexbank.auth.session.rate-limit.window=PT1M",
        "apexbank.card.number-reveal.enabled=true",
        "apexbank.card.cvv-reveal.enabled=true",
        "apexbank.card.cvv-reveal.active-key-version=2",
        "apexbank.auth.otp.rate-limit.issue-identity.max-requests=12",
        "apexbank.auth.otp.rate-limit.issue-ip.max-requests=200",
        "apexbank.auth.otp.rate-limit.verify-ip.max-requests=200",
        "apexbank.upi.bank-suffix=debit.test"
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, DebitCardHttpIntegrationTest.RedisInfrastructure.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class DebitCardHttpIntegrationTest extends DebitCardFixtures {
    private static final String PATH = "/api/v1/debit-cards";
    private static final Pattern OTP_CODE = Pattern.compile("verification code is: ([0-9]{6})");
    private final Map<String, String> codes = new ConcurrentHashMap<>();

    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired private MockMvc mvc;
    @Autowired private TokenOperations tokens;
    @Autowired private SessionService sessions;
    @Autowired private JsonMapper json;
    @Autowired private DebitCards cards;
    @Autowired private DebitCardServicing servicing;
    @Autowired private DebitCardPinVerification pinVerifier;
    @Autowired private DebitCardLifecycle cardLifecycle;
    @Autowired private AccountExpiry accountExpiry;
    @Autowired private DebitCardPurchaseHistory purchaseHistory;
    @MockitoSpyBean private StringRedisTemplate redis;
    @MockitoSpyBean private AuditRecorder audit;
    @MockitoBean private EmailSender email;

    @DynamicPropertySource
    static void security(DynamicPropertyRegistry properties) {
        Map.of("apexbank.auth.jwt.access-signing-key", secret(), "apexbank.auth.jwt.refresh-signing-key", secret(),
                "apexbank.auth.otp.hmac-key", secret(), "apexbank.card.debit.encryption-key", secret(),
                "apexbank.card.debit.fingerprint-key", secret(), "apexbank.card.debit.pin-pepper", secret(),
                "apexbank.auth.session.rate-limit.hmac-key", secret(),
                "apexbank.card.cvv-reveal.derivation-keys", "1:" + secret() + ",2:" + secret())
                .forEach((property, value) -> properties.add(property, () -> value));
    }

    @BeforeEach
    void preparePolicyAndEmail() {
        activationPolicy("SESSION");
        codes.clear();
        doAnswer(invocation -> {
            String body = invocation.getArgument(2);
            var code = OTP_CODE.matcher(body);
            if (code.find()) {
                codes.put(invocation.getArgument(0), code.group(1));
            }
            return null;
        }).when(email).send(anyString(), anyString(), anyString());
    }

    @Test
    void revealsOnlyTheVerifiedDebitFieldAndConsumesAtMostOnce() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var foreign = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        String access = revealBearer(owner);
        String details = PATH + "/" + card;
        var detail = body(mvc.perform(withBearer(access, get(details))).andExpect(status().isOk())
                .andExpect(jsonPath("$.numberRevealAvailable").value(true))
                .andExpect(jsonPath("$.cvvRevealAvailable").value(true))
                .andExpect(jsonPath("$.cardNumber").doesNotExist()).andExpect(jsonPath("$.cvv").doesNotExist()).andReturn());
        mvc.perform(withBearer(access, get(PATH))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].numberRevealAvailable").doesNotExist())
                .andExpect(jsonPath("$[0].cvvRevealAvailable").doesNotExist());
        assertThat(jdbc.sql("SELECT cvv_key_version FROM debit_card WHERE id = :id")
                .param("id", card).query(Integer.class).single()).isEqualTo(2);
        assertThatThrownBy(() -> jdbc.sql("UPDATE debit_card SET cvv_key_version = 3 WHERE id = :id")
                .param("id", card).update()).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);

        String path = details + "/number-reveal";
        UUID request = UUID.randomUUID();
        var start = Map.of("requestId", request);
        mvc.perform(jsonPost(path, start)).andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
        mvc.perform(withBearer("invalid-synthetic-bearer", jsonPost(path, start))).andExpect(status().isUnauthorized());
        mvc.perform(authorized(branchManager, jsonPost(path, start))).andExpect(status().isForbidden());
        mvc.perform(authorized(admin, jsonPost(path, start))).andExpect(status().isForbidden());
        mvc.perform(withBearer(access, jsonPost(PATH + "/" + UUID.randomUUID() + "/number-reveal", start)))
                .andExpect(status().isNotFound());
        mvc.perform(withBearer(revealBearer(foreign), jsonPost(path, start))).andExpect(status().isNotFound());
        mvc.perform(authorized(owner, jsonPost(path, start))).andExpect(status().isUnauthorized());
        mvc.perform(withBearer(access, jsonPost(path, start).queryParam("requestId", request.toString())))
                .andExpect(status().isBadRequest());
        for (var invalid : List.of("{\"requestId\":false}", "{\"requestId\":\"1-1-1-1-1\"}",
                "{\"requestId\":\"" + request + "\",\"verificationChallengeId\":null}",
                "{\"requestId\":\"" + request + "\",\"requestId\":\"" + request + "\"}",
                "{\"requestId\":\"" + request + "\",\"extra\":true}")) {
            mvc.perform(withBearer(access, post(path).contentType(MediaType.APPLICATION_JSON).content(invalid)))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(withBearer(access, jsonPost(path, start).header("Origin", "https://foreign.example.test")))
                .andExpect(status().isForbidden());

        var pending = body(mvc.perform(withBearer(access, jsonPost(path, start))).andExpect(status().isAccepted())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.codeLength").isNumber())
                .andExpect(jsonPath("$.resendAvailableAt").isString()).andExpect(jsonPath("$.serverTime").isString())
                .andExpect(jsonPath("$.cardNumber").doesNotExist()).andReturn());
        String code = code(owner);
        var reused = body(mvc.perform(withBearer(access, jsonPost(path, start))).andExpect(status().isAccepted()).andReturn());
        assertThat(reused.get("challengeId")).isEqualTo(pending.get("challengeId"));
        assertThat(reused.get("expiresAt")).isEqualTo(pending.get("expiresAt"));
        assertThat(reused.get("resendAvailableAt")).isEqualTo(pending.get("resendAvailableAt"));
        assertThat(codes).isEmpty();

        String proof = pending.get("challengeId").asString();
        var submission = Map.of("requestId", request, "verificationChallengeId", proof);
        String otherPath = PATH + "/" + secondActiveCard(owner) + "/number-reveal";
        mvc.perform(withBearer(access, jsonPost(otherPath, submission))).andExpect(status().isForbidden());
        mvc.perform(withBearer(revealBearer(foreign), jsonPost(path, submission))).andExpect(status().isNotFound());
        mvc.perform(withBearer(access, jsonPost(path, submission))).andExpect(status().isForbidden());
        mvc.perform(withBearer(access, jsonPost(path + "/challenges/" + proof + "/verify", Map.of("code", code))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"))
                .andExpect(jsonPath("$.consumptionExpiresAt").isString()).andExpect(jsonPath("$.cardNumber").doesNotExist());
        mvc.perform(withBearer(access, jsonPost(path, start))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VERIFIED")).andExpect(jsonPath("$.challengeId").value(proof));
        assertThat(codes).isEmpty();
        mvc.perform(withBearer(access, jsonPost(details + "/cvv-reveal", submission))).andExpect(status().isForbidden());
        mvc.perform(withBearer(access, jsonPost(path, Map.of("requestId", UUID.randomUUID(), "verificationChallengeId", proof))))
                .andExpect(status().isForbidden());

        var journalBefore = financialState();
        var results = race(withBearer(access, jsonPost(path, submission)), withBearer(access, jsonPost(path, submission)));
        assertThat(results).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(200, 409);
        var disclosed = body(results.stream().filter(result -> result.getResponse().getStatus() == 200).findFirst().orElseThrow());
        assertThat(disclosed.propertyNames()).containsExactlyInAnyOrder("cardNumber", "displayDurationSeconds");
        String number = disclosed.get("cardNumber").asString();
        assertThat(number.matches("0[0-9]{15}") && number.endsWith(detail.get("lastFour").asString())).isTrue();
        assertThat(disclosed.get("displayDurationSeconds").asInt()).isEqualTo(30);
        assertThat(audits(card, "DEBIT_CARD_NUMBER_REVEALED")).isEqualTo(1);
        assertThat(financialState()).isEqualTo(journalBefore);
        mvc.perform(withBearer(access, jsonPost(path, start))).andExpect(status().isConflict());
    }

    @Test
    void fiveNewAttemptsShareOneCustomerQuotaAcrossCardsAndFields() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        String first = PATH + "/" + activeCard(owner);
        String second = PATH + "/" + secondActiveCard(owner);
        String access = revealBearer(owner);
        var original = Map.of("requestId", UUID.randomUUID());
        String path = first + "/number-reveal";
        mvc.perform(withBearer(access, jsonPost(path, original))).andExpect(status().isAccepted());
        for (String operation : List.of(first + "/cvv-reveal", second + "/number-reveal",
                second + "/cvv-reveal", path)) {
            mvc.perform(withBearer(access, jsonPost(operation, Map.of("requestId", UUID.randomUUID()))))
                    .andExpect(status().isAccepted());
        }
        mvc.perform(withBearer(access, jsonPost(path, original))).andExpect(status().isAccepted());
        mvc.perform(withBearer(access, jsonPost(second + "/cvv-reveal", Map.of("requestId", UUID.randomUUID()))))
                .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
        mvc.perform(withBearer(access, get(second))).andExpect(status().isOk()).andExpect(jsonPath("$.cvv").doesNotExist());
    }

    @Test
    void sessionBackendFailureDeniesDisclosureAndKeepsOrdinaryDetailsAvailable() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        String detail = PATH + "/" + card;
        String path = detail + "/cvv-reveal";
        String access = revealBearer(owner);
        var proof = debitRevealProof(owner, access, path);
        doThrow(new RedisConnectionFailureException("Synthetic session-store failure")).when(redis).hasKey(
                argThat(key -> key != null && key.startsWith("apexbank:auth:session:v1:token:")));
        mvc.perform(withBearer(access, jsonPost(path, proof))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.cvv").doesNotExist());
        mvc.perform(withBearer(access, get(detail))).andExpect(status().isOk())
                .andExpect(jsonPath("$.cvvRevealAvailable").value(false)).andExpect(jsonPath("$.cvv").doesNotExist());
        assertThat(audits(card, "DEBIT_CARD_CVV_REVEALED")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ISSUED", "EXPIRED_BY_TIME", "BLOCKED", "LOST", "STOLEN", "CLOSED", "REPLACED"})
    void debitRevealRejectsIneligibleCards(String state) throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = "ISSUED".equals(state) ? issue(owner, account(owner, AccountType.SAVINGS)) : activeCard(owner);
        switch (state) {
            case "EXPIRED_BY_TIME" -> jdbc.sql("""
                    UPDATE debit_card SET expires_at = activated_at + interval '1 microsecond' WHERE id = :id
                    """).param("id", card).update();
            case "BLOCKED", "LOST", "STOLEN" -> completeServicing(owner, card, "block",
                    Map.of("reason", "BLOCKED".equals(state) ? "CUSTOMER_REQUEST" : state));
            case "CLOSED", "REPLACED" -> jdbc.sql("UPDATE debit_card SET status = :status WHERE id = :id")
                    .param("status", state).param("id", card).update();
            default -> { }
        }
        String access = revealBearer(owner);
        String detail = PATH + "/" + card;
        mvc.perform(withBearer(access, get(detail))).andExpect(status().isOk())
                .andExpect(jsonPath("$.numberRevealAvailable").value(false))
                .andExpect(jsonPath("$.cvvRevealAvailable").value(false));
        for (String field : List.of("/number-reveal", "/cvv-reveal")) {
            mvc.perform(withBearer(access, jsonPost(detail + field, Map.of("requestId", UUID.randomUUID()))))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CARD_REVEAL_NOT_ALLOWED"));
        }
    }

    @Test
    void debitDisclosureAndReplacementSerializeOnTheExistingLocks() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        String access = revealBearer(owner);
        String path = PATH + "/" + card + "/cvv-reveal";
        var proof = debitRevealProof(owner, access, path);
        String key = key();
        UUID replacementChallenge = replacementProof(owner, card, key);
        var results = race(withBearer(access, jsonPost(path, proof)),
                authorized(owner, replacement(card, replacementChallenge, key)));
        assertThat(results.get(0).getResponse().getStatus()).isIn(200, 409);
        assertThat(results.get(1).getResponse().getStatus()).isEqualTo(201);
        mvc.perform(withBearer(access, jsonPost(path, proof))).andExpect(status().isConflict());

        UUID replacement = cardId(body(results.get(1)));
        mvc.perform(authorized(owner, post(PATH + "/" + replacement + "/activate"))).andExpect(status().isOk());
        String replacementPath = PATH + "/" + replacement + "/cvv-reveal";
        mvc.perform(withBearer(access, jsonPost(replacementPath, proof))).andExpect(status().isForbidden());
        assertThat(debitCvv(owner, access, replacementPath).matches("[0-9]{3}")).isTrue();
    }

    @Test
    void debitBlockAndDisclosureSerializeAndUnblockCannotReviveTheProof() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        String access = revealBearer(owner);
        String path = PATH + "/" + card + "/number-reveal";
        var proof = debitRevealProof(owner, access, path);
        Map<String, String> block = Map.of("reason", "CUSTOMER_REQUEST");
        UUID authorization = verifiedServicing(owner, card, "block", block);
        var results = race(withBearer(access, jsonPost(path, proof)),
                authorized(owner, servicingRequest(card, "block", Map.of(
                        "reason", block.get("reason"), "verificationChallengeId", authorization))));
        assertThat(results.get(0).getResponse().getStatus()).isIn(200, 409);
        assertThat(results.get(1).getResponse().getStatus()).isEqualTo(200);
        mvc.perform(withBearer(access, jsonPost(path, proof))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.cardNumber").doesNotExist());
        completeServicing(owner, card, "unblock", Map.of());
        mvc.perform(withBearer(access, jsonPost(path, proof))).andExpect(status().is4xxClientError())
                .andExpect(jsonPath("$.cardNumber").doesNotExist());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUSPENDED", "CLOSURE_COOLING", "CLOSED"})
    void debitLinkedAccountLifecycleInvalidatesVerifiedRevelation(String state) throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = zeroBalanceAccount(owner);
        UUID card = issue(owner, account);
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isOk());
        String access = revealBearer(owner);
        String path = PATH + "/" + card + "/number-reveal";
        var proof = debitRevealProof(owner, access, path);
        jdbc.sql("""
                UPDATE account SET status = :status, updated_at = now(),
                    suspended_until = CASE WHEN :status = 'SUSPENDED' THEN now() + interval '1 hour' END,
                    closure_cooling_ends_at = CASE WHEN :status = 'CLOSURE_COOLING' THEN now() + interval '1 hour' END,
                    closed_at = CASE WHEN :status = 'CLOSED' THEN now() END WHERE id = :id
                """).param("status", state).param("id", account).update();
        mvc.perform(withBearer(access, jsonPost(path, proof))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CARD_REVEAL_NOT_ALLOWED"));
        assertThat(audits(card, "DEBIT_CARD_NUMBER_REVEALED")).isZero();
    }

    @Test
    void debitDisclosureRequiresCurrentAuthenticationRevisionAndEligibleIdentity() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        String path = PATH + "/" + card + "/number-reveal";
        String access = revealBearer(owner);
        var proof = debitRevealProof(owner, access, path);
        jdbc.sql("UPDATE user_account SET auth_revision = auth_revision + 1 WHERE id = :id")
                .param("id", owner.userId()).update();
        mvc.perform(withBearer(access, jsonPost(path, proof))).andExpect(status().isUnauthorized());
        String renewed = revealBearer(owner);
        mvc.perform(withBearer(renewed, jsonPost(path, proof))).andExpect(status().isForbidden());
        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :id").param("id", owner.userId()).update();
        mvc.perform(withBearer(renewed, jsonPost(path, Map.of("requestId", UUID.randomUUID()))))
                .andExpect(status().isUnauthorized());
        assertThat(audits(card, "DEBIT_CARD_NUMBER_REVEALED")).isZero();
    }

    @Test
    void debitVerificationExhaustionAndExpiryRejectWithoutDisclosure() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        String access = revealBearer(owner);
        String path = PATH + "/" + card + "/cvv-reveal";
        var start = Map.of("requestId", UUID.randomUUID());
        String challenge = body(mvc.perform(withBearer(access, jsonPost(path, start)))
                .andExpect(status().isAccepted()).andReturn()).get("challengeId").asString();
        String actual = code(owner);
        String wrong = actual.equals("000000") ? "111111" : "000000";
        String verify = path + "/challenges/" + challenge + "/verify";
        for (int attempt = 0; attempt < 5; attempt++) {
            mvc.perform(withBearer(access, jsonPost(verify, Map.of("code", wrong))))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OTP"));
        }
        mvc.perform(withBearer(access, jsonPost(path, start))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OTP_ATTEMPTS_EXCEEDED"));
        mvc.perform(withBearer(access, jsonPost(verify, Map.of("code", actual)))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OTP_ATTEMPTS_EXCEEDED"));
        mvc.perform(withBearer(access, jsonPost(path, Map.of("requestId", start.get("requestId"),
                "verificationChallengeId", challenge)))).andExpect(status().isForbidden());

        var next = Map.of("requestId", UUID.randomUUID());
        UUID expired = UUID.fromString(body(mvc.perform(withBearer(access, jsonPost(path, next)))
                .andExpect(status().isAccepted()).andReturn()).get("challengeId").asString());
        jdbc.sql("""
                UPDATE otp_challenge SET expires_at = last_code_issued_at + interval '1 microsecond'
                    WHERE challenge_reference = :id
                """).param("id", expired).update();
        mvc.perform(withBearer(access, jsonPost(path + "/challenges/" + expired + "/verify", Map.of("code", code(owner)))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CHALLENGE_EXPIRED"));
        mvc.perform(withBearer(access, jsonPost(path, next))).andExpect(status().isConflict());
        assertThat(audits(card, "DEBIT_CARD_CVV_REVEALED")).isZero();
    }

    @Test
    void debitDeliveryFailureLeavesAResendablePendingAttemptWithoutAProof() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        String access = revealBearer(owner);
        String path = PATH + "/" + card + "/cvv-reveal";
        var start = Map.of("requestId", UUID.randomUUID());
        doThrow(new com.apexbank.shared.email.EmailDeliveryException()).when(email)
                .send(anyString(), anyString(), anyString());
        mvc.perform(withBearer(access, jsonPost(path, start))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("OTP_DELIVERY_UNAVAILABLE"));
        var pending = body(mvc.perform(withBearer(access, jsonPost(path, start)))
                .andExpect(status().isAccepted()).andReturn());
        mvc.perform(withBearer(access, jsonPost(path, Map.of("requestId", start.get("requestId"),
                "verificationChallengeId", pending.get("challengeId").asString())))).andExpect(status().isForbidden());
        assertThat(audits(card, "DEBIT_CARD_CVV_REVEALED")).isZero();
    }

    private Map<String, Object> financialState() {
        return jdbc.sql("""
                SELECT (SELECT count(*) FROM financial_transaction) AS financial_transactions,
                       (SELECT count(*) FROM ledger_entry) AS ledger_entries,
                       (SELECT sum(balance) FROM ledger_account) AS ledger_balance,
                       (SELECT sum(balance) FROM account) AS account_balance
                """).query().singleRow();
    }

    @Test
    void debitCvvIsStableAndPriorProofsFailAfterLifecycleOrSessionChanges() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        String path = PATH + "/" + card + "/cvv-reveal";
        String refresh = tokens.issueRefreshToken(owner.userId(), persistedAuthRevision(owner)).tokenValue();
        String access = tokens.issueCustomerSessionAccessToken(owner.userId(), refresh).tokenValue();
        var lifecycleProof = debitRevealProof(owner, access, path);
        completeServicing(owner, card, "block", Map.of("reason", "CUSTOMER_REQUEST"));
        mvc.perform(withBearer(access, jsonPost(path, lifecycleProof))).andExpect(status().isConflict());
        completeServicing(owner, card, "unblock", Map.of());
        mvc.perform(withBearer(access, jsonPost(path, lifecycleProof))).andExpect(status().isForbidden());

        String first = debitCvv(owner, access, path);
        assertThat(first.matches("[0-9]{3}")).isTrue();
        assertThat(first.equals(debitCvv(owner, access, path))).isTrue();

        var revokedProof = debitRevealProof(owner, access, path);
        sessions.revoke(refresh, owner.userId(), "192.0.2.10");
        mvc.perform(withBearer(access, jsonPost(path, revokedProof))).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.cvv").doesNotExist());
        mvc.perform(withBearer(revealBearer(owner), jsonPost(path, revokedProof))).andExpect(status().isForbidden());
    }

    @Test
    void auditFailureRollsBackRevealProofConsumption() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        String access = revealBearer(owner);
        String path = PATH + "/" + card + "/cvv-reveal";
        var proof = debitRevealProof(owner, access, path);
        AuditRecorder target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(audit);
        doThrow(new IllegalStateException("Synthetic audit failure")).doCallRealMethod().when(target)
                .recordActorEvent(owner.userId(), owner.role(), null, "DEBIT_CARD_CVV_REVEALED", "DEBIT_CARD", card.toString());

        mvc.perform(withBearer(access, jsonPost(path, proof))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.cvv").doesNotExist());
        assertThat(audits(card, "DEBIT_CARD_CVV_REVEALED")).isZero();
        mvc.perform(withBearer(access, jsonPost(path, proof))).andExpect(status().isOk());
        assertThat(audits(card, "DEBIT_CARD_CVV_REVEALED")).isEqualTo(1);
    }

    private String debitCvv(Actor owner, String access, String path) throws Exception {
        var proof = debitRevealProof(owner, access, path);
        var response = body(mvc.perform(withBearer(access, jsonPost(path, proof))).andExpect(status().isOk()).andReturn());
        assertThat(response.propertyNames()).containsExactlyInAnyOrder("cvv", "displayDurationSeconds");
        return response.get("cvv").asString();
    }

    private Map<String, ?> debitRevealProof(Actor owner, String access, String path) throws Exception {
        UUID request = UUID.randomUUID();
        var pending = body(mvc.perform(withBearer(access, jsonPost(path, Map.of("requestId", request))))
                .andExpect(status().isAccepted()).andReturn());
        String proof = pending.get("challengeId").asString();
        mvc.perform(withBearer(access, jsonPost(path + "/challenges/" + proof + "/verify", Map.of("code", code(owner)))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.cvv").doesNotExist());
        return Map.of("requestId", request, "verificationChallengeId", proof);
    }

    private String revealBearer(Actor owner) {
        return tokens.issueCustomerSessionAccessToken(owner.userId(), tokens.issueRefreshToken(owner.userId(), persistedAuthRevision(owner)).tokenValue())
                .tokenValue();
    }

    private static MockHttpServletRequestBuilder withBearer(String access, MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + access);
    }

    @Test
    void submitsLimitIncreasesForReviewAndAppliesOneManagerDecision() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        String key = key();
        String type = "DOMESTIC_PER_TRANSACTION";
        UUID proof = limitProof(owner, card, type, "35", key);
        mvc.perform(authorized(owner, limitRequest(card, type, "36", proof, key)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("STRONG_AUTHENTICATION_REQUIRED"));
        var created = mvc.perform(authorized(owner, limitRequest(card, type, "35", proof, key)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING_MANAGER_REVIEW"))
                .andExpect(jsonPath("$.card.domesticTransactionLimit").value(25.0)).andReturn();
        UUID requestId = UUID.fromString(body(created).at("/request/requestId").asString());
        assertThat(audits(requestId, "DEBIT_CARD_LIMIT_REQUESTED")).isEqualTo(1);
        assertThat(body(mvc.perform(authorized(owner, limitRequest(card, type, "35", proof, key)))
                .andExpect(status().isCreated()).andReturn())).isEqualTo(body(created));
        assertThat(body(mvc.perform(authorized(owner, limitRequest(card, type, "35", null, key)))
                .andExpect(status().isCreated()).andReturn())).isEqualTo(body(created));
        String workQueue = "/api/v1/manager/branches/" + branch + "/work-queue";
        mvc.perform(authorized(branchManager, get(workQueue).param("type", "DEBIT_CARD_LIMIT")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].requestId", org.hamcrest.Matchers.hasItem(requestId.toString())));
        String path = managerLimitsPath();
        mvc.perform(authorized(owner, get(path))).andExpect(status().isForbidden());
        mvc.perform(authorized(actor(UserRole.MANAGER), get(path + "/" + requestId)))
                .andExpect(status().isForbidden());
        mvc.perform(authorized(branchManager, get(path).param("cardId", card.toString()).param("status", "PENDING")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].requestId").value(requestId.toString()));
        mvc.perform(authorized(branchManager, managerApprove(requestId, "36", key())))
                .andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("INVALID_CARD_LIMIT"));

        String decisionKey = key();
        var results = race(authorized(branchManager, managerApprove(requestId, "33", decisionKey)),
                authorized(branchManager, managerApprove(requestId, "33", decisionKey)));
        assertThat(results).allSatisfy(result -> assertThat(result.getResponse().getStatus()).isEqualTo(200));
        assertThat(body(results.getFirst())).isEqualTo(body(results.getLast()));
        assertThat(audits(requestId, "DEBIT_CARD_LIMIT_REQUEST_APPROVED")).isEqualTo(1);
        mvc.perform(authorized(branchManager, get(workQueue).param("type", "DEBIT_CARD_LIMIT")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].requestId",
                        org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem(requestId.toString()))));
        mvc.perform(authorized(branchManager, managerApprove(requestId, "34", key())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_ALREADY_RESOLVED"));
        mvc.perform(authorized(owner, get(PATH + "/" + card)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.domesticTransactionLimit").value(33.0))
                .andExpect(jsonPath("$.domesticMonthlyLimit").value(50.0));
    }

    @Test
    void limitDecreasesInvalidatePendingRequestsAndDisabledReviewAppliesIncreasesDirectly() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        String type = "INTERNATIONAL_PER_TRANSACTION";
        String pendingKey = key();
        UUID increase = limitProof(owner, card, type, "15", pendingKey);
        var pending = mvc.perform(authorized(owner, limitRequest(card, type, "15", increase, pendingKey)))
                .andExpect(status().isCreated()).andReturn();
        UUID request = UUID.fromString(body(pending).at("/request/requestId").asString());

        String decreaseKey = key();
        UUID decrease = limitProof(owner, card, type, "8", decreaseKey);
        mvc.perform(authorized(owner, limitRequest(card, type, "8", decrease, decreaseKey)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPLIED"));
        mvc.perform(authorized(branchManager, get(managerLimitsPath() + "/" + request)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("INVALIDATED"));

        for (String invalid : List.of("8.001", "21", "100000000000000000")) {
            mvc.perform(authorized(owner, limitRequest(card, type, invalid, null, key())))
                    .andExpect(status().isUnprocessableContent());
        }
        jdbc.sql("""
                UPDATE bank_configuration SET debit_card_policy = jsonb_set(debit_card_policy,
                    '{requireManagerApprovalForLimitIncrease}', 'false'::jsonb) WHERE id = 1
                """).update();
        String directKey = key();
        UUID direct = limitProof(owner, card, type, "12", directKey);
        mvc.perform(authorized(owner, limitRequest(card, type, "12", direct, directKey)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.card.internationalTransactionLimit").value(12.0));
        assertThat(audits(card, "DEBIT_CARD_LIMIT_CHANGED")).isEqualTo(2);
    }

    @Test
    void rejectsExpiredAndPolicyStaleRequestsAndKeepsRejectedHistory() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        UUID expired = pendingIncrease(owner, card, "DOMESTIC_MONTHLY", "60");
        jdbc.sql("""
                UPDATE card_limit_request SET created_at = now() - interval '2 hours', valid_till = now() - interval '1 hour'
                 WHERE id = :id
                """).param("id", expired).update();
        mvc.perform(authorized(branchManager, managerApprove(expired, "60", key())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_ALREADY_EXPIRED"));
        mvc.perform(authorized(branchManager, get(managerLimitsPath()).param("cardId", card.toString()).param("status", "EXPIRED")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].requestId").value(expired.toString()));
        mvc.perform(authorized(branchManager, get("/api/v1/manager/branches/" + branch + "/work-queue")
                        .param("type", "DEBIT_CARD_LIMIT")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].requestId",
                        org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem(expired.toString()))));
        UUID pending = pendingIncrease(owner, card, "DOMESTIC_MONTHLY", "65");
        jdbc.sql("""
                UPDATE bank_configuration SET debit_card_policy = jsonb_set(debit_card_policy,
                    '{domesticMonthly,maximum}', '60'::jsonb) WHERE id = 1
                """).update();
        mvc.perform(authorized(branchManager, managerApprove(pending, "59", key())))
                .andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("INVALID_CARD_LIMIT"));
        mvc.perform(authorized(branchManager, jsonPost(managerLimitsPath() + "/" + pending + "/decision",
                Map.of("decision", "REJECT", "reason", "Outside current policy")).header("Idempotency-Key", key())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.reviewedBy").value(branchManager.employeeId().toString()));
        mvc.perform(authorized(owner, get(PATH + "/" + card)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.domesticMonthlyLimit").value(50.0));
    }

    @Test
    void limitDecisionRollsBackWhenAuditInsertFails() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        UUID pending = pendingIncrease(owner, card, "INTERNATIONAL_MONTHLY", "32");
        String key = key();
        jdbc.sql("""
                ALTER TABLE audit_log ADD CONSTRAINT fixture_limit_decision_audit_failure
                CHECK (entity_id <> '%s' OR action <> 'DEBIT_CARD_LIMIT_REQUEST_APPROVED') NOT VALID
                """.formatted(pending)).update();
        try {
            mvc.perform(authorized(branchManager, managerApprove(pending, "32", key)))
                    .andExpect(status().is5xxServerError());
        } finally {
            jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT fixture_limit_decision_audit_failure").update();
        }
        mvc.perform(authorized(branchManager, get(managerLimitsPath() + "/" + pending)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));
        mvc.perform(authorized(owner, get(PATH + "/" + card)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.internationalMonthlyLimit").value(20.0));
        mvc.perform(authorized(branchManager, managerApprove(pending, "32", key)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
        assertThat(audits(pending, "DEBIT_CARD_LIMIT_REQUEST_APPROVED")).isEqualTo(1);
    }

    @Test
    void purchasesPostOneBalancedJournalAndKeepInternationalFeeAtBankLevel() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = account(owner, AccountType.SAVINGS);
        UUID card = issue(owner, account);
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isOk());
        setPin(owner, card, "8014");
        setPurchasePolicy(false, "10");
        mvc.perform(authorized(owner, purchase(card, "5", "Example Store", false, true, "8014", null, key())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CARD_ONLINE_DISABLED"));
        mvc.perform(authorized(owner, purchase(card, "5", "Example Store", true, false, "8014", null, key())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CARD_INTERNATIONAL_DISABLED"));
        completeServicing(owner, card, "controls", Map.of("onlineEnabled", true, "internationalEnabled", true));
        BigDecimal depositsBefore = branchDeposits();
        BigDecimal merchantBefore = ledgerBalance("MERCHANT_SETTLEMENT_CLEARING");
        BigDecimal feesBefore = ledgerBalance("FEE_INCOME");
        BigDecimal fundsBefore = ledgerBalance("BRANCH_FUNDS:" + branch);
        BigDecimal centralBefore = ledgerBalance("CENTRAL_FUNDING");

        String domesticKey = key();
        var domestic = mvc.perform(authorized(owner, purchase(card, "5", "Example Store", false, false, "8014", null, domesticKey)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.feeAmount").value(0.0)).andReturn();
        assertThat(body(mvc.perform(authorized(owner, purchase(card, "5.00", "Example Store", false, false,
                "8014", null, domesticKey))).andExpect(status().isOk()).andReturn())).isEqualTo(body(domestic));
        mvc.perform(authorized(owner, purchase(card, "5", "Other Store", false, false, "8014", null, domesticKey)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        var international = mvc.perform(authorized(owner, purchase(card, "8.75", "Example Shop", true, true, "8014", null, key())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.feeAmount").value(0.88))
                .andExpect(jsonPath("$.appliedFeeRate").value(10)).andExpect(jsonPath("$.balanceAfter").value(5.37))
                .andReturn();
        String reference = body(international).get("transactionReference").asString();
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        NotificationAssertions.expect(jdbc, NotificationType.CARD_PURCHASE_SUCCEEDED, NotificationAssertions.transaction(jdbc, reference),
                owner.userId());
        assertThat(jdbc.sql("""
                SELECT l.account_code || ' ' || e.entry_type || ' ' || e.amount FROM ledger_entry e
                JOIN ledger_account l ON l.id = e.ledger_account_id
                JOIN financial_transaction f ON f.id = e.financial_transaction_id
                WHERE f.transaction_reference = :reference
                """).param("reference", reference).query(String.class).list()).containsExactlyInAnyOrder(
                "CUSTOMER_DEPOSIT_LIABILITY:" + branch + " DEBIT 9.63", "MERCHANT_SETTLEMENT_CLEARING CREDIT 8.75",
                "FEE_INCOME CREDIT 0.88", "CUSTOMER_DEPOSIT_BACKING:" + branch + " CREDIT 9.63", "CARD_PURCHASE_BACKING DEBIT 9.63");
        assertThat(totalPurchases(card)).isEqualTo(2);
        assertThat(accountBalance(account)).isEqualByComparingTo("5.37");
        assertThat(depositsBefore.subtract(branchDeposits())).isEqualByComparingTo("14.63");
        assertThat(ledgerBalance("MERCHANT_SETTLEMENT_CLEARING").subtract(merchantBefore)).isEqualByComparingTo("13.75");
        assertThat(ledgerBalance("FEE_INCOME").subtract(feesBefore)).isEqualByComparingTo("0.88");
        assertThat(ledgerBalance("BRANCH_FUNDS:" + branch)).isEqualByComparingTo(fundsBefore);
        assertThat(ledgerBalance("CENTRAL_FUNDING")).isEqualByComparingTo(centralBefore);
    }

    @Test
    void purchaseOtpBindsTheMerchantAndAmountAndRollsBackWithFinancialPosting() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = account(owner, AccountType.SAVINGS);
        UUID card = issue(owner, account);
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isOk());
        setPin(owner, card, "8014");
        String key = key();
        var pending = mvc.perform(authorized(owner, purchase(card, "7.50", "Exact Merchant", false, false,
                "8014", null, key))).andExpect(status().isAccepted()).andReturn();
        UUID proof = UUID.fromString(body(pending).get("challengeId").asString());
        String code = code(owner);
        mvc.perform(authorized(owner, jsonPost(verificationPath(card, "block", proof), Map.of("code", code))))
                .andExpect(status().isForbidden());
        mvc.perform(authorized(owner, jsonPost(verificationPath(card, "purchase", proof), Map.of("code", code))))
                .andExpect(status().isOk());
        mvc.perform(authorized(owner, purchase(card, "7.50", "Different Merchant", false, false, "8014", proof, key)))
                .andExpect(status().isForbidden());
        mvc.perform(authorized(owner, purchase(card, "7.51", "Exact Merchant", false, false, "8014", proof, key)))
                .andExpect(status().isForbidden());

        BigDecimal deposits = branchDeposits();
        BigDecimal merchant = ledgerBalance("MERCHANT_SETTLEMENT_CLEARING");
        jdbc.sql("""
                ALTER TABLE audit_log ADD CONSTRAINT fixture_purchase_audit_failure
                CHECK (action <> 'DEBIT_CARD_PURCHASE_POSTED') NOT VALID
                """).update();
        try {
            mvc.perform(authorized(owner, purchase(card, "7.50", "Exact Merchant", false, false, "8014", proof, key)))
                    .andExpect(status().is5xxServerError());
        } finally {
            jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT fixture_purchase_audit_failure").update();
        }
        assertThat(totalPurchases(card)).isZero();
        assertThat(accountBalance(account)).isEqualByComparingTo("20.00");
        assertThat(branchDeposits()).isEqualByComparingTo(deposits);
        assertThat(ledgerBalance("MERCHANT_SETTLEMENT_CLEARING")).isEqualByComparingTo(merchant);
        mvc.perform(authorized(owner, purchase(card, "7.50", "Exact Merchant", false, false, "8014", proof, key)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.balanceAfter").value(12.50));
        mvc.perform(authorized(owner, purchase(card, "7.50", "Exact Merchant", false, false, "8014", proof, key())))
                .andExpect(status().isForbidden());
        assertThat(totalPurchases(card)).isEqualTo(1);
    }

    @Test
    void concurrentPurchasesCannotExceedMonthlyLimitAcrossReplacement() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        setPin(owner, card, "8014");
        setPurchasePolicy(false, "0");
        var results = race(authorized(owner, purchase(card, "0.001", "Store", false, false, "8014", null, key())),
                authorized(owner, purchase(card, "5", "Store", false, false, "8014", null, key())));
        assertThat(results.stream().map(result -> result.getResponse().getStatus())).containsExactlyInAnyOrder(400, 200);
        String key = key();
        UUID proof = replacementProof(owner, card, key);
        UUID successor = cardId(body(mvc.perform(authorized(owner, replacement(card, proof, key)))
                .andExpect(status().isCreated()).andReturn()));
        mvc.perform(authorized(owner, post(PATH + "/" + successor + "/activate"))).andExpect(status().isOk());
        setPin(owner, successor, "9116");
        jdbc.sql("UPDATE debit_card SET domestic_transaction_limit = 10, domestic_monthly_limit = 12 WHERE id = :id")
                .param("id", successor).update();

        results = race(authorized(owner, purchase(successor, "6", "Store One", false, false, "9116", null, key())),
                authorized(owner, purchase(successor, "6", "Store Two", false, false, "9116", null, key())));
        assertThat(results.stream().map(result -> result.getResponse().getStatus())).containsExactlyInAnyOrder(200, 409);
        var rejected = results.stream().filter(result -> result.getResponse().getStatus() == 409).findFirst().orElseThrow();
        assertThat(body(rejected).get("code").asString()).isEqualTo("CARD_MONTHLY_LIMIT_EXCEEDED");
        mvc.perform(authorized(owner, purchase(card, "1", "Store", false, false, "8014", null, key())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CARD_PERMANENTLY_UNUSABLE"));
        assertThat(totalPurchases(card)).isEqualTo(1);
        assertThat(totalPurchases(successor)).isEqualTo(1);
    }

    @Test
    void purchasePinFailuresPersistAndInternationalFeesCountAgainstFunds() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        setPin(owner, card, "8014");
        pinPolicy("maxPinAttempts", 2);
        setPurchasePolicy(false, "10");
        completeServicing(owner, card, "controls", Map.of("internationalEnabled", true));
        mvc.perform(authorized(owner, purchase(card, "10", "Store", false, false, "8014", null, key())))
                .andExpect(status().isOk());
        mvc.perform(authorized(owner, purchase(card, "10", "Store", true, false, "8014", null, key())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"));
        mvc.perform(authorized(owner, purchase(card, "11", "Store", true, false, "8014", null, key())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CARD_TRANSACTION_LIMIT_EXCEEDED"));
        mvc.perform(authorized(owner, purchase(card, "1", "Store", false, false, "7316", null, key())))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("INVALID_DEBIT_CARD_PIN"));
        mvc.perform(authorized(owner, purchase(card, "1", "Store", false, false, "7316", null, key())))
                .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("PIN_OPERATION_BLOCKED"));
        mvc.perform(authorized(owner, purchase(card, "1", "Store", false, false, "8014", null, key())))
                .andExpect(status().isTooManyRequests());
        assertThat(totalPurchases(card)).isEqualTo(1);
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        // Debit rejections happen before posting. The only committed purchase is the successful one.
        assertThat(jdbc.sql("""
                SELECT count(*) FROM notification WHERE recipient_id = :owner AND type = 'CARD_PURCHASE_FAILED'
                """).param("owner", owner.userId()).query(Long.class).single()).isZero();
    }

    @Test
    void transactionHistoryIsCardScopedWhileMonthlyUsageFollowsTheAccount() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = account(owner, AccountType.SAVINGS);
        UUID old = issue(owner, account);
        mvc.perform(authorized(owner, post(PATH + "/" + old + "/activate"))).andExpect(status().isOk());
        setPin(owner, old, "8014");
        completeServicing(owner, old, "controls", Map.of("internationalEnabled", true));
        setPurchasePolicy(false, "10");
        String domesticKey = key();
        mvc.perform(authorized(owner, purchase(old, "4", "Local Store", false, false, "8014", null, domesticKey)))
                .andExpect(status().isOk());
        mvc.perform(authorized(owner, purchase(old, "4.00", "Local Store", false, false, "8014", null, domesticKey)))
                .andExpect(status().isOk());
        var abroad = body(mvc.perform(authorized(owner, purchase(old, "2", "Foreign Store", true, false, "8014", null, key())))
                .andExpect(status().isOk()).andReturn());
        var zone = ZoneId.of("Asia/Kolkata");
        var timestamp = Instant.parse(abroad.get("transactionAt").asString());
        var day = timestamp.atZone(zone).toLocalDate().toString();

        String replacementKey = key();
        UUID proof = replacementProof(owner, old, replacementKey);
        UUID card = cardId(body(mvc.perform(authorized(owner, replacement(old, proof, replacementKey)))
                .andExpect(status().isCreated()).andReturn()));
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isOk());
        setPin(owner, card, "9013");
        mvc.perform(authorized(owner, purchase(card, "1", "New Card Store", false, false, "9013", null, key())))
                .andExpect(status().isOk());

        String previousHistory = PATH + "/" + old + "/transactions";
        mvc.perform(authorized(owner, get(previousHistory).param("pageSize", "1").param("from", day).param("to", day)
                .param("direction", "OUTGOING").param("status", "SUCCESS")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.totalPages").value(2)).andExpect(jsonPath("$.items[0].merchantName").value("Foreign Store"))
                .andExpect(jsonPath("$.items[0].isInternational").value(true)).andExpect(jsonPath("$.items[0].totalDebit").value(2.20))
                .andExpect(jsonPath("$.items[0].feeAmount").value(0.20));
        mvc.perform(authorized(owner, get(previousHistory).param("pageSize", "1").param("page", "1")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].merchantName").value("Local Store"));
        mvc.perform(authorized(owner, get(previousHistory).param("direction", "INCOMING")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(authorized(owner, get(previousHistory).param("status", "FAILED")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(authorized(owner, get(previousHistory).param("pageSize", "101"))).andExpect(status().isBadRequest());
        mvc.perform(authorized(actor(UserRole.CUSTOMER), get(previousHistory))).andExpect(status().isNotFound());
        mvc.perform(authorized(branchManager, get(previousHistory))).andExpect(status().isForbidden());
        mvc.perform(authorized(owner, get(PATH + "/" + card + "/transactions")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].merchantName").value("New Card Store"));
        mvc.perform(authorized(owner, get(PATH + "/" + card)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.monthlyUsage.domestic.used").value(5.0))
                .andExpect(jsonPath("$.monthlyUsage.international.used").value(2.0))
                .andExpect(jsonPath("$.monthlyUsage.domestic.remainingLimit").value(45.0));
        mvc.perform(authorized(owner, get(PATH + "/" + old)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.monthlyUsage.domestic.used").value(5.0))
                .andExpect(jsonPath("$.monthlyUsage.domestic.remainingLimit").doesNotExist());

        var month = YearMonth.from(timestamp.atZone(zone));
        var first = month.atDay(1).atStartOfDay(zone).toInstant();
        var until = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant();
        var tx = new TransactionTemplate(transactions);
        tx.setReadOnly(true);
        var previousMonth = tx.execute(status -> purchaseHistory.monthlyUsage(account, first.minusNanos(1)));
        var thisMonth = tx.execute(status -> purchaseHistory.monthlyUsage(account, first));
        var nextMonth = tx.execute(status -> purchaseHistory.monthlyUsage(account, until));
        assertThat(previousMonth.international()).isEqualByComparingTo("0");
        assertThat(thisMonth.international()).isEqualByComparingTo("2");
        assertThat(nextMonth.international()).isEqualByComparingTo("0");

        mvc.perform(authorized(owner, get("/api/v1/accounts/" + account + "/transactions")
                .param("transactionType", "DEBIT_CARD_PURCHASE").param("direction", "OUTGOING")
                .param("transferMethod", "DEBIT_CARD").param("pageSize", "1")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].transferMethod").value("DEBIT_CARD"));
    }

    @Test
    void cardHistorySurvivesAccountClosure() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = account(owner, AccountType.SAVINGS);
        UUID card = issue(owner, account);
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isOk());
        setPin(owner, card, "8014");
        setPurchasePolicy(false, "0");
        mvc.perform(authorized(owner, purchase(card, "20", "Last Store", false, false, "8014", null, key())))
                .andExpect(status().isOk());
        jdbc.sql("""
                UPDATE account SET status = 'CLOSURE_COOLING', closure_cooling_ends_at = updated_at + interval '1 microsecond'
                WHERE id = :id
                """).param("id", account).update();
        accountExpiry.expireBatch();
        mvc.perform(authorized(owner, get(PATH + "/" + card))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
        mvc.perform(authorized(owner, get(PATH + "/" + card + "/transactions"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1)).andExpect(jsonPath("$.items[0].amount").value(20));
    }

    @Test
    void purchaseAndAccountTransferCannotSpendTheSameBalance() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID source = account(owner, AccountType.SAVINGS);
        UUID destinationBranch = createBranchFor(actor(UserRole.MANAGER));
        UUID destination = account(owner, AccountType.CURRENT, destinationBranch);
        UUID card = issue(owner, source);
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isOk());
        setPin(owner, card, "8014");
        setPurchasePolicy(false, "0");
        jdbc.sql("""
                UPDATE bank_configuration SET transfer_minimum = .01, transfer_maximum = 100,
                    account_ifsc_maximum = 100, own_account_maximum = 100, upi_maximum = 100,
                    transfer_daily_maximum = 100, transfer_daily_count = 20, transfer_otp_threshold = 100
                WHERE id = 1
                """).update();
        var results = race(authorized(owner, purchase(card, "12", "Race Merchant", false, false, "8014", null, key())),
                authorized(owner, jsonPost("/api/v1/transfers/own-account", Map.of("sourceAccountId", source,
                        "destinationAccountId", destination, "amount", 12)).header("Idempotency-Key", key())));
        int purchaseStatus = results.getFirst().getResponse().getStatus();
        int transferStatus = results.getLast().getResponse().getStatus();
        assertThat(purchaseStatus == 200 ? transferStatus : purchaseStatus).isEqualTo(409);
        assertThat(purchaseStatus == 200 || transferStatus == 201).isTrue();
        assertThat(accountBalance(source)).isEqualByComparingTo("8.00");
        assertThat(accountBalance(destination)).isEqualByComparingTo(transferStatus == 201 ? "32.00" : "20.00");
        assertThat(totalPurchases(card)).isEqualTo(purchaseStatus == 200 ? 1 : 0);
    }

    @Test
    void permanentBlockRacingPurchasePreservesAnyCompletedPurchaseAcrossReplacement() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var account = account(owner, AccountType.SAVINGS);
        UUID old = issue(owner, account);
        mvc.perform(authorized(owner, post(PATH + "/" + old + "/activate"))).andExpect(status().isOk());
        setPin(owner, old, "8014");
        setPurchasePolicy(false, "0");
        UUID stolenProof = verifiedServicing(owner, old, "block", Map.of("reason", "STOLEN"));
        var race = race(authorized(owner, purchase(old, "4", "Race Merchant", false, false, "8014", null, key())),
                authorized(owner, servicingRequest(old, "block", Map.of("reason", "STOLEN", "verificationChallengeId", stolenProof))));
        assertThat(race.getLast().getResponse().getStatus()).isEqualTo(200);
        assertThat(race.getFirst().getResponse().getStatus()).isIn(200, 409);
        boolean posted = race.getFirst().getResponse().getStatus() == 200;
        assertThat(totalPurchases(old)).isEqualTo(posted ? 1 : 0);
        mvc.perform(authorized(owner, purchase(old, "1", "Race Merchant", false, false, "8014", null, key())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CARD_PERMANENTLY_UNUSABLE"));

        String key = key();
        UUID replacementProof = replacementProof(owner, old, key);
        UUID current = cardId(body(mvc.perform(authorized(owner, replacement(old, replacementProof, key)))
                .andExpect(status().isCreated()).andReturn()));
        mvc.perform(authorized(owner, post(PATH + "/" + current + "/activate"))).andExpect(status().isOk());
        setPin(owner, current, "9013");
        mvc.perform(authorized(owner, purchase(current, "1", "Successor Merchant", false, false, "9013", null, key())))
                .andExpect(status().isOk());
        assertThat(accountBalance(account)).isEqualByComparingTo(posted ? "15.00" : "19.00");
        mvc.perform(authorized(owner, get(PATH + "/" + current))).andExpect(status().isOk())
                .andExpect(jsonPath("$.monthlyUsage.domestic.used").value(posted ? 5.0 : 1.0));
    }

    @Test
    void replacementRacingPurchaseInvalidatesPendingApprovalAndKeepsAnyCompletedPurchase() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = account(owner, AccountType.SAVINGS);
        UUID card = issue(owner, account);
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isOk());
        setPin(owner, card, "8014");
        setPurchasePolicy(false, "0");
        UUID request = pendingIncrease(owner, card, "DOMESTIC_MONTHLY", "70");
        String replacementKey = key();
        UUID proof = replacementProof(owner, card, replacementKey);
        var results = race(authorized(owner, purchase(card, "5", "Race Merchant", false, false, "8014", null, key())),
                authorized(owner, replacement(card, proof, replacementKey)));
        assertThat(results.getLast().getResponse().getStatus()).isEqualTo(201);
        assertThat(results.getFirst().getResponse().getStatus()).isIn(200, 409);
        boolean posted = results.getFirst().getResponse().getStatus() == 200;
        assertThat(totalPurchases(card)).isEqualTo(posted ? 1 : 0);
        assertThat(accountBalance(account)).isEqualByComparingTo(posted ? "15.00" : "20.00");
        mvc.perform(authorized(branchManager, managerApprove(request, "70", key())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_ALREADY_RESOLVED"));
    }

    @Test
    void pendingLimitBlocksPurchaseUntilApprovedAndConcurrentRetriesPostOnce() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        setPin(owner, card, "8014");
        completeServicing(owner, card, "controls", Map.of("internationalEnabled", true));
        UUID pending = pendingIncrease(owner, card, "INTERNATIONAL_PER_TRANSACTION", "15");
        setPurchasePolicy(false, "0");
        mvc.perform(authorized(owner, purchase(card, "12", "Approved Limit Merchant", true, false, "8014", null, key())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CARD_TRANSACTION_LIMIT_EXCEEDED"));
        mvc.perform(authorized(branchManager, managerApprove(pending, "12", key()))).andExpect(status().isOk());
        String key = key();
        var results = race(authorized(owner, purchase(card, "12", "Approved Limit Merchant", true, false, "8014", null, key)),
                authorized(owner, purchase(card, "12", "Approved Limit Merchant", true, false, "8014", null, key)));
        assertThat(results).allSatisfy(result -> assertThat(result.getResponse().getStatus()).isEqualTo(200));
        assertThat(body(results.getFirst())).isEqualTo(body(results.getLast()));
        assertThat(body(results.getFirst()).get("feeAmount").decimalValue()).isEqualByComparingTo("0.00");
        assertThat(totalPurchases(card)).isEqualTo(1);
    }

    @Test
    void suspendedAndCoolingAccountsRejectPurchasesEvenWhenTheCardIsActive() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = zeroBalanceAccount(owner);
        UUID card = issue(owner, account);
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isOk());
        setPin(owner, card, "8014");
        jdbc.sql("UPDATE account SET status = 'SUSPENDED', suspended_until = now() + interval '1 day' WHERE id = :id")
                .param("id", account).update();
        mvc.perform(authorized(owner, purchase(card, "1", "Merchant", false, false, "8014", null, key())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CARD_NOT_ELIGIBLE"));
        jdbc.sql("""
                UPDATE account SET status = 'CLOSURE_COOLING', suspended_until = NULL,
                    closure_cooling_ends_at = updated_at + interval '1 microsecond'
                WHERE id = :id
                """).param("id", account).update();
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try (executor) {
            var start = new CountDownLatch(1);
            var purchase = executor.submit(() -> perform(authorized(owner,
                    purchase(card, "1", "Merchant", false, false, "8014", null, key())), start));
            var closure = executor.submit(() -> {
                start.await();
                accountExpiry.expireBatch();
                return null;
            });
            start.countDown();
            assertThat(purchase.get(20, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(409);
            closure.get(20, TimeUnit.SECONDS);
        }
        assertThat(totalPurchases(card)).isZero();
        mvc.perform(authorized(owner, get(PATH + "/" + card))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
    }

    @Test
    void issuesOnceAndReplaysTheOriginalMaskedResponse() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var account = account(owner, AccountType.SAVINGS);
        String key = key();
        var response = mvc.perform(authorized(owner, issuance(account, key)))
                .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.accountId").value(account.toString()))
                .andExpect(jsonPath("$.status").value("ISSUED")).andExpect(jsonPath("$.activated").value(false))
                .andExpect(jsonPath("$.onlineEnabled").value(false)).andExpect(jsonPath("$.internationalEnabled").value(false))
                .andExpect(jsonPath("$.domesticTransactionLimit").value(25.0))
                .andExpect(jsonPath("$.domesticMonthlyLimit").value(50.0))
                .andExpect(jsonPath("$.internationalTransactionLimit").value(10.0))
                .andExpect(jsonPath("$.internationalMonthlyLimit").value(20.0))
                .andReturn();
        var card = body(response);
        UUID id = cardId(card);
        assertThat(card.get("maskedCardNumber").asString()).isEqualTo("************" + card.get("lastFour").asString());
        assertThat(card.propertyNames()).doesNotContain("numberCiphertext", "numberFingerprint", "cardNumber", "pinHash", "cvv");
        assertThat(jdbc.sql("""
                SELECT pin_hash IS NULL AND expires_at - created_at = interval '365 days'
                  FROM debit_card WHERE id = :id
                """).param("id", id).query(Boolean.class).single()).isTrue();

        mvc.perform(authorized(owner, post(PATH + "/" + id + "/activate"))).andExpect(status().isOk());
        assertThat(body(mvc.perform(authorized(owner, issuance(account, key))).andExpect(status().isCreated()).andReturn()))
                .isEqualTo(card);
        mvc.perform(authorized(owner, issuance(account, key()))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CARD_ALREADY_ISSUED"));
        assertThat(audits(id, "DEBIT_CARD_ISSUED")).isEqualTo(1);
    }

    @Test
    void rejectsWrongRoleWrongOwnerAndIneligibleProductOrLifecycle() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var intruder = actor(UserRole.CUSTOMER);
        var savings = account(owner, AccountType.SAVINGS);
        var current = account(owner, AccountType.CURRENT);
        mvc.perform(issuance(savings, key())).andExpect(status().isUnauthorized());
        mvc.perform(authorized(admin, issuance(savings, key()))).andExpect(status().isForbidden());
        mvc.perform(authorized(intruder, issuance(savings, key()))).andExpect(status().isNotFound());
        mvc.perform(authorized(owner, issuance(current, key()))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CARD_NOT_ELIGIBLE"));
        jdbc.sql("UPDATE account SET status = 'SUSPENDED', suspended_until = now() + interval '1 day' WHERE id = :id")
                .param("id", savings).update();
        mvc.perform(authorized(owner, issuance(savings, key()))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CARD_NOT_ELIGIBLE"));
    }

    @Test
    void listsOwnedHistoryAndConcealsTheExistenceOfAnotherCustomersCard() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var other = actor(UserRole.CUSTOMER);
        var account = account(owner, AccountType.SAVINGS);
        var card = issue(owner, account);
        var hidden = issue(other, account(other, AccountType.SAVINGS));
        jdbc.sql("UPDATE debit_card SET status = 'REPLACED' WHERE id = :id").param("id", card).update();
        var latest = issue(owner, account);
        var list = body(mvc.perform(authorized(owner, get(PATH))).andExpect(status().isOk()).andReturn());
        assertThat(list.size()).isEqualTo(2);
        assertThat(cardId(list.get(0))).isEqualTo(latest);
        assertThat(cardId(list.get(1))).isEqualTo(card);
        mvc.perform(authorized(owner, get(PATH + "/" + card))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REPLACED"));
        mvc.perform(authorized(owner, get(PATH + "/" + hidden))).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CARD_NOT_FOUND"));
        mvc.perform(authorized(owner, get(PATH + "/" + UUID.randomUUID()))).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CARD_NOT_FOUND"));
        mvc.perform(authorized(other, post(PATH + "/" + latest + "/activate"))).andExpect(status().isNotFound());
    }

    @Test
    void concurrentIssuanceAndRepeatedActivationCreateOnlyOneEffectEach() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var account = account(owner, AccountType.SAVINGS);
        var issued = race(authorized(owner, issuance(account, key())), authorized(owner, issuance(account, key())));
        assertThat(issued.stream().map(result -> result.getResponse().getStatus())).containsExactlyInAnyOrder(201, 409);
        UUID card = cardId(body(issued.stream().filter(result -> result.getResponse().getStatus() == 201).findFirst().orElseThrow()));
        var path = PATH + "/" + card + "/activate";
        var activated = race(authorized(owner, post(path)), authorized(owner, post(path)));
        assertThat(activated.stream().map(result -> result.getResponse().getStatus())).containsExactly(200, 200);
        assertThat(audits(card, "DEBIT_CARD_ISSUED")).isEqualTo(1);
        assertThat(audits(card, "DEBIT_CARD_ACTIVATED")).isEqualTo(1);
    }

    @Test
    void verifiesEmailBeforeActivationAndRejectsCrossCardEvidence() throws Exception {
        activationPolicy("EMAIL_OTP");
        var owner = actor(UserRole.CUSTOMER);
        UUID account = account(owner, AccountType.SAVINGS);
        UUID card = issue(owner, account);
        jdbc.sql("UPDATE bank_configuration SET debit_card_policy = jsonb_set(debit_card_policy,'{currentEligible}','true')")
                .update();
        UUID second = issue(owner, account(owner, AccountType.CURRENT));
        var path = PATH + "/" + card + "/activate";
        var challenge = body(mvc.perform(authorized(owner, post(path))).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED")).andReturn());
        UUID proof = UUID.fromString(challenge.get("challengeId").asString());
        var verify = PATH + "/" + card + "/activation-challenges/" + proof + "/verify";
        mvc.perform(authorized(owner, jsonPost(verify, Map.of("code", code(owner))))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VERIFIED"));
        mvc.perform(authorized(owner, jsonPost(PATH + "/" + second + "/activate",
                Map.of("verificationChallengeId", proof)))).andExpect(status().isForbidden());
        mvc.perform(authorized(owner, jsonPost(path, Map.of("verificationChallengeId", proof))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.activated").value(true));
        mvc.perform(authorized(owner, jsonPost(path, Map.of("verificationChallengeId", proof))))
                .andExpect(status().isOk());
        assertThat(audits(card, "DEBIT_CARD_ACTIVATED")).isEqualTo(1);
    }

    @Test
    void refusesExpiryAndTerminalStatesAndRetainsThePreviousCardAfterIssuance() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var account = account(owner, AccountType.SAVINGS);
        UUID card = issue(owner, account);
        jdbc.sql("""
                UPDATE debit_card SET
                    expires_at = created_at + interval '1 microsecond' WHERE id = :id
                """).param("id", card).update();
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CARD_EXPIRED"));
        UUID next = issue(owner, account);
        assertThat(jdbc.sql("SELECT status FROM debit_card WHERE id = :id").param("id", card).query(String.class).single())
                .isEqualTo("EXPIRED");
        jdbc.sql("UPDATE debit_card SET status = 'PERMANENTLY_UNUSABLE' WHERE id = :id").param("id", next).update();
        mvc.perform(authorized(owner, post(PATH + "/" + next + "/activate"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CARD_PERMANENTLY_UNUSABLE"));
    }

    @Test
    void rollsBackCardStateAuditAndIdempotencyTogether() {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = account(owner, AccountType.SAVINGS);
        String key = key();
        var transaction = new TransactionTemplate(transactions);
        UUID rolledBack = transaction.execute(tx -> {
            UUID id = cards.issue(owner, account, key).cardId();
            assertThat(audits(id, "DEBIT_CARD_ISSUED")).isEqualTo(1);
            tx.setRollbackOnly();
            return id;
        });
        assertThat(audits(rolledBack, "DEBIT_CARD_ISSUED")).isZero();
        UUID card = cards.issue(owner, account, key).cardId();
        assertThat(card).isNotEqualTo(rolledBack);

        transaction.executeWithoutResult(tx -> {
            assertThat(cards.activate(owner, card, null, "192.0.2.10")).isInstanceOf(DebitCards.Activated.class);
            assertThat(audits(card, "DEBIT_CARD_ACTIVATED")).isEqualTo(1);
            tx.setRollbackOnly();
        });
        assertThat(audits(card, "DEBIT_CARD_ACTIVATED")).isZero();
        assertThat(cards.get(owner, card).status()).isEqualTo("ISSUED");
    }

    @Test
    void validatesAndAuthorizesDebitCardPolicyChangesOverHttp() throws Exception {
        var path = "/api/v1/admin/configuration/settings/debitCardPolicy";
        var current = body(mvc.perform(authorized(admin, get(path))).andExpect(status().isOk()).andReturn());
        var policy = (ObjectNode) current.get("value").deepCopy();
        var maximum = new BigDecimal("99999999999999999.99");
        ((ObjectNode) policy.get("domesticMonthly")).put("maximum", maximum);
        var who = actor(UserRole.CUSTOMER);
        var payload = Map.of("value", policy, "expectedVersion", current.get("version").asLong(), "reason", "Fixture");
        mvc.perform(authorized(who, patch(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload))))
                .andExpect(status().isForbidden());
        var invalid = json.createObjectNode().put("pinLength", 2);
        mvc.perform(authorized(admin, patch(path).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("value", invalid, "expectedVersion", 0, "reason", "Fixture")))))
                .andExpect(status().isUnprocessableContent());
        mvc.perform(authorized(admin, patch(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload))))
                .andExpect(status().isOk());
        assertThat(jdbc.sql("SELECT debit_card_policy->'domesticMonthly'->>'maximum' FROM bank_configuration")
                .query(BigDecimal.class).single()).isEqualByComparingTo(maximum);
    }

    @Test
    void setsAndChangesPinWithSingleUseEvidenceAndKeepsSensitiveValuesOutOfOutput(CapturedOutput output) throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var card = activeCard(owner);
        pinPolicy("pinLength", 12);
        String firstPin = "918574302681";
        String newPin = "201638795450";
        UUID setup = pinChallenge(owner, card, Map.of("newPin", firstPin));
        verifyPinChallenge(owner, card, setup, code(owner), 200);
        var completed = submitPin(owner, card, Map.of("newPin", firstPin, "verificationChallengeId", setup), 200);
        assertThat(completed.getResponse().getContentAsString()).isEmpty();
        assertThat(pinHash(card)).startsWith("$argon2id$").doesNotContain(firstPin);

        submitPin(owner, card, Map.of("newPin", firstPin, "verificationChallengeId", setup), 403);
        var change = Map.of("currentPin", firstPin, "newPin", newPin);
        UUID changeProof = pinChallenge(owner, card, change);
        verifyPinChallenge(owner, card, changeProof, code(owner), 200);
        submitPin(owner, card, Map.of("currentPin", firstPin, "newPin", "273951046829",
                "verificationChallengeId", changeProof), 403);
        submitPin(owner, card, Map.of("currentPin", firstPin, "newPin", newPin, "verificationChallengeId", changeProof), 200);
        submitPin(owner, card, Map.of("currentPin", newPin, "newPin", firstPin, "verificationChallengeId", changeProof), 403);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> pinVerifier.requireCurrentPin(owner, card, newPin));
        assertThat(audits(card, "DEBIT_CARD_PIN_SET")).isEqualTo(1);
        assertThat(audits(card, "DEBIT_CARD_PIN_CHANGED")).isEqualTo(1);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_log
                 WHERE entity_id = :id AND (old_state IS NOT NULL OR new_state IS NOT NULL OR reason IS NOT NULL)
                """).param("id", card.toString()).query(Long.class).single()).isZero();
        assertThat(output.getAll()).doesNotContain(firstPin, newPin, pinHash(card));
    }

    @Test
    void rejectsInvalidPinTypesWrongOrExpiredOtpAndCrossCardProof() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var card = activeCard(owner);
        jdbc.sql("UPDATE bank_configuration SET debit_card_policy = jsonb_set(debit_card_policy,'{currentEligible}','true')")
                .update();
        var other = issue(owner, account(owner, AccountType.CURRENT));
        mvc.perform(authorized(owner, post(PATH + "/" + other + "/activate"))).andExpect(status().isOk());
        submitPin(owner, card, Map.of("newPin", 6543), 400);
        submitPin(owner, card, Map.of("newPin", "６５４３"), 400);
        submitPin(owner, card, Map.of("newPin", "12345"), 400);
        UUID proof = pinChallenge(owner, card, Map.of("newPin", "6543"));
        String otp = code(owner);
        verifyPinChallenge(owner, card, proof, otp.equals("111111") ? "222222" : "111111", 400);
        verifyPinChallenge(owner, card, proof, otp, 200);
        submitPin(owner, other, Map.of("newPin", "6543", "verificationChallengeId", proof), 403);
        jdbc.sql("""
                UPDATE otp_challenge SET expires_at = verified_at + interval '1 microsecond' WHERE challenge_reference = :id
                """).param("id", proof).update();
        submitPin(owner, card, Map.of("newPin", "6543", "verificationChallengeId", proof), 403);
        assertThat(pinHash(card)).isNull();
        assertThat(pinHash(other)).isNull();
    }

    @Test
    void concurrentSetupConsumesProofAndWritesCredentialExactlyOnce() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var card = activeCard(owner);
        UUID proof = pinChallenge(owner, card, Map.of("newPin", "8014"));
        verifyPinChallenge(owner, card, proof, code(owner), 200);
        var fields = Map.of("newPin", "8014", "verificationChallengeId", proof);
        var results = race(authorized(owner, pinRequest(card, fields)), authorized(owner, pinRequest(card, fields)));
        assertThat(results.stream().map(result -> result.getResponse().getStatus())).containsExactlyInAnyOrder(200, 403);
        assertThat(audits(card, "DEBIT_CARD_PIN_SET")).isEqualTo(1);
    }

    @Test
    void sharesBlockAcrossVerificationAndPinChangeEvenAfterDatabaseRollback() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var card = activeCard(owner);
        setPin(owner, card, "8014");
        UUID proof = pinChallenge(owner, card, Map.of("currentPin", "8014", "newPin", "0918"));
        String verificationCode = code(owner);
        pinPolicy("pinBlockSeconds", 3);
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> new TransactionTemplate(transactions)
                    .executeWithoutResult(tx -> pinVerifier.requireCurrentPin(owner, card, "8114")))
                    .isInstanceOfSatisfying(ApexBankException.class,
                            failure -> assertThat(failure.getErrorCode()).isEqualTo("INVALID_DEBIT_CARD_PIN"));
        }
        var blocked = body(submitPin(owner, card, Map.of("currentPin", "8114", "newPin", "0918"), 429));
        assertThat(blocked.get("code").asString()).isEqualTo("PIN_OPERATION_BLOCKED");
        verifyPinChallenge(owner, card, proof, verificationCode, 429);
        // A threshold increase leaves the existing block in force.
        pinPolicy("maxPinAttempts", 10);
        submitPin(owner, card, Map.of("currentPin", "8014", "newPin", "0918"), 429);
        await().atMost(java.time.Duration.ofSeconds(6)).until(() -> !Boolean.TRUE.equals(redis.hasKey(counterKey(card))));
        verifyPinChallenge(owner, card, proof, verificationCode, 200);
        submitPin(owner, card, Map.of("currentPin", "8014", "newPin", "0918", "verificationChallengeId", proof), 200);
    }

    @Test
    void parallelIncorrectPinsCannotCrossTheConfiguredThreshold() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var card = activeCard(owner);
        setPin(owner, card, "8014");
        pinPolicy("maxPinAttempts", 2);
        var fields = Map.of("currentPin", "8114", "newPin", "0918");
        var results = race(authorized(owner, pinRequest(card, fields)), authorized(owner, pinRequest(card, fields)));
        assertThat(results.stream().map(result -> result.getResponse().getStatus())).containsExactlyInAnyOrder(403, 429);
        submitPin(owner, card, Map.of("currentPin", "8014", "newPin", "0918"), 429);
        assertThat(redis.opsForValue().get(counterKey(card))).isEqualTo("BLOCKED");
    }

    @Test
    void failsClosedWhenTheRedisAttemptCounterCannotBeReached() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var card = activeCard(owner);
        setPin(owner, card, "8014");
        doThrow(new RedisConnectionFailureException("fixture Redis failure")).when(redis).execute(
                argThat(script -> script.getScriptAsString().contains("attempts + 1")),
                eq(List.of(counterKey(card))), anyString(), anyString(), anyString());
        var pin = body(submitPin(owner, card, Map.of("currentPin", "8014", "newPin", "0918"), 503));
        assertThat(pin.get("code").asString()).isEqualTo("DEBIT_CARD_PIN_UNAVAILABLE");
        assertThat(audits(card, "DEBIT_CARD_PIN_CHANGED")).isZero();
    }

    @Test
    void pinRequiresOwnershipAndAnActiveUnexpiredNonterminalCard() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var other = actor(UserRole.CUSTOMER);
        var card = issue(owner, account(owner, AccountType.SAVINGS));
        submitPin(other, card, Map.of("newPin", "8014"), 404);
        submitPin(admin, card, Map.of("newPin", "8014"), 403);
        var issued = body(submitPin(owner, card, Map.of("newPin", "8014"), 409));
        assertThat(issued.get("code").asString()).isEqualTo("CARD_NOT_ACTIVE");
        jdbc.sql("UPDATE debit_card SET expires_at = created_at + interval '1 microsecond' WHERE id = :id")
                .param("id", card).update();
        var expired = body(submitPin(owner, card, Map.of("newPin", "8014"), 409));
        assertThat(expired.get("code").asString()).isEqualTo("CARD_EXPIRED");
        jdbc.sql("UPDATE debit_card SET status = 'PERMANENTLY_UNUSABLE' WHERE id = :id").param("id", card).update();
        var terminal = body(submitPin(owner, card, Map.of("newPin", "8014"), 409));
        assertThat(terminal.get("code").asString()).isEqualTo("CARD_PERMANENTLY_UNUSABLE");
    }

    @Test
    void blocksAndUnblocksWithOtpAndPreservesPinFlagsLimitsAndTemporaryPinBlock() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        setPin(owner, card, "8014");
        String originalHash = pinHash(card);
        var enabled = completeServicing(owner, card, "controls", Map.of("onlineEnabled", true, "internationalEnabled", true));
        var pin = Map.of("currentPin", "8114", "newPin", "0918");
        pinPolicy("maxPinAttempts", 2);
        submitPin(owner, card, pin, 403);
        submitPin(owner, card, pin, 429);

        var blocked = completeServicing(owner, card, "block", Map.of("reason", "SUSPECTED_FRAUD"));
        assertThat(blocked.get("status").asString()).isEqualTo("BLOCKED");
        assertThat(jdbc.sql("SELECT reason FROM audit_log WHERE entity_id = :id AND action = 'DEBIT_CARD_BLOCKED'")
                .param("id", card.toString()).query(String.class).single()).isEqualTo("SUSPECTED_FRAUD");
        var active = completeServicing(owner, card, "unblock", Map.of());
        assertThat(active).isEqualTo(enabled);
        assertThat(pinHash(card)).isEqualTo(originalHash);
        assertThat(redis.opsForValue().get(counterKey(card))).isEqualTo("BLOCKED");
        submitPin(owner, card, Map.of("currentPin", "8014", "newPin", "0918"), 429);
        assertThat(audits(card, "DEBIT_CARD_BLOCKED")).isEqualTo(1);
        assertThat(audits(card, "DEBIT_CARD_UNBLOCKED")).isEqualTo(1);
    }

    @Test
    void rejectsInvalidReasonsHiddenCardsAndNonCustomerRoles() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var other = actor(UserRole.CUSTOMER);
        var manager = actor(UserRole.MANAGER);
        UUID card = activeCard(owner);
        service(owner, card, "block", Map.of("reason", "OTHER"), 400);
        service(owner, card, "block", Map.of(), 400);
        for (var operation : List.of("block", "unblock", "controls")) {
            Map<String, ?> fields = switch (operation) {
                case "block" -> Map.of("reason", "CUSTOMER_REQUEST");
                case "controls" -> Map.of("onlineEnabled", true);
                default -> Map.of();
            };
            service(other, card, operation, fields, 404);
            service(admin, card, operation, fields, 403);
            service(manager, card, operation, fields, 403);
            mvc.perform(servicingRequest(card, operation, fields)).andExpect(status().isUnauthorized());
            mvc.perform(authorized(other, jsonPost(verificationPath(card, operation, UUID.randomUUID()),
                    Map.of("code", "123456")))).andExpect(status().isNotFound());
        }
    }

    @Test
    void reportsBlockedCardStolenAndReplacesItOnceWithoutCopyingSecretsOrControls() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        setPin(owner, card, "8014");
        UUID pending = pendingIncrease(owner, card, "DOMESTIC_MONTHLY", "75");
        completeServicing(owner, card, "controls", Map.of("onlineEnabled", true));
        completeServicing(owner, card, "block", Map.of("reason", "SUSPECTED_FRAUD"));
        var missing = completeServicing(owner, card, "block", Map.of("reason", "STOLEN"));
        assertThat(missing.get("status").asString()).isEqualTo("PERMANENTLY_UNUSABLE");
        assertThat(service(owner, card, "block", Map.of("reason", "STOLEN"), 200)).isEqualTo(missing);
        assertThat(audits(card, "DEBIT_CARD_REPORTED_MISSING")).isEqualTo(1);
        service(owner, card, "unblock", Map.of(), 409);
        submitPin(owner, card, Map.of("newPin", "8014"), 409);
        mvc.perform(authorized(branchManager, managerApprove(pending, "75", key())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_ALREADY_RESOLVED"));

        String key = key();
        UUID proof = replacementProof(owner, card, key);
        var results = race(authorized(owner, replacement(card, proof, key)),
                authorized(owner, replacement(card, proof, key)));
        assertThat(results).allSatisfy(result -> assertThat(result.getResponse().getStatus()).isEqualTo(201));
        var issued = body(results.getFirst());
        assertThat(issued).isEqualTo(body(results.getLast()));
        assertThat(body(mvc.perform(authorized(owner, replacement(card, null, key)))
                .andExpect(status().isCreated()).andReturn())).isEqualTo(issued);
        assertThat(issued.get("accountId")).isEqualTo(missing.get("accountId"));
        assertThat(issued.get("status").asString()).isEqualTo("ISSUED");
        assertThat(issued.get("onlineEnabled").asBoolean()).isFalse();
        UUID replacement = cardId(issued);
        assertThat(replacement).isNotEqualTo(card);
        assertThat(pinHash(replacement)).isNull();
        assertThat(jdbc.sql("SELECT replaces_card_id FROM debit_card WHERE id = :id").param("id", replacement)
                .query(UUID.class).single()).isEqualTo(card);
        assertThat(jdbc.sql("SELECT cvv_key_version FROM debit_card WHERE id = :id").param("id", replacement)
                .query(Integer.class).single()).isEqualTo(2);
        mvc.perform(authorized(owner, replacement(card, proof, key()))).andExpect(status().isConflict());
        assertThat(audits(card, "DEBIT_CARD_REPLACED")).isEqualTo(1);
        assertThat(audits(replacement, "DEBIT_CARD_REPLACEMENT_ISSUED")).isEqualTo(1);
    }

    @Test
    void failedReplacementKeepsTheOldCardAndVerificationUsableForRetry() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        String key = key();
        UUID proof = replacementProof(owner, card, key);
        jdbc.sql("""
                ALTER TABLE audit_log ADD CONSTRAINT fixture_replacement_audit_failure
                CHECK (entity_id <> '%s' OR action <> 'DEBIT_CARD_REPLACED') NOT VALID
                """.formatted(card)).update();
        try {
            mvc.perform(authorized(owner, replacement(card, proof, key))).andExpect(status().is5xxServerError());
        } finally {
            jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT fixture_replacement_audit_failure").update();
        }
        mvc.perform(authorized(owner, get(PATH + "/" + card)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
        mvc.perform(authorized(owner, replacement(card, proof, key))).andExpect(status().isCreated());
    }

    @Test
    void expiresCardsWithoutDependingOnTheJobAndClosesCardsWithTheirAccounts() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = zeroBalanceAccount(owner);
        UUID expired = issue(owner, account);
        jdbc.sql("UPDATE debit_card SET expires_at = created_at + interval '1 microsecond' WHERE id = :id")
                .param("id", expired).update();
        mvc.perform(authorized(owner, post(PATH + "/" + expired + "/activate")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CARD_EXPIRED"));
        WakeFixture.dispatchDue(transactions, jdbc, java.time.Clock.systemUTC(),
                "DEBIT_CARD_EXPIRY", cardLifecycle::expireBatch);
        assertThat(audits(expired, "DEBIT_CARD_EXPIRY_RECORDED")).isEqualTo(1);

        UUID card = issue(owner, account);
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isOk());
        UUID pending = pendingIncrease(owner, card, "INTERNATIONAL_MONTHLY", "32");
        jdbc.sql("""
                UPDATE account SET status = 'CLOSURE_COOLING', closure_cooling_ends_at = created_at + interval '1 microsecond'
                WHERE id = :id
                """).param("id", account).update();
        WakeFixture.dispatchDue(transactions, jdbc, java.time.Clock.systemUTC(), "ACCOUNT_EXPIRY", accountExpiry::expireBatch);
        mvc.perform(authorized(owner, get(PATH + "/" + card)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CLOSED"));
        mvc.perform(authorized(branchManager, get(managerLimitsPath() + "/" + pending)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("INVALIDATED"));
        assertThat(audits(card, "DEBIT_CARD_ACCOUNT_CLOSED")).isEqualTo(1);
    }

    @Test
    void accountBranchChangeMovesManagerScopeAndPreservesTheCardAssociation() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = zeroBalanceAccount(owner);
        UUID card = issue(owner, account);
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isOk());
        UUID pending = pendingIncrease(owner, card, "DOMESTIC_MONTHLY", "65");
        var newManager = actor(UserRole.MANAGER);
        UUID destination = createBranchFor(newManager);
        assertThat(relocate(account, branch, destination))
                .isInstanceOf(com.apexbank.modules.account.application.branchtransfer.RelocateAccount.Relocated.class);

        mvc.perform(authorized(branchManager, get(managerLimitsPath() + "/" + pending))).andExpect(status().isNotFound());
        mvc.perform(authorized(newManager, get("/api/v1/manager/branches/" + destination
                + "/debit-card-limit-requests/" + pending)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.branchId").value(destination.toString()))
                .andExpect(jsonPath("$.submittedBranchId").value(branch.toString()));
        mvc.perform(authorized(owner, get(PATH + "/" + card)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accountId").value(account.toString()));
    }

    @Test
    void enforcesLifecycleAndEligibilityBeforeServicing() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = account(owner, AccountType.SAVINGS);
        UUID card = issue(owner, account);
        assertThat(service(owner, card, "block", Map.of("reason", "CUSTOMER_REQUEST"), 409).get("code").asString())
                .isEqualTo("CARD_NOT_ACTIVE");
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isOk());
        assertThat(service(owner, card, "unblock", Map.of(), 409).get("code").asString()).isEqualTo("CARD_NOT_BLOCKED");
        jdbc.sql("UPDATE account SET status = 'SUSPENDED', suspended_until = now() + interval '1 day' WHERE id = :id")
                .param("id", account).update();
        assertThat(service(owner, card, "controls", Map.of("onlineEnabled", true), 409).get("code").asString())
                .isEqualTo("CARD_NOT_ELIGIBLE");
        completeServicing(owner, card, "block", Map.of("reason", "CUSTOMER_REQUEST"));
        assertThat(service(owner, card, "unblock", Map.of(), 409).get("code").asString()).isEqualTo("CARD_NOT_ELIGIBLE");

        for (String state : List.of("EXPIRED", "REPLACED", "CLOSED", "PERMANENTLY_UNUSABLE")) {
            var historicalOwner = actor(UserRole.CUSTOMER);
            UUID historical = activeCard(historicalOwner);
            jdbc.sql("UPDATE debit_card SET status = :state WHERE id = :id").param("state", state).param("id", historical).update();
            String expected = state.equals("EXPIRED") ? "CARD_EXPIRED" : "CARD_PERMANENTLY_UNUSABLE";
            assertThat(service(historicalOwner, historical, "block", Map.of("reason", "CUSTOMER_REQUEST"), 409)
                    .get("code").asString()).isEqualTo(expected);
            assertThat(service(historicalOwner, historical, "unblock", Map.of(), 409).get("code").asString()).isEqualTo(expected);
            assertThat(service(historicalOwner, historical, "controls", Map.of("onlineEnabled", false), 409)
                    .get("code").asString()).isEqualTo(expected);
        }
    }

    @Test
    void rechecksAccountEligibilityAndWallClockExpiryWhenConsumingUnblockProof() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = account(owner, AccountType.SAVINGS);
        UUID card = issue(owner, account);
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isOk());
        completeServicing(owner, card, "block", Map.of("reason", "CUSTOMER_REQUEST"));
        UUID proof = verifiedServicing(owner, card, "unblock", Map.of());

        jdbc.sql("UPDATE account SET status = 'SUSPENDED', suspended_until = now() + interval '1 day' WHERE id = :id")
                .param("id", account).update();
        var request = Map.of("verificationChallengeId", proof);
        assertThat(service(owner, card, "unblock", request, 409).get("code").asString()).isEqualTo("CARD_NOT_ELIGIBLE");
        jdbc.sql("""
                UPDATE debit_card SET activated_at = created_at, expires_at = created_at + interval '1 microsecond'
                 WHERE id = :id
                """).param("id", card).update();
        assertThat(service(owner, card, "unblock", request, 409).get("code").asString()).isEqualTo("CARD_EXPIRED");
        assertThat(audits(card, "DEBIT_CARD_UNBLOCKED")).isZero();
    }

    @Test
    void bindsOtpToCardOperationReasonAndRevisionAndRejectsInvalidOrExpiredProof() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        jdbc.sql("UPDATE bank_configuration SET debit_card_policy = jsonb_set(debit_card_policy,'{currentEligible}','true')")
                .update();
        UUID second = issue(owner, account(owner, AccountType.CURRENT));
        mvc.perform(authorized(owner, post(PATH + "/" + second + "/activate"))).andExpect(status().isOk());
        var block = Map.of("reason", "CUSTOMER_REQUEST");
        UUID challenge = servicingChallenge(owner, card, "block", block);
        String otp = code(owner);
        verifyServicing(owner, second, "block", challenge, otp, 403);
        verifyServicing(owner, card, "controls", challenge, otp, 403);
        verifyServicing(owner, card, "block", challenge, otp.equals("111111") ? "222222" : "111111", 400);
        service(owner, card, "block", Map.of("reason", "CUSTOMER_REQUEST", "verificationChallengeId", challenge), 403);
        verifyServicing(owner, card, "block", challenge, otp, 200);
        service(owner, card, "block", Map.of("reason", "SUSPECTED_FRAUD", "verificationChallengeId", challenge), 403);
        jdbc.sql("UPDATE otp_challenge SET expires_at = verified_at + interval '1 microsecond' WHERE challenge_reference = :id")
                .param("id", challenge).update();
        service(owner, card, "block", Map.of("reason", "CUSTOMER_REQUEST", "verificationChallengeId", challenge), 403);

        UUID previous = verifiedServicing(owner, card, "block", block);
        service(owner, card, "block", Map.of("reason", "CUSTOMER_REQUEST", "verificationChallengeId", previous), 200);
        completeServicing(owner, card, "unblock", Map.of());
        service(owner, card, "block", Map.of("reason", "CUSTOMER_REQUEST", "verificationChallengeId", previous), 403);
        assertThat(audits(card, "DEBIT_CARD_BLOCKED")).isEqualTo(1);
    }

    @Test
    void concurrentAndRepeatedBlockAndUnblockHaveOneAuditEach() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        String reason = "CUSTOMER_REQUEST";
        UUID block = verifiedServicing(owner, card, "block", Map.of("reason", reason));
        var blockFields = Map.of("reason", reason, "verificationChallengeId", block);
        assertThat(raceServicing(owner, card, "block", blockFields, "block", blockFields)).containsExactly(200, 200);
        service(owner, card, "block", Map.of("reason", "SUSPECTED_FRAUD"), 200);
        assertThat(audits(card, "DEBIT_CARD_BLOCKED")).isEqualTo(1);
        UUID unblock = verifiedServicing(owner, card, "unblock", Map.of());
        var unblockFields = Map.of("verificationChallengeId", unblock);
        assertThat(raceServicing(owner, card, "unblock", unblockFields, "unblock", unblockFields))
                .containsExactlyInAnyOrder(200, 409);
        service(owner, card, "unblock", Map.of(), 409);
        assertThat(audits(card, "DEBIT_CARD_UNBLOCKED")).isEqualTo(1);
    }

    @Test
    void validatesPartialControlsAndOnlyPromptsForAnActualEnable() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        service(owner, card, "controls", Map.of(), 400);
        service(owner, card, "controls", Map.of("onlineEnabled", "true"), 400);
        service(owner, card, "controls", Map.of("domesticMonthlyLimit", 100), 400);
        for (String invalid : List.of("{\"onlineEnabled\":null}", "{\"onlineEnabled\":true,\"onlineEnabled\":false}", "[]")) {
            mvc.perform(authorized(owner, patch(PATH + "/" + card + "/controls").contentType(MediaType.APPLICATION_JSON)
                    .content(invalid))).andExpect(status().isBadRequest());
        }
        var first = completeServicing(owner, card, "controls", Map.of("onlineEnabled", true));
        assertThat(first.get("onlineEnabled").asBoolean()).isTrue();
        assertThat(first.get("internationalEnabled").asBoolean()).isFalse();
        var next = completeServicing(owner, card, "controls", Map.of("internationalEnabled", true));
        assertThat(next.get("onlineEnabled").asBoolean()).isTrue();
        assertThat(next.get("internationalEnabled").asBoolean()).isTrue();
        var disabled = service(owner, card, "controls", Map.of("onlineEnabled", false, "internationalEnabled", true), 200);
        assertThat(disabled.get("onlineEnabled").asBoolean()).isFalse();
        assertThat(disabled.get("internationalEnabled").asBoolean()).isTrue();
        service(owner, card, "controls", Map.of("onlineEnabled", false), 200);
        assertThat(audits(card, "DEBIT_CARD_CONTROLS_UPDATED")).isEqualTo(3);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_log WHERE entity_id = :id AND action = 'DEBIT_CARD_CONTROLS_UPDATED'
                  AND old_state->>'onlineEnabled' IS NOT NULL AND new_state->>'internationalEnabled' IS NOT NULL
                """).param("id", card.toString()).query(Long.class).single()).isEqualTo(3);
        completeServicing(owner, card, "block", Map.of("reason", "CUSTOMER_REQUEST"));
        assertThat(service(owner, card, "controls", Map.of("internationalEnabled", false), 409).get("code").asString())
                .isEqualTo("CARD_BLOCKED");
    }

    @Test
    void concurrentPartialControlsMergeAndRaceWithBlockWithoutRestoringOldFlags() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        completeServicing(owner, card, "controls", Map.of("onlineEnabled", true, "internationalEnabled", true));
        assertThat(raceServicing(owner, card, "controls", Map.of("onlineEnabled", false),
                "controls", Map.of("internationalEnabled", false))).containsExactly(200, 200);
        var view = cards.get(owner, card);
        assertThat(view.onlineEnabled()).isFalse();
        assertThat(view.internationalEnabled()).isFalse();

        UUID controls = verifiedServicing(owner, card, "controls", Map.of("onlineEnabled", true));
        UUID block = verifiedServicing(owner, card, "block", Map.of("reason", "CUSTOMER_REQUEST"));
        var outcomes = raceServicing(owner, card, "controls", Map.of("onlineEnabled", true, "verificationChallengeId", controls),
                "block", Map.of("reason", "CUSTOMER_REQUEST", "verificationChallengeId", block));
        assertThat(outcomes).contains(200);
        assertThat(outcomes.stream().filter(result -> result == 200)).hasSize(1);
        var result = cards.get(owner, card);
        assertThat(result.status().equals("BLOCKED") ^ result.onlineEnabled()).isTrue();
        assertThat(result.internationalEnabled()).isFalse();
    }

    @Test
    void rollsBackStateAndAuditAndLeavesTheVerifiedChallengeRetryable() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID card = activeCard(owner);
        UUID proof = verifiedServicing(owner, card, "block", Map.of("reason", "CUSTOMER_REQUEST"));
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            var applied = servicing.block(owner, card, BlockReason.CUSTOMER_REQUEST, proof, "192.0.2.10");
            assertThat(applied).isInstanceOf(DebitCardServicing.Applied.class);
            assertThat(audits(card, "DEBIT_CARD_BLOCKED")).isEqualTo(1);
            tx.setRollbackOnly();
        });
        assertThat(cards.get(owner, card).status()).isEqualTo("ACTIVE");
        assertThat(audits(card, "DEBIT_CARD_BLOCKED")).isZero();
        assertThat(service(owner, card, "block", Map.of("reason", "CUSTOMER_REQUEST", "verificationChallengeId", proof), 200)
                .get("status").asString()).isEqualTo("BLOCKED");
    }

    private JsonNode completeServicing(Actor owner, UUID card, String operation, Map<String, ?> values) throws Exception {
        UUID proof = verifiedServicing(owner, card, operation, values);
        Map<String, Object> submitted = new java.util.HashMap<>(values);
        submitted.put("verificationChallengeId", proof);
        return service(owner, card, operation, submitted, 200);
    }

    private UUID verifiedServicing(Actor owner, UUID card, String operation, Map<String, ?> values) throws Exception {
        UUID challenge = servicingChallenge(owner, card, operation, values);
        verifyServicing(owner, card, operation, challenge, code(owner), 200);
        return challenge;
    }

    private UUID servicingChallenge(Actor owner, UUID card, String operation, Map<String, ?> values) throws Exception {
        return UUID.fromString(service(owner, card, operation, values, 202).get("challengeId").asString());
    }

    private JsonNode service(Actor owner, UUID card, String operation, Map<String, ?> values, int expected) throws Exception {
        return body(mvc.perform(authorized(owner, servicingRequest(card, operation, values)))
                .andExpect(status().is(expected)).andReturn());
    }

    private void verifyServicing(Actor owner, UUID card, String operation, UUID challenge, String otpCode, int expected)
            throws Exception {
        mvc.perform(authorized(owner, jsonPost(verificationPath(card, operation, challenge), Map.of("code", otpCode))))
                .andExpect(status().is(expected));
    }

    private static String verificationPath(UUID card, String operation, UUID challenge) {
        return PATH + "/" + card + "/servicing-challenges/" + operation + "/" + challenge + "/verify";
    }

    private MockHttpServletRequestBuilder servicingRequest(UUID card, String operation, Map<String, ?> values) {
        String path = PATH + "/" + card + "/" + operation;
        if ("controls".equals(operation)) {
            return patch(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(values));
        }
        return jsonPost(path, values);
    }

    private List<Integer> raceServicing(Actor owner, UUID card, String leftAction, Map<String, ?> left,
                                        String rightAction, Map<String, ?> right) throws Exception {
        return race(authorized(owner, servicingRequest(card, leftAction, left)),
                authorized(owner, servicingRequest(card, rightAction, right))).stream()
                .map(result -> result.getResponse().getStatus()).toList();
    }

    private void pinPolicy(String field, int value) {
        jdbc.sql("""
                UPDATE bank_configuration SET debit_card_policy = jsonb_set(debit_card_policy,
                    ARRAY[:field], to_jsonb(CAST(:value AS integer))) WHERE id = 1
                """).param("field", field).param("value", value).update();
    }

    private String pinHash(UUID card) {
        return jdbc.sql("SELECT pin_hash FROM debit_card WHERE id = :id").param("id", card)
                .query((row, index) -> java.util.Optional.ofNullable(row.getString(1))).single().orElse(null);
    }

    private UUID activeCard(Actor owner) throws Exception {
        return activeCard(owner, AccountType.SAVINGS);
    }

    private UUID secondActiveCard(Actor owner) throws Exception {
        jdbc.sql("UPDATE bank_configuration SET debit_card_policy = jsonb_set(debit_card_policy,'{currentEligible}','true')")
                .update();
        return activeCard(owner, AccountType.CURRENT);
    }

    private UUID activeCard(Actor owner, AccountType accountType) throws Exception {
        UUID card = issue(owner, account(owner, accountType));
        mvc.perform(authorized(owner, post(PATH + "/" + card + "/activate"))).andExpect(status().isOk());
        return card;
    }

    private void setPin(Actor owner, UUID card, String pin) throws Exception {
        UUID proof = pinChallenge(owner, card, Map.of("newPin", pin));
        verifyPinChallenge(owner, card, proof, code(owner), 200);
        submitPin(owner, card, Map.of("newPin", pin, "verificationChallengeId", proof), 200);
    }

    private UUID pinChallenge(Actor owner, UUID card, Map<String, ?> fields) throws Exception {
        return UUID.fromString(body(submitPin(owner, card, fields, 202)).get("challengeId").asString());
    }

    private MvcResult submitPin(Actor owner, UUID card, Map<String, ?> fields, int expected) throws Exception {
        return mvc.perform(authorized(owner, pinRequest(card, fields))).andExpect(status().is(expected)).andReturn();
    }

    private MockHttpServletRequestBuilder pinRequest(UUID card, Map<String, ?> fields) {
        return put(PATH + "/" + card + "/pin").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(fields));
    }

    private void verifyPinChallenge(Actor owner, UUID card, UUID proof, String otp, int expected) throws Exception {
        mvc.perform(authorized(owner, jsonPost(PATH + "/" + card + "/pin-challenges/" + proof + "/verify", Map.of("code", otp))))
                .andExpect(status().is(expected));
    }

    private static String counterKey(UUID card) {
        return "apexbank:debit-card:pin-attempts:v1:" + card;
    }

    private String managerLimitsPath() {
        return "/api/v1/manager/branches/" + branch + "/debit-card-limit-requests";
    }

    private MockHttpServletRequestBuilder managerApprove(UUID request, String amount, String key) {
        return jsonPost(managerLimitsPath() + "/" + request + "/decision",
                Map.of("decision", "APPROVE", "approvedLimit", new BigDecimal(amount))).header("Idempotency-Key", key);
    }

    private MockHttpServletRequestBuilder limitRequest(UUID card, String type, String amount, UUID proof, String key) {
        var body = new java.util.HashMap<String, Object>(Map.of("limitType", type, "requestedLimit", new BigDecimal(amount)));
        if (proof != null) {
            body.put("verificationChallengeId", proof);
        }
        return jsonPost(PATH + "/" + card + "/limit-requests", body).header("Idempotency-Key", key);
    }

    private UUID limitProof(Actor owner, UUID card, String type, String amount, String key) throws Exception {
        var result = mvc.perform(authorized(owner, limitRequest(card, type, amount, null, key)))
                .andExpect(status().isAccepted()).andReturn();
        UUID proof = UUID.fromString(body(result).get("challengeId").asString());
        mvc.perform(authorized(owner, jsonPost(PATH + "/" + card + "/servicing-challenges/limit-change/" + proof + "/verify",
                Map.of("code", code(owner))))).andExpect(status().isOk());
        return proof;
    }

    private UUID pendingIncrease(Actor owner, UUID card, String type, String amount) throws Exception {
        String key = key();
        UUID proof = limitProof(owner, card, type, amount, key);
        return UUID.fromString(body(mvc.perform(authorized(owner, limitRequest(card, type, amount, proof, key)))
                .andExpect(status().isCreated()).andReturn()).at("/request/requestId").asString());
    }

    private MockHttpServletRequestBuilder replacement(UUID card, UUID proof, String key) {
        return jsonPost(PATH + "/" + card + "/replacement",
                proof == null ? Map.of() : Map.of("verificationChallengeId", proof)).header("Idempotency-Key", key);
    }

    private MockHttpServletRequestBuilder purchase(UUID card, String amount, String merchant, boolean international,
                                                    boolean online, String pin, UUID proof, String key) {
        var body = new java.util.HashMap<String, Object>(Map.of("amount", new BigDecimal(amount), "merchantName", merchant,
                "merchantCategory", "GENERAL", "isInternational", international, "onlinePurchase", online, "pin", pin));
        if (proof != null) {
            body.put("verificationChallengeId", proof);
        }
        return jsonPost(PATH + "/" + card + "/purchases", body).header("Idempotency-Key", key);
    }

    private void setPurchasePolicy(boolean otp, String rate) {
        jdbc.sql("""
                UPDATE bank_configuration SET debit_card_policy = debit_card_policy || jsonb_build_object(
                    'requirePurchaseOtp', CAST(:otp AS boolean), 'internationalPurchaseFeeRate', CAST(:rate AS numeric))
                WHERE id = 1
                """).param("otp", otp).param("rate", new BigDecimal(rate)).update();
    }

    private BigDecimal branchDeposits() {
        return jdbc.sql("SELECT customer_deposit_position FROM branch_financial_position WHERE branch_id = :id")
                .param("id", branch).query(BigDecimal.class).single();
    }

    private BigDecimal ledgerBalance(String code) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = :code")
                .param("code", code).query(BigDecimal.class).single();
    }

    private BigDecimal accountBalance(UUID account) {
        return jdbc.sql("SELECT balance FROM account WHERE id = :id").param("id", account).query(BigDecimal.class).single();
    }

    private long totalPurchases(UUID card) {
        return jdbc.sql("SELECT count(*) FROM financial_transaction WHERE debit_card_id = :id")
                .param("id", card).query(Long.class).single();
    }

    private UUID replacementProof(Actor owner, UUID card, String key) throws Exception {
        var result = mvc.perform(authorized(owner, replacement(card, null, key))).andExpect(status().isAccepted()).andReturn();
        UUID proof = UUID.fromString(body(result).get("challengeId").asString());
        mvc.perform(authorized(owner, jsonPost(verificationPath(card, "replacement", proof), Map.of("code", code(owner)))))
                .andExpect(status().isOk());
        return proof;
    }

    private MvcResult perform(MockHttpServletRequestBuilder request, CountDownLatch start) throws Exception {
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("The request race did not start");
        }
        return mvc.perform(request).andReturn();
    }

    private List<MvcResult> race(MockHttpServletRequestBuilder left, MockHttpServletRequestBuilder right) throws Exception {
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> perform(left, start));
            var second = executor.submit(() -> perform(right, start));
            start.countDown();
            return List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
        }
    }

    private long audits(UUID id, String action) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :id AND action = :action")
                .param("id", id.toString()).param("action", action).query(Long.class).single();
    }

    private UUID issue(Actor actor, UUID account) throws Exception {
        return cardId(body(mvc.perform(authorized(actor, issuance(account, key()))).andExpect(status().isCreated()).andReturn()));
    }

    private MockHttpServletRequestBuilder authorized(Actor actor, MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issueAccessToken(actor.userId(),
                UserRole.valueOf(actor.role())).tokenValue());
    }

    private MockHttpServletRequestBuilder issuance(UUID account, String key) {
        return jsonPost(PATH, Map.of("accountId", account)).header("Idempotency-Key", key);
    }

    private MockHttpServletRequestBuilder jsonPost(String path, Map<String, ?> fields) {
        return post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(fields));
    }

    private JsonNode body(MvcResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private static UUID cardId(JsonNode card) {
        return UUID.fromString(card.get("cardId").asString());
    }

    private String code(Actor actor) {
        var destination = jdbc.sql("SELECT email FROM customer WHERE user_account_id = :id").param("id", actor.userId())
                .query(String.class).single();
        await().atMost(java.time.Duration.ofSeconds(5)).until(() -> codes.containsKey(destination));
        return codes.remove(destination);
    }

    private static String secret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RedisInfrastructure {
        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> debitCardRedis() {
            return new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);
        }
    }
}
