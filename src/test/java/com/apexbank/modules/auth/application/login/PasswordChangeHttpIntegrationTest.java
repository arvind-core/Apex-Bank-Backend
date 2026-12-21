package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.session.SessionService;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class PasswordChangeHttpIntegrationTest extends LoginCompletionFixture {
    private static final String PATH = "/api/v1/auth/change-password";
    private static final String REPLACEMENT = "  Test-Only-Replacement-Password!😀  ";
    private static final String ALTERNATIVE = "A different synthetic password!";

    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired TokenOperations tokens;
    @Autowired SessionService sessions;
    @MockitoSpyBean AuditRecorder auditRecorder;
    @MockitoSpyBean PasswordEncoder passwordEncoder;

    @DynamicPropertySource
    static void enablePasswordChange(DynamicPropertyRegistry properties) {
        properties.add("apexbank.auth.password-change.http-enabled", () -> true);
        properties.add("apexbank.auth.recovery.http-enabled", () -> true);
        properties.add("apexbank.auth.recovery.worker-enabled", () -> false);
        properties.add("apexbank.auth.session.enabled", () -> true);
        properties.add("apexbank.auth.session.rate-limit.hmac-key",
                () -> "R0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0c=");
        properties.add("apexbank.auth.session.rate-limit.max-requests", () -> 8);
        properties.add("apexbank.auth.session.rate-limit.window", () -> "1m");
    }

    @Test
    void completesBoundChangeAndInvalidatesRefreshWithoutLoggingSecrets(CapturedOutput output) throws Exception {
        var customer = create(UserRole.CUSTOMER);
        String bearer = access(customer, UserRole.CUSTOMER);
        long initialRevision = accounts.findById(customer.id()).orElseThrow().getAuthRevision();
        String refresh = tokens.issueRefreshToken(customer.id(), initialRevision).tokenValue();
        UUID reference = initiate(bearer);
        var pending = stored(reference);
        String code = deliveredCode();
        String binding = (String) pending.getContextPayload().get("passwordBinding");
        assertThat(binding).matches("[0-9a-f]{64}");
        assertThat(pending.getIdempotencyKey()).isNull();

        change(bearer, PASSWORD, REPLACEMENT, reference).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        verifyOtp(bearer, reference, wrongCode(code)).andExpect(status().isBadRequest());
        assertThat(stored(reference).getAttemptCount()).isOne();
        verifyOtp(bearer, reference, code).andExpect(status().isOk())
                .andExpect(jsonPath("$.purpose").value("CHANGE_PASSWORD"));
        change(bearer, PASSWORD, REPLACEMENT, reference).andExpect(status().isNoContent())
                .andExpect(content().string("")).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));

        var account = accounts.findById(customer.id()).orElseThrow();
        assertThat(encoder.matches(REPLACEMENT, account.getPasswordHash())).isTrue();
        assertThat(account.getAuthRevision()).isGreaterThan(initialRevision);
        assertThat(stored(reference).getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
        assertThat(stored(reference).getContextPayload()).isNull();
        assertThat(audit("CUSTOMER_PASSWORD_CHANGED", customer.id())).isOne();
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.PASSWORD_CHANGED, customer.id(), customer.id());
        assertThat(audit("OTP_CHALLENGE_CONSUMED", pending.getId())).isOne();
        assertError("INVALID_REFRESH_TOKEN", () -> sessions.rotate(refresh, null, ip()));
        change(bearer, PASSWORD, ALTERNATIVE, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CURRENT_PASSWORD_INVALID"));
        assertThat(output.getAll()).contains("CUSTOMER_PASSWORD_CHANGED")
                .doesNotContain(PASSWORD, REPLACEMENT, bearer, refresh, binding, account.getPasswordHash(),
                        customer.loginId(), customer.email(), "verification code is: " + code);
    }

    @Test
    void requiresCustomerBearerSameOriginAndCurrentCredentials() throws Exception {
        var customer = create(UserRole.CUSTOMER);
        String bearer = access(customer, UserRole.CUSTOMER);
        change(null, PASSWORD, REPLACEMENT, null).andExpect(status().isUnauthorized());
        String refresh = tokens.issueRefreshToken(customer.id(),
                accounts.findById(customer.id()).orElseThrow().getAuthRevision()).tokenValue();
        change(refresh, PASSWORD, REPLACEMENT, null).andExpect(status().isUnauthorized());
        var manager = create(UserRole.MANAGER);
        change(access(manager, UserRole.MANAGER), PASSWORD, REPLACEMENT, null).andExpect(status().isForbidden());
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
                        .header(HttpHeaders.ORIGIN, "https://foreign.example")
                        .content(body(PASSWORD, REPLACEMENT, null)))
                .andExpect(status().isForbidden());
        change(bearer, "wrong", REPLACEMENT, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CURRENT_PASSWORD_INVALID"));
        change(bearer, PASSWORD, "short", null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PASSWORD_POLICY_VIOLATION"));
        assertThat(challenges.findByOwnerAndPurpose(customer.id(), OtpPurpose.CHANGE_PASSWORD,
                List.of(OtpChallengeStatus.PENDING, OtpChallengeStatus.VERIFIED))).isEmpty();
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :owner").param("owner", customer.id()).update();
        change(bearer, PASSWORD, REPLACEMENT, null).andExpect(status().isForbidden());
    }

    @Test
    void rejectsSubstitutedPasswordsOtherCustomersAndOtherPurposes() throws Exception {
        var customer = create(UserRole.CUSTOMER);
        String bearer = access(customer, UserRole.CUSTOMER);
        var other = create(UserRole.CUSTOMER);
        String otherBearer = access(other, UserRole.CUSTOMER);
        UUID reference = initiate(bearer);
        String code = deliveredCode();
        verifyOtp(null, reference, code).andExpect(status().isBadRequest());
        verifyOtp(otherBearer, reference, code).andExpect(status().isBadRequest());
        assertThat(stored(reference).getAttemptCount()).isZero();
        verifyOtp(bearer, reference, code).andExpect(status().isOk());

        change(bearer, PASSWORD, REPLACEMENT.strip(), reference).andExpect(status().isBadRequest());
        change(otherBearer, PASSWORD, REPLACEMENT, reference).andExpect(status().isBadRequest());
        UUID recovery = forgotPassword(customer);
        verifyOtp(null, recovery, deliveredCode()).andExpect(status().isOk());
        change(bearer, PASSWORD, REPLACEMENT, recovery).andExpect(status().isBadRequest());
        assertThat(stored(reference).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(stored(recovery).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(audit("CUSTOMER_PASSWORD_CHANGED", customer.id())).isZero();
    }

    @Test
    void sameOriginCheckAppliesToPasswordChangeVerificationWithRecoveryEnabled() throws Exception {
        var customer = create(UserRole.CUSTOMER);
        String bearer = access(customer, UserRole.CUSTOMER);
        UUID change = initiate(bearer);
        String changeCode = deliveredCode();
        verifyWithForeignOrigin(bearer, change, changeCode).andExpect(status().isForbidden());
        assertThat(stored(change).getAttemptCount()).isZero();

        UUID recovery = forgotPassword(customer);
        verifyWithForeignOrigin(bearer, recovery, deliveredCode()).andExpect(status().isOk())
                .andExpect(jsonPath("$.purpose").value("FORGOT_PASSWORD"));
    }

    @Test
    void requiresCurrentRevisionForVerificationAndCompletion() throws Exception {
        var customer = create(UserRole.CUSTOMER);
        String bearer = access(customer, UserRole.CUSTOMER);
        UUID pending = initiate(bearer);
        String oldCode = deliveredCode();
        changeEmail(customer);
        verifyOtp(bearer, pending, oldCode).andExpect(status().isBadRequest());
        assertThat(stored(pending).getAttemptCount()).isZero();

        UUID fresh = initiate(bearer);
        assertThat(fresh).isNotEqualTo(pending);
        verifyOtp(bearer, fresh, deliveredCode()).andExpect(status().isOk());
        changeEmail(customer);
        change(bearer, PASSWORD, REPLACEMENT, fresh).andExpect(status().isBadRequest());
        assertThat(stored(fresh).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
    }

    @Test
    void retryPreservesBindingAndAttemptsAndVerifiedExpiryPreventsCompletion() throws Exception {
        var customer = create(UserRole.CUSTOMER);
        String bearer = access(customer, UserRole.CUSTOMER);
        UUID reference = initiate(bearer);
        verifyOtp(bearer, reference, wrongCode(deliveredCode())).andExpect(status().isBadRequest());
        var pending = stored(reference);
        assertThat(initiate(bearer)).isEqualTo(reference);
        clock.advance(61);
        assertThat(initiate(bearer)).isEqualTo(reference);
        var rotated = stored(reference);
        assertThat(rotated.getLastCodeIssuedAt()).isAfter(pending.getLastCodeIssuedAt());
        assertThat(rotated.getContextPayload()).isEqualTo(pending.getContextPayload());
        assertThat(rotated.getExpiresAt()).isEqualTo(pending.getExpiresAt());
        assertThat(rotated.getAttemptCount()).isOne();
        verifyOtp(bearer, reference, deliveredCode()).andExpect(status().isOk());
        clock.advance(120);
        change(bearer, PASSWORD, REPLACEMENT, reference).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHALLENGE_EXPIRED"));
        assertThat(stored(reference).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
    }

    @Test
    void concurrentCompletionCommitsExactlyOnce() throws Exception {
        var customer = create(UserRole.CUSTOMER);
        String bearer = access(customer, UserRole.CUSTOMER);
        UUID reference = initiate(bearer);
        verifyOtp(bearer, reference, deliveredCode()).andExpect(status().isOk());
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Integer> attempt = () -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return change(bearer, PASSWORD, REPLACEMENT, reference).andReturn().getResponse().getStatus();
            };
            var first = executor.submit(attempt);
            var second = executor.submit(attempt);
            start.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(204, 400);
        }
        assertThat(audit("CUSTOMER_PASSWORD_CHANGED", customer.id())).isOne();
    }

    @Test
    void recoveryResetDuringHashingPreventsStaleChange() throws Exception {
        var customer = create(UserRole.CUSTOMER);
        String bearer = access(customer, UserRole.CUSTOMER);
        UUID change = initiate(bearer);
        verifyOtp(bearer, change, deliveredCode()).andExpect(status().isOk());
        UUID recovery = forgotPassword(customer);
        verifyOtp(null, recovery, deliveredCode()).andExpect(status().isOk());
        var hashing = new CountDownLatch(1);
        var reset = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            hashing.countDown();
            assertThat(reset.await(8, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(passwordEncoder).encode(REPLACEMENT);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var changing = executor.submit(() -> change(bearer, PASSWORD, REPLACEMENT, change)
                    .andReturn().getResponse().getStatus());
            try {
                assertThat(hashing.await(8, TimeUnit.SECONDS)).isTrue();
                request("/api/v1/auth/reset-password", null, json.createObjectNode()
                        .put("challengeId", recovery.toString()).put("newPassword", ALTERNATIVE).toString())
                        .andExpect(status().isNoContent());
            } finally {
                reset.countDown();
            }
            assertThat(changing.get(8, TimeUnit.SECONDS)).isEqualTo(400);
        }
        var owner = accounts.findById(customer.id()).orElseThrow();
        assertThat(encoder.matches(ALTERNATIVE, owner.getPasswordHash())).isTrue();
        assertThat(stored(change).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(audit("CUSTOMER_PASSWORD_CHANGED", customer.id())).isZero();
    }

    @Test
    void failedAuditRollsBackPasswordRevisionAndChallengeConsumption() throws Exception {
        var customer = create(UserRole.CUSTOMER);
        String bearer = access(customer, UserRole.CUSTOMER);
        UUID reference = initiate(bearer);
        verifyOtp(bearer, reference, deliveredCode()).andExpect(status().isOk());
        var before = accounts.findById(customer.id()).orElseThrow();
        AuditRecorder auditTarget = AopTestUtils.getUltimateTargetObject(auditRecorder);
        doThrow(new DataAccessResourceFailureException("fixture"))
                .when(auditTarget).recordActorOutcome(eq(customer.id()), eq("CUSTOMER"), isNull(),
                        eq("CUSTOMER_PASSWORD_CHANGED"), eq("USER_ACCOUNT"), eq(customer.id().toString()), org.mockito.ArgumentMatchers.any());
        change(bearer, PASSWORD, REPLACEMENT, reference).andExpect(status().isServiceUnavailable());
        var after = accounts.findById(customer.id()).orElseThrow();
        assertThat(after.getAuthRevision()).isEqualTo(before.getAuthRevision());
        assertThat(after.getPasswordHash()).isEqualTo(before.getPasswordHash());
        assertThat(stored(reference).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(audit("OTP_CHALLENGE_CONSUMED", stored(reference).getId())).isZero();
    }

    @Test
    void redisUnavailabilityFailsClosedBeforeIssuingChallenge() throws Exception {
        var customer = create(UserRole.CUSTOMER);
        String bearer = access(customer, UserRole.CUSTOMER);
        try {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "5000", "ALL")
                    .getStdout().trim()).isEqualTo("OK");
            change(bearer, PASSWORD, REPLACEMENT, null).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("OTP_RATE_LIMIT_UNAVAILABLE"));
        } finally {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        assertThat(challenges.findByOwnerAndPurpose(customer.id(), OtpPurpose.CHANGE_PASSWORD,
                List.of(OtpChallengeStatus.PENDING, OtpChallengeStatus.VERIFIED))).isEmpty();
    }

    private UUID initiate(String bearer) throws Exception {
        return reference(change(bearer, PASSWORD, REPLACEMENT, null)
                .andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED")));
    }

    private UUID forgotPassword(Fixture customer) throws Exception {
        return reference(request("/api/v1/auth/forgot-password", null,
                json.createObjectNode().put("loginId", customer.loginId()).toString()));
    }

    private UUID reference(ResultActions response) throws Exception {
        var body = response.andExpect(status().isAccepted()).andReturn().getResponse().getContentAsByteArray();
        return UUID.fromString(json.readTree(body).path("challengeId").stringValue());
    }

    private ResultActions change(String bearer, String current, String replacement, UUID reference) throws Exception {
        return request(PATH, bearer, body(current, replacement, reference));
    }

    private String body(String current, String replacement, UUID reference) {
        var body = json.createObjectNode().put("currentPassword", current).put("newPassword", replacement);
        if (reference != null) {
            body.put("verificationChallengeId", reference.toString());
        }
        return body.toString();
    }

    private ResultActions verifyOtp(String bearer, UUID id, String code) throws Exception {
        return request("/api/v1/auth/challenges/" + id + "/verify", bearer,
                json.createObjectNode().put("code", code).toString());
    }

    private ResultActions verifyWithForeignOrigin(String bearer, UUID reference, String code) throws Exception {
        return mvc.perform(post("/api/v1/auth/challenges/{id}/verify", reference)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
                .header(HttpHeaders.ORIGIN, "https://foreign.example")
                .content(json.createObjectNode().put("code", code).toString()));
    }

    private ResultActions request(String path, String bearer, String body) throws Exception {
        var request = post(path).contentType(MediaType.APPLICATION_JSON).content(body).with(mock -> {
            mock.setRemoteAddr(ip());
            return mock;
        });
        if (bearer != null) {
            request.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
        }
        return mvc.perform(request);
    }

    private String access(Fixture fixture, UserRole role) {
        return tokens.issueAccessToken(fixture.id(), role).tokenValue();
    }

    private OtpChallenge stored(UUID reference) {
        return challenges.findByChallengeReference(reference).orElseThrow();
    }

    private void changeEmail(Fixture customer) {
        jdbc.sql("UPDATE customer SET email = :email WHERE user_account_id = :id")
                .param("email", UUID.randomUUID() + "@example.com").param("id", customer.id()).update();
    }
}
