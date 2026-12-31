package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.cleanup.AuthenticationDataCleanup;
import com.apexbank.modules.auth.application.recovery.delivery.RecoveredLoginIdDelivery;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.shared.email.EmailDeliveryException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class EmployeeRecoveryHttpIntegrationTest extends LoginCompletionFixture {
    private static final String EMPLOYEE = "/api/v1/auth/employee";
    private static final String NEW_PASSWORD = "  Synthetic recovery credential 🚀  ";
    private static final String RECOVERY_SUBJECT = "Recover your Apex Bank User ID";

    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private RecoveredLoginIdDelivery recoveredIds;
    @Autowired private AuthenticationDataCleanup cleanup;
    @MockitoSpyBean private AuditRecorder auditRecorder;

    @DynamicPropertySource
    static void activateRecovery(DynamicPropertyRegistry properties) {
        EmployeeLoginHttpIntegrationTest.activateEmployeeHttp(properties);
        properties.add("apexbank.auth.employee-recovery.http-enabled", () -> true);
        properties.add("apexbank.auth.employee-recovery.worker-enabled", () -> false);
    }

    @Test
    void bothEmployeeRolesAndDecoysReturnTheSamePublicShape() throws Exception {
        var admin = create(UserRole.ADMIN);
        var manager = create(UserRole.MANAGER);
        var customer = create(UserRole.CUSTOMER);
        startRecovery("/forgot-user-id", "email", admin.email().toUpperCase(Locale.ROOT));
        startRecovery("/forgot-password", "loginId", manager.loginId());
        String code = deliveredCode();
        for (var decoy : List.of(startRecovery("/forgot-user-id", "email", customer.email()),
                startRecovery("/forgot-password", "loginId", customer.loginId()),
                startRecovery("/forgot-user-id", "email", "missing@example.test"))) {
            invalid(proof(reference(decoy), code));
            assertThat(stored(decoy).isSynthetic()).isTrue();
        }
        verify(email).send(eq(admin.email()), anyString(), anyString());
        verify(email).send(eq(manager.email()), anyString(), anyString());
        verifyNoMoreInteractions(email);
    }

    @Test
    void resendPreservesEmployeeCooldownAndExpiryForGenuineStaleAndSyntheticChallenges() throws Exception {
        var manager = create(UserRole.MANAGER);
        var changed = create(UserRole.MANAGER);
        var stale = startRecovery("/forgot-password", "loginId", changed.loginId());
        String staleCode = deliveredCode();
        var real = startRecovery("/forgot-password", "loginId", manager.loginId());
        var synthetic = startRecovery("/forgot-password", "loginId", "unknown");
        var originalStale = stored(stale);
        var originalAvailability = clock.instant().plusSeconds(60);
        var challenges = List.of(real, stale, synthetic);
        jdbc.sql("UPDATE employee SET email = :email WHERE user_account_id = :id")
                .param("email", UUID.randomUUID() + "@example.test").param("id", changed.id()).update();

        clock.advance(20);
        assertEquivalentRecoveryResends(challenges, "REUSED", originalAvailability);
        assertThat(stored(stale).isRecoverySuppressed()).isTrue();
        assertThat(stored(stale).getCodeHash()).isEqualTo(originalStale.getCodeHash());
        invalid(proof(reference(stale), staleCode));

        // Recovery uses the protected employee policy even when the customer policy changes.
        jdbc.sql("UPDATE bank_configuration SET otp_length = 5, otp_resend_cooldown_seconds = 45").update();
        clock.advance(40);
        assertEquivalentRecoveryResends(challenges, "REQUESTED", clock.instant().plusSeconds(60));
        assertThat(stored(stale).getCodeHash()).isNotEqualTo(originalStale.getCodeHash());
        clock.advance(61);
        assertEquivalentRecoveryResends(challenges, "REQUESTED", clock.instant().plusSeconds(60));

        var retained = stored(stale);
        assertThat(retained.isRecoverySuppressed()).isTrue();
        assertThat(retained.getAttemptCount()).isOne();
        assertThat(retained.getContextPayload()).isEqualTo(originalStale.getContextPayload());
        assertThat(retained.getTargetEmail()).isEqualTo(originalStale.getTargetEmail());
        assertThat(stored(real).getAttemptCount()).isZero();
        noSession(proof(reference(real), deliveredCode()));
        verify(email, times(3)).send(eq(manager.email()), anyString(), anyString());
        verify(email).send(eq(changed.email()), anyString(), anyString());
        verifyNoMoreInteractions(email);
    }

    @Test
    void protectsNormalizedMissesAndRejectsCrossOriginBeforeDelivery() throws Exception {
        mvc.perform(request("/forgot-user-id").header(HttpHeaders.ORIGIN, "https://foreign.example.test")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"email":"origin@example.test"}
                                """))
                .andExpect(status().isForbidden()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        String address = UUID.randomUUID() + "@example.test";
        for (int i = 0; i < 3; i++) {
            startRecovery("/forgot-user-id", "email", address);
        }
        mvc.perform(request("/forgot-user-id").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", " " + address.toUpperCase(Locale.ROOT)))))
                .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
        verifyNoMoreInteractions(email);
    }

    @Test
    void passwordResetRequiresEmployeeProofAndFreshLoginAndInvalidatesPreviousRefresh() throws Exception {
        var admin = create(UserRole.ADMIN);
        var signedIn = start(admin);
        var session = complete(signedIn);
        var challenge = startRecovery("/forgot-password", "loginId", admin.loginId());
        String code = deliveredCode();

        invalid(proof(signedIn.reference().toString(), signedIn.code()));
        invalid(proof(reference(challenge), wrongCode(code)));
        assertThat(stored(challenge).getAttemptCount()).isOne();
        noSession(proof(reference(challenge), code));
        noSession(reset(challenge));
        invalid(reset(challenge));

        mvc.perform(request("/refresh").header("X-ApexBank-Session", "1")
                        .header(HttpHeaders.COOKIE, "apexbank_refresh_token=" + session.refreshToken()))
                .andExpect(status().isUnauthorized()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + session.accessToken()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("ADMIN"));
        mvc.perform(jsonRequest("/login", Map.of("loginId", admin.loginId(), "password", PASSWORD)))
                .andExpect(status().isUnauthorized());
        var login = mvc.perform(jsonRequest("/login", Map.of("loginId", admin.loginId(), "password", NEW_PASSWORD)))
                .andExpect(status().isOk()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE)).andReturn();
        String loginReference = json.readTree(login.getResponse().getContentAsByteArray()).path("challengeId").stringValue();
        mvc.perform(jsonRequest("/verify-second-factor", Map.of("challengeId", loginReference, "code", deliveredCode())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value("ADMIN"));
    }

    @Test
    void resetSharesTheGlobalRecoveryIdentityBudget() throws Exception {
        var employee = create(UserRole.MANAGER);
        var challenge = startRecovery("/forgot-password", "loginId", employee.loginId());
        String code = deliveredCode();
        invalid(reset(challenge));
        invalid(proof(reference(challenge), wrongCode(code)));
        noSession(proof(reference(challenge), code));
        noSession(reset(challenge));
        mvc.perform(reset(challenge)).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
    }

    @Test
    void verifiedUserIdCanOnlyBeDeliveredAfterCommitAndDeliveryRetriesAreBounded() throws Exception {
        var manager = create(UserRole.MANAGER);
        var challenge = startRecovery("/forgot-user-id", "email", manager.email());
        String code = deliveredCode();
        noSession(proof(reference(challenge), code));
        invalid(proof(reference(challenge), code));
        invalid(reset(challenge));
        verify(email).send(eq(manager.email()), eq("Apex Bank verification code"), anyString());
        verifyNoMoreInteractions(email);
        doAnswer(invocation -> {
            assertOutsideTransaction();
            throw new EmailDeliveryException(EmailDeliveryException.Acceptance.RETRYABLE_REFUSAL);
        }).when(email).send(manager.email(), RECOVERY_SUBJECT, manager.loginId());
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThat(recoveredIds.processBatch()).isOne();
            assertThat(recoveredIds.processBatch()).isZero();
            clock.advance(10);
        }
        assertThat(recoveredIds.processBatch()).isZero();
        verify(email, times(3)).send(manager.email(), RECOVERY_SUBJECT, manager.loginId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"LOCKED", "INACTIVE", "PENDING"})
    void ineligibleEmployeeRecordsUseDecoys(String state) throws Exception {
        var employee = create(UserRole.MANAGER);
        jdbc.sql("UPDATE user_account SET status = :status WHERE id = :id")
                .param("status", state.equals("LOCKED") ? state : "INACTIVE").param("id", employee.id()).update();
        if (state.equals("PENDING")) {
            jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE user_account_id = :id")
                    .param("id", employee.id()).update();
            jdbc.sql("""
                    INSERT INTO pending_employee_provisioning (id, employee_id, generation)
                    SELECT :pending, id, 1 FROM employee WHERE user_account_id = :owner
                    """).param("pending", UUID.randomUUID()).param("owner", employee.id()).update();
        }
        var challenge = startRecovery("/forgot-user-id", "email", employee.email());
        assertThat(stored(challenge).isSynthetic()).isTrue();
        assertRecoveryResend(challenge, "REUSED", Instant.parse(challenge.path("resendAvailableAt").asString()));
        invalid(proof(reference(challenge), "12345678"));
        verifyNoMoreInteractions(email);
    }

    @Test
    void staleEmailSuppressesResendAndDelayedDelivery() throws Exception {
        var manager = create(UserRole.MANAGER);
        var password = startRecovery("/forgot-password", "loginId", manager.loginId());
        String staleCode = deliveredCode();
        var synthetic = startRecovery("/forgot-password", "loginId", "unknown-" + UUID.randomUUID());
        clock.advance(15);
        var recovery = startRecovery("/forgot-user-id", "email", manager.email());
        noSession(proof(reference(recovery), deliveredCode()));
        jdbc.sql("UPDATE employee SET email = :email WHERE user_account_id = :id")
                .param("email", UUID.randomUUID() + "@example.test").param("id", manager.id()).update();
        clock.advance(45);
        assertEquivalentRecoveryResends(List.of(password, synthetic), "REQUESTED", clock.instant().plusSeconds(60));
        assertThat(stored(password).isRecoverySuppressed()).isTrue();
        invalid(proof(reference(password), staleCode));
        invalid(reset(password));
        assertThat(recoveredIds.processBatch()).isOne();
        verify(email, times(2)).send(eq(manager.email()), eq("Apex Bank verification code"), anyString());
        verifyNoMoreInteractions(email);
    }

    @Test
    void durableDeliverySendsOnlyTheLoginIdToTheVerifiedAddress() throws Exception {
        var admin = create(UserRole.ADMIN);
        var challenge = startRecovery("/forgot-user-id", "email", admin.email());
        noSession(proof(reference(challenge), deliveredCode()));
        doAnswer(invocation -> {
            assertOutsideTransaction();
            return null;
        }).when(email).send(admin.email(), RECOVERY_SUBJECT, admin.loginId());
        assertThat(recoveredIds.processBatch()).isOne();
        assertThat(recoveredIds.processBatch()).isZero();
        verify(email).send(admin.email(), RECOVERY_SUBJECT, admin.loginId());
    }

    @Test
    void roleMismatchAndChangedRevisionRejectOtherwiseValidProofs() throws Exception {
        var manager = create(UserRole.MANAGER);
        var mismatch = startRecovery("/forgot-user-id", "email", manager.email());
        jdbc.sql("""
                UPDATE otp_challenge SET context_payload = jsonb_set(context_payload, '{role}', '"ADMIN"')
                WHERE challenge_reference = :reference
                """).param("reference", UUID.fromString(reference(mismatch))).update();
        invalid(proof(reference(mismatch), deliveredCode()));

        var reset = startRecovery("/forgot-password", "loginId", manager.loginId());
        noSession(proof(reference(reset), deliveredCode()));
        jdbc.sql("UPDATE user_account SET auth_revision = auth_revision + 1 WHERE id = :id")
                .param("id", manager.id()).update();
        invalid(reset(reset));
        assertThat(stored(reset).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
    }

    @Test
    void exactManagerDeadlineBlocksIssueResendVerifyResetAndQueuedEmail() throws Exception {
        Instant deadline = clock.instant().plusSeconds(45);
        var manager = create(UserRole.MANAGER);
        var queued = create(UserRole.MANAGER);
        schedule(manager, deadline);
        schedule(queued, deadline);
        var pending = startRecovery("/forgot-user-id", "email", manager.email());
        String pendingCode = deliveredCode();
        var password = startRecovery("/forgot-password", "loginId", manager.loginId());
        noSession(proof(reference(password), deliveredCode()));
        var recovered = startRecovery("/forgot-user-id", "email", queued.email());
        noSession(proof(reference(recovered), deliveredCode()));

        clock.set(deadline);
        assertRecoveryResend(pending, "REUSED", Instant.parse(pending.path("resendAvailableAt").asString()));
        invalid(proof(reference(pending), pendingCode));
        invalid(reset(password));
        assertThat(stored(startRecovery("/forgot-user-id", "email", manager.email())).isSynthetic()).isTrue();
        assertThat(recoveredIds.processBatch()).isOne();
        verify(email, never()).send(anyString(), eq(RECOVERY_SUBJECT), anyString());
        verify(email, times(3)).send(anyString(), eq("Apex Bank verification code"), anyString());
    }

    @Test
    void exactOtpAndProofExpiryRejectAndCleanupDeletesExpiredEmployeeRecoveryState() throws Exception {
        var manager = create(UserRole.MANAGER);
        var admin = create(UserRole.ADMIN);
        var password = startRecovery("/forgot-password", "loginId", manager.loginId());
        String code = deliveredCode();
        var recovered = startRecovery("/forgot-user-id", "email", admin.email());
        noSession(proof(reference(recovered), deliveredCode()));
        var expiredProof = startRecovery("/forgot-password", "loginId", admin.loginId());
        noSession(proof(reference(expiredProof), deliveredCode()));
        clock.set(stored(expiredProof).getExpiresAt());
        invalid(reset(expiredProof));
        clock.set(stored(password).getExpiresAt());
        invalid(proof(reference(password), code));
        invalid(resendRequest(password));
        UUID intent = stored(recovered).getId();
        assertThat(recoveredIds.processBatch()).isZero();
        cleanup.runBatch(100);
        for (var challenge : List.of(password, recovered, expiredProof)) {
            assertThat(challenges.findByChallengeReference(UUID.fromString(reference(challenge)))).isEmpty();
        }
        assertThat(jdbc.sql("SELECT count(*) FROM recovered_login_id_delivery WHERE challenge_id = :id")
                .param("id", intent).query(Long.class).single()).isZero();
    }

    @Test
    void unavailableRedisBlocksRealAndDecoyRecoveryBeforeStateChanges() throws Exception {
        var employee = create(UserRole.MANAGER);
        var real = startRecovery("/forgot-password", "loginId", employee.loginId());
        String code = deliveredCode();
        var decoy = startRecovery("/forgot-password", "loginId", "redis-decoy");
        long before = jdbc.sql("SELECT count(*) FROM otp_challenge").query(Long.class).single();
        try {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "20000", "ALL")
                    .getExitCode()).isZero();
            for (var attempt : List.of(
                    jsonRequest("/forgot-user-id", Map.of("email", employee.email())),
                    jsonRequest("/forgot-user-id", Map.of("email", "missing-redis@example.test")),
                    resendRequest(decoy), proof(reference(real), code), reset(real))) {
                mvc.perform(attempt).andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.code").value("OTP_RATE_LIMIT_UNAVAILABLE"))
                        .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
            }
        } finally {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        assertThat(jdbc.sql("SELECT count(*) FROM otp_challenge").query(Long.class).single()).isEqualTo(before);
        assertThat(stored(real).getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(stored(real).getAttemptCount()).isZero();
        verify(email).send(eq(employee.email()), eq("Apex Bank verification code"), anyString());
        verifyNoMoreInteractions(email);
    }

    @Test
    void rejectsInvalidFramingInputAndUnsupportedMethods() throws Exception {
        mvc.perform(get(EMPLOYEE + "/forgot-password")).andExpect(status().isUnauthorized());
        mvc.perform(jsonRequest("/forgot-user-id", Map.of("email", "bad", "role", "ADMIN")))
                .andExpect(status().isBadRequest());
        mvc.perform(jsonRequest("/forgot-password", Map.of("loginId", "test"))
                        .header(HttpHeaders.CONTENT_LENGTH, "12").header(HttpHeaders.TRANSFER_ENCODING, "chunked"))
                .andExpect(status().isBadRequest());
        var decoy = startRecovery("/forgot-password", "loginId", "framing-decoy");
        mvc.perform(resendRequest(decoy).content("unexpected")).andExpect(status().isBadRequest());
        mvc.perform(jsonRequest("/reset-password", Map.of("challengeId", reference(decoy), "newPassword", "too short")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PASSWORD_POLICY_VIOLATION"));
        verifyNoMoreInteractions(email);
    }

    private void schedule(Fixture manager, Instant deadline) {
        jdbc.sql("""
                UPDATE employee SET status = 'DEACTIVATION_SCHEDULED', deactivation_scheduled_at = :deadline
                WHERE user_account_id = :owner
                """).param("deadline", deadline.atOffset(ZoneOffset.UTC)).param("owner", manager.id()).update();
    }

    @Test
    void verificationAndResetEachHaveOneConcurrentWinner() throws Exception {
        var manager = create(UserRole.MANAGER);
        var challenge = startRecovery("/forgot-password", "loginId", manager.loginId());
        String code = deliveredCode();
        race(proof(reference(challenge), code), proof(reference(challenge), code));
        race(reset(challenge), reset(challenge));
        assertThat(audit("EMPLOYEE_PASSWORD_RESET", manager.id())).isOne();
        assertThat(stored(challenge).getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
    }

    @Test
    void resetAuditFailureRollsBackPasswordRevisionAndProof() throws Exception {
        var employee = create(UserRole.MANAGER);
        var challenge = startRecovery("/forgot-password", "loginId", employee.loginId());
        noSession(proof(reference(challenge), deliveredCode()));
        long revision = accounts.findById(employee.id()).orElseThrow().getAuthRevision();
        AuditRecorder auditTarget = AopTestUtils.getUltimateTargetObject(auditRecorder);
        doThrow(new DataAccessResourceFailureException("synthetic audit outage"))
                .when(auditTarget).recordActorOutcome(eq(employee.id()), eq("MANAGER"), isNull(),
                        eq("EMPLOYEE_PASSWORD_RESET"), eq("USER_ACCOUNT"), eq(employee.id().toString()), org.mockito.ArgumentMatchers.any());
        mvc.perform(reset(challenge)).andExpect(status().isServiceUnavailable());
        var unchanged = accounts.findById(employee.id()).orElseThrow();
        assertThat(unchanged.getAuthRevision()).isEqualTo(revision);
        assertThat(encoder.matches(PASSWORD, unchanged.getPasswordHash())).isTrue();
        assertThat(stored(challenge).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
    }

    private void race(MockHttpServletRequestBuilder first, MockHttpServletRequestBuilder second) throws Exception {
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var begin = new CountDownLatch(1);
            var one = workers.submit(() -> { await(begin); return mvc.perform(first).andReturn().getResponse().getStatus(); });
            var two = workers.submit(() -> { await(begin); return mvc.perform(second).andReturn().getResponse().getStatus(); });
            begin.countDown();
            assertThat(List.of(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(204, 400);
        }
    }

    private OtpChallenge stored(JsonNode challenge) {
        return challenges.findByChallengeReference(UUID.fromString(reference(challenge))).orElseThrow();
    }

    private void invalid(MockHttpServletRequestBuilder request) throws Exception {
        mvc.perform(request).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    private void noSession(MockHttpServletRequestBuilder request) throws Exception {
        mvc.perform(request).andExpect(status().isNoContent()).andExpect(content().string(""))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    private MockHttpServletRequestBuilder proof(String reference, String code) {
        return jsonRequest("/recovery/verify", Map.of("challengeId", reference, "code", code));
    }

    private MockHttpServletRequestBuilder reset(JsonNode challenge) {
        return jsonRequest("/reset-password", Map.of("challengeId", reference(challenge), "newPassword", NEW_PASSWORD));
    }

    private MockHttpServletRequestBuilder jsonRequest(String route, Map<String, String> payload) {
        return request(route).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(payload));
    }

    private static String reference(JsonNode challenge) {
        return challenge.path("challengeId").stringValue();
    }

    private JsonNode startRecovery(String route, String field, String value) throws Exception {
        return neutral(request(route).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(field, value))));
    }

    private void assertEquivalentRecoveryResends(List<JsonNode> challenges, String outcome, Instant availableAt) throws Exception {
        JsonNode expected = null;
        for (var original : challenges) {
            var response = (ObjectNode) assertRecoveryResend(original, outcome, availableAt);
            response.remove("challengeId");
            if (expected == null) {
                expected = response;
            } else {
                assertThat(response).isEqualTo(expected);
            }
        }
    }

    private JsonNode assertRecoveryResend(JsonNode original, String outcome, Instant availableAt) throws Exception {
        var response = resend(original);
        assertThat(response.path("challengeId")).isEqualTo(original.path("challengeId"));
        assertThat(response.path("expiresAt")).isEqualTo(original.path("expiresAt"));
        assertThat(response.path("resendOutcome").asString()).isEqualTo(outcome);
        assertThat(Instant.parse(response.path("resendAvailableAt").asString())).isEqualTo(availableAt);
        return response;
    }

    private JsonNode resend(JsonNode challenge) throws Exception {
        return neutral(resendRequest(challenge));
    }

    private static MockHttpServletRequestBuilder resendRequest(JsonNode challenge) {
        return request("/recovery/challenges/" + reference(challenge) + "/resend");
    }

    private JsonNode neutral(MockHttpServletRequestBuilder request) throws Exception {
        var response = mvc.perform(request)
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.status").value("VERIFICATION_REQUIRED"))
                .andExpect(jsonPath("$.challengeId").isString()).andExpect(jsonPath("$.expiresAt").isString())
                .andReturn();
        var body = json.readTree(response.getResponse().getContentAsString());
        assertThat(body.path("codeLength").asInt()).isEqualTo(8);
        assertThat(body.path("serverTime").asString()).isEqualTo(clock.instant().toString());
        assertThat(body.size()).isEqualTo(body.has("resendOutcome") ? 7 : 6);
        return body;
    }

    private static MockHttpServletRequestBuilder request(String route) {
        return post(EMPLOYEE + route).with(request -> {
            request.setRemoteAddr(ip());
            return request;
        });
    }
}
