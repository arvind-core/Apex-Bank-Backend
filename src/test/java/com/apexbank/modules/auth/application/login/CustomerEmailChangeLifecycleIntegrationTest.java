package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService.VerificationResponse;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.redis.RedisStringStore;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestPropertySource(properties = {
        "apexbank.auth.recovery.http-enabled=true",
        "apexbank.auth.recovery.worker-enabled=false",
        "apexbank.auth.otp.rate-limit.issue-identity.max-requests=20",
        "server.forward-headers-strategy=none"
})
@ExtendWith(OutputCaptureExtension.class)
class CustomerEmailChangeLifecycleIntegrationTest extends LoginCompletionFixture {
    private static final String CURRENT_CODE = "130415";
    private static final String NEW_CODE = "692347";
    private static final String ROTATED_CODE = "593120";
    private static final OtpPurpose CURRENT = OtpPurpose.CUSTOMER_EMAIL_CHANGE_CURRENT;
    private static final OtpPurpose NEW = OtpPurpose.CUSTOMER_EMAIL_CHANGE_NEW;

    private final String target = "replacement-" + UUID.randomUUID() + "@example.com";
    private final String otherTarget = "different-" + UUID.randomUUID() + "@example.com";

    @Autowired OtpChallengeApplicationService otp;
    @Autowired TokenOperations tokens;
    @Autowired MockMvc mvc;
    @Autowired RedisStringStore redis;
    @MockitoSpyBean SecureRandomOtpGenerator generator;
    @MockitoSpyBean AuditRecorder audits;

    @BeforeEach
    void useKnownCodes() {
        doReturn(CURRENT_CODE, NEW_CODE, ROTATED_CODE, "846952")
                .when(generator).generate(6);
    }

    @Test
    void transitionsAtomicallyAndDeliversEachCodeOnlyToItsBoundDestination(CapturedOutput output) {
        var owner = create(UserRole.CUSTOMER);
        long revision = revision(owner);
        var first = start(owner, "  " + target.toUpperCase(Locale.ROOT) + " ");
        assertThat(first.status()).isEqualTo("VERIFICATION_REQUIRED");
        assertThat(first.purpose()).isEqualTo(CURRENT.name());
        assertThat(row(first).getTargetEmail()).isEqualTo(owner.email());
        verify(email).send(eq(owner.email()), anyString(), contains(CURRENT_CODE));

        var second = verifyCode(owner, first.challengeId(), CURRENT_CODE);
        assertThat(second.status()).isEqualTo("NEW_EMAIL_VERIFICATION_REQUIRED");
        assertThat(second.purpose()).isEqualTo(NEW.name());
        assertThat(row(first).getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
        assertThat(row(first).getContextPayload()).isNull();
        assertThat(row(second).getTargetEmail()).isEqualTo(target);
        assertThat(row(second).getContextPayload().get("currentChallengeId")).isEqualTo(first.challengeId().toString());
        assertThat(row(second).getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        verify(email).send(eq(target), anyString(), contains(NEW_CODE));
        verifyNoMoreInteractions(email);
        assertUnchangedEmail(owner, revision);

        assertThat(verifyCode(owner, second.challengeId(), NEW_CODE).status()).isEqualTo("VERIFIED");
        assertThat(row(second).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertUnchangedEmail(owner, revision);
        assertThat(audit("OTP_CHALLENGE_CONSUMED", row(first).getId())).isOne();
        assertThat(audit("OTP_CHALLENGE_VERIFIED", row(second).getId())).isOne();
        assertThat(output.getAll()).doesNotContain(CURRENT_CODE, NEW_CODE, target, owner.email(),
                first.challengeId().toString(), second.challengeId().toString());
    }

    @Test
    void validatesNormalizedInputAndRejectsUnavailableAddressesBeforeIssuance() {
        var owner = create(UserRole.CUSTOMER);
        var other = create(UserRole.CUSTOMER);
        assertError("VALIDATION_FAILED", () -> start(owner, " " + owner.email().toUpperCase(Locale.ROOT) + " "));
        assertError("VALIDATION_FAILED", () -> start(owner, "non-email"));
        assertError("VALIDATION_FAILED", () -> start(owner, "a".repeat(255) + "@example.com"));
        assertError("EMAIL_ALREADY_IN_USE", () -> start(owner, other.email().toUpperCase(Locale.ROOT)));
        verifyNoInteractions(email);
        assertThat(active(owner, CURRENT)).isEmpty();
    }

    @Test
    void onlyAuthenticatedEligibleCustomersCanStartAndUseTheirOwnChallenges() {
        var owner = create(UserRole.CUSTOMER);
        var other = create(UserRole.CUSTOMER);
        var manager = create(UserRole.MANAGER);
        assertError("ACCESS_DENIED", () -> otp.startEmailChange(null, target, ip()));
        assertError("ACCESS_DENIED", () -> otp.startEmailChange(actor(manager, UserRole.MANAGER), target, ip()));
        assertError("ACCESS_DENIED", () -> start(manager, target));
        var first = start(owner, target);
        assertError("INVALID_CHALLENGE", () -> verifyCode((AuthenticatedIdentity) null, first.challengeId(), CURRENT_CODE));
        assertError("INVALID_CHALLENGE", () -> verifyCode(actor(manager, UserRole.MANAGER), first.challengeId(), CURRENT_CODE));
        assertError("INVALID_CHALLENGE", () -> verifyCode(other, first.challengeId(), CURRENT_CODE));
        assertError("INVALID_CHALLENGE", () -> resend(other, first.challengeId()));
        assertError("INVALID_CHALLENGE", () -> otp.resendWithEmailChange(first.challengeId(), ip(), false, false, false,
                () -> null));
        assertThat(row(first).getAttemptCount()).isZero();

        var second = verifyCode(owner, first.challengeId(), CURRENT_CODE);
        assertError("INVALID_CHALLENGE", () -> verifyCode(other, second.challengeId(), NEW_CODE));
        assertError("INVALID_CHALLENGE", () -> resend(other, second.challengeId()));
        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :owner").param("owner", owner.id()).update();
        assertError("ACCESS_DENIED", () -> verifyCode(owner, second.challengeId(), NEW_CODE));
        assertThat(row(second).getAttemptCount()).isZero();
    }

    @Test
    void refusesAnIncompatibleConcurrentTargetAndReusesTheAuthorizedStage() {
        var owner = create(UserRole.CUSTOMER);
        var first = start(owner, target);
        assertThat(start(owner, target)).isEqualTo(first);
        assertError("CONCURRENT_PROFILE_CHANGE", () -> start(owner, otherTarget));
        var second = verifyCode(owner, first.challengeId(), CURRENT_CODE);
        assertThat(start(owner, target)).isEqualTo(second);
        assertError("CONCURRENT_PROFILE_CHANGE", () -> start(owner, otherTarget));
        assertError("CHALLENGE_ALREADY_CONSUMED", () -> verifyCode(owner, first.challengeId(), CURRENT_CODE));
        assertThat(active(owner, NEW)).hasSize(1);
        verify(email, times(2)).send(anyString(), anyString(), anyString());
    }

    @Test
    void copyingOrEditingBoundContextCannotSubstituteTheTargetOrCreateASecondStage() {
        var owner = create(UserRole.CUSTOMER);
        var first = start(owner, target);
        jdbc.sql("""
                UPDATE otp_challenge
                SET context_payload = jsonb_set(context_payload, '{newEmail}', to_jsonb(CAST(:target AS text)))
                WHERE challenge_reference = :reference
                """).param("target", otherTarget).param("reference", first.challengeId()).update();
        assertError("INVALID_CHALLENGE", () -> verifyCode(owner, first.challengeId(), CURRENT_CODE));
        assertThat(row(first).getAttemptCount()).isZero();
        assertThat(active(owner, NEW)).isEmpty();

        jdbc.sql("""
                UPDATE otp_challenge SET purpose = 'CUSTOMER_EMAIL_CHANGE_NEW', target_email = :email
                WHERE challenge_reference = :reference
                """).param("email", otherTarget).param("reference", first.challengeId()).update();
        assertError("INVALID_CHALLENGE", () -> verifyCode(owner, first.challengeId(), CURRENT_CODE));
        assertError("INVALID_CHALLENGE", () -> resend(owner, first.challengeId()));
    }

    @Test
    void changingAndRestoringTheEmailCannotRestoreOldAuthorization() {
        var owner = create(UserRole.CUSTOMER);
        var first = start(owner, target);
        long before = revision(owner);
        replacePrimaryEmail(owner, otherTarget);
        assertError("INVALID_CHALLENGE", () -> verifyCode(owner, first.challengeId(), CURRENT_CODE));
        replacePrimaryEmail(owner, owner.email());
        assertThat(revision(owner)).isEqualTo(before + 2);
        assertError("INVALID_CHALLENGE", () -> verifyCode(owner, first.challengeId(), CURRENT_CODE));
        assertError("INVALID_CHALLENGE", () -> resend(owner, first.challengeId()));
        assertThat(start(owner, target).challengeId()).isNotEqualTo(first.challengeId());
        assertThat(challenges.findByChallengeReference(first.challengeId())).isEmpty();
    }

    @Test
    void changingTheRevisionAfterTheSecondChallengeWasIssuedInvalidatesIt() {
        var owner = create(UserRole.CUSTOMER);
        var second = verifyCode(owner, start(owner, target).challengeId(), CURRENT_CODE);
        jdbc.sql("UPDATE user_account SET password_hash = 'change-revision-only' WHERE id = :owner")
                .param("owner", owner.id()).update();
        assertError("INVALID_CHALLENGE", () -> verifyCode(owner, second.challengeId(), NEW_CODE));
        assertError("INVALID_CHALLENGE", () -> resend(owner, second.challengeId()));
        assertThat(row(second).getAttemptCount()).isZero();
    }

    @Test
    void concurrentVerificationCreatesAtMostOneSecondStageAuthorization() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        var first = start(owner, target);
        var ready = new CountDownLatch(1);
        Callable<String> attempt = () -> {
            await(ready);
            try {
                return verifyCode(owner, first.challengeId(), CURRENT_CODE).status();
            } catch (ApexBankException rejected) {
                return rejected.getErrorCode();
            }
        };
        try (var workers = Executors.newFixedThreadPool(2)) {
            var left = workers.submit(attempt);
            var right = workers.submit(attempt);
            ready.countDown();
            assertThat(List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("NEW_EMAIL_VERIFICATION_REQUIRED", "CHALLENGE_ALREADY_CONSUMED");
        }
        assertThat(active(owner, NEW)).hasSize(1);
        verify(email, times(1)).send(eq(target), anyString(), contains(NEW_CODE));
    }

    @Test
    void databasePreventsIndependentCompetingActiveAuthorizations() {
        var owner = create(UserRole.CUSTOMER);
        var first = start(owner, target);
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO otp_challenge (
                    id, challenge_reference, user_account_id, purpose, target_email, code_hash, status,
                    expires_at, attempt_count, created_at, updated_at, last_code_issued_at)
                SELECT :id, :reference, user_account_id, 'CUSTOMER_EMAIL_CHANGE_NEW', target_email, code_hash, 'PENDING',
                       expires_at, 0, created_at, updated_at, last_code_issued_at
                FROM otp_challenge WHERE challenge_reference = :first
                """).param("id", UUID.randomUUID()).param("reference", UUID.randomUUID())
                .param("first", first.challengeId()).update())
                .isInstanceOf(DuplicateKeyException.class);
        assertThat(active(owner, CURRENT)).hasSize(1);
        assertThat(active(owner, NEW)).isEmpty();
    }

    @Test
    void wrongAttemptsCommitAndRotationCannotResetThemOrChangeTheDestination() {
        var owner = create(UserRole.CUSTOMER);
        var first = start(owner, target);
        resend(owner, first.challengeId());
        verify(email, times(1)).send(anyString(), anyString(), anyString());
        assertError("INVALID_OTP", () -> verifyCode(owner, first.challengeId(), "999999"));
        assertThat(row(first).getAttemptCount()).isOne();
        clock.advance(60);
        resend(owner, first.challengeId());
        assertThat(row(first).getAttemptCount()).isOne();
        assertThat(row(first).getExpiresAt()).isEqualTo(first.expiresAt());
        verify(email).send(eq(owner.email()), anyString(), contains(NEW_CODE));
        assertError("INVALID_OTP", () -> verifyCode(owner, first.challengeId(), CURRENT_CODE));
        assertThat(row(first).getAttemptCount()).isEqualTo(2);
        assertThat(verifyCode(owner, first.challengeId(), NEW_CODE).status()).isEqualTo("NEW_EMAIL_VERIFICATION_REQUIRED");
        verify(email).send(eq(target), anyString(), contains(ROTATED_CODE));
    }

    @Test
    void usesDurableCodeAfterAnAdmittedCacheMissAndHonorsBothExpiryWindows() {
        var owner = create(UserRole.CUSTOMER);
        var first = start(owner, target);
        redis.delete("apexbank:otp:active:" + first.challengeId());
        var second = verifyCode(owner, first.challengeId(), CURRENT_CODE);
        clock.advance(121);
        // The signed second-stage authorization does not depend on retaining the consumed parent row.
        challenges.delete(row(first));
        assertThat(verifyCode(owner, second.challengeId(), NEW_CODE).status()).isEqualTo("VERIFIED");
        var verified = start(owner, target);
        assertThat(verified.status()).isEqualTo("VERIFIED");
        clock.advance(120);
        assertError("CHALLENGE_EXPIRED", () -> resend(owner, second.challengeId()));
        var restarted = start(owner, target);
        assertThat(restarted.purpose()).isEqualTo(CURRENT.name());
        clock.advance(300);
        assertError("CHALLENGE_EXPIRED", () -> verifyCode(owner, restarted.challengeId(), ROTATED_CODE));
    }

    @Test
    void rollsBackFirstVerificationWhenSecondStagePersistenceFails() {
        var owner = create(UserRole.CUSTOMER);
        var first = start(owner, target);
        jdbc.sql("""
                ALTER TABLE otp_challenge ADD CONSTRAINT chk_test_next_email_stage
                CHECK (purpose <> 'CUSTOMER_EMAIL_CHANGE_NEW') NOT VALID
                """).update();
        try {
            assertError("AUTHENTICATION_UNAVAILABLE", () -> verifyCode(owner, first.challengeId(), CURRENT_CODE));
            assertDerivationRolledBack(owner, first);
        } finally {
            jdbc.sql("ALTER TABLE otp_challenge DROP CONSTRAINT chk_test_next_email_stage").update();
        }
    }

    @Test
    void rollsBackFirstVerificationWhenSecondStageAuditFails() {
        var owner = create(UserRole.CUSTOMER);
        var first = start(owner, target);
        AuditRecorder auditTarget = AopTestUtils.getUltimateTargetObject(audits);
        doThrow(new DataAccessResourceFailureException("diagnostic"))
                .when(auditTarget).recordSystemEvent(eq("OTP_CHALLENGE_ISSUED"), anyString(), anyString());
        assertError("AUTHENTICATION_UNAVAILABLE", () -> verifyCode(owner, first.challengeId(), CURRENT_CODE));
        assertDerivationRolledBack(owner, first);
    }

    @Test
    void rechecksEmailAvailabilityBeforeIssuingTheNewEmailChallenge() {
        var owner = create(UserRole.CUSTOMER);
        var other = create(UserRole.CUSTOMER);
        var first = start(owner, target);
        replacePrimaryEmail(other, target);
        assertError("EMAIL_ALREADY_IN_USE", () -> verifyCode(owner, first.challengeId(), CURRENT_CODE));
        assertDerivationRolledBack(owner, first);
    }

    @Test
    void rechecksEmailAvailabilityWhenAnExistingStageIsResumed() {
        var owner = create(UserRole.CUSTOMER);
        var other = create(UserRole.CUSTOMER);
        var second = verifyCode(owner, start(owner, target).challengeId(), CURRENT_CODE);
        replacePrimaryEmail(other, target);

        assertError("EMAIL_ALREADY_IN_USE", () -> start(owner, target));
        assertThat(row(second).getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
    }

    @Test
    void deliveryFailureAndLostResponseCanResumeTheExistingNewEmailChallenge() {
        var owner = create(UserRole.CUSTOMER);
        var first = start(owner, target);
        doThrow(new EmailDeliveryException()).doNothing().when(email).send(eq(target), anyString(), anyString());

        assertError("EMAIL_DELIVERY_UNAVAILABLE", () -> verifyCode(owner, first.challengeId(), CURRENT_CODE));
        assertThat(row(first).getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
        var second = start(owner, target);
        assertThat(second.status()).isEqualTo("NEW_EMAIL_VERIFICATION_REQUIRED");
        resend(owner, second.challengeId());
        verify(email, times(1)).send(eq(target), anyString(), anyString());
        clock.advance(60);
        resend(owner, second.challengeId());
        verify(email).send(eq(target), anyString(), contains(ROTATED_CODE));
        assertError("INVALID_OTP", () -> verifyCode(owner, second.challengeId(), NEW_CODE));
        assertThat(verifyCode(owner, second.challengeId(), ROTATED_CODE).status()).isEqualTo("VERIFIED");
        assertError("INVALID_CHALLENGE", () -> resend(owner, second.challengeId()));
    }

    @Test
    void mandatoryRedisFailureStopsVerificationBeforeMutation() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        var first = start(owner, target);
        try {
            var pause = redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "8000", "ALL");
            assertThat(pause.getExitCode()).isZero();
            assertError("OTP_RATE_LIMIT_UNAVAILABLE", () -> verifyCode(owner, first.challengeId(), CURRENT_CODE));
            assertDerivationRolledBack(owner, first);
        } finally {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
    }

    @Test
    void normalHttpDispatchCannotEnterOrAdvanceThisWorkflow() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        var first = start(owner, target);
        var access = "Bearer " + tokens.issueAccessToken(owner.id(), UserRole.CUSTOMER).tokenValue();
        mvc.perform(post("/api/v1/customers/me/email/change").header(HttpHeaders.AUTHORIZATION, access)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"newEmail\":\"" + target + "\"}"))
                .andExpect(status().isForbidden())
                .andExpect(result -> assertThat(result.getHandler()).isNull());
        mvc.perform(put("/api/v1/customers/me/email").header(HttpHeaders.AUTHORIZATION, access)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + target + "\",\"verificationChallengeId\":\"" + first.challengeId() + "\"}"))
                .andExpect(status().isForbidden());
        String challengePath = "/api/v1/auth/challenges/" + first.challengeId();
        mvc.perform(post(challengePath + "/verify").header(HttpHeaders.AUTHORIZATION, access)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"" + CURRENT_CODE + "\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        mvc.perform(post(challengePath + "/resend").header(HttpHeaders.AUTHORIZATION, access))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        assertThat(row(first).getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(row(first).getAttemptCount()).isZero();
    }

    private VerificationResponse start(Fixture owner, String email) {
        return otp.startEmailChange(actor(owner, UserRole.CUSTOMER), email, ip());
    }

    private VerificationResponse verifyCode(Fixture owner, UUID reference, String code) {
        return verifyCode(actor(owner, UserRole.CUSTOMER), reference, code);
    }

    private VerificationResponse verifyCode(AuthenticatedIdentity actor, UUID reference, String code) {
        return otp.verifyWithEmailChange(reference, code, ip(), false, false, () -> null, () -> actor);
    }

    private void resend(Fixture owner, UUID reference) {
        otp.resendWithEmailChange(reference, ip(), false, false, false, () -> actor(owner, UserRole.CUSTOMER));
    }

    private static AuthenticatedIdentity actor(Fixture owner, UserRole role) {
        return new Actor(owner.id(), role.name());
    }

    private OtpChallenge row(VerificationResponse reply) {
        return challenges.findByChallengeReference(reply.challengeId()).orElseThrow();
    }

    private List<OtpChallenge> active(Fixture owner, OtpPurpose purpose) {
        return challenges.findByOwnerAndPurpose(owner.id(), purpose, List.of(OtpChallengeStatus.PENDING, OtpChallengeStatus.VERIFIED));
    }

    private void assertDerivationRolledBack(Fixture owner, VerificationResponse first) {
        var challenge = row(first);
        assertThat(challenge.getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(challenge.getAttemptCount()).isZero();
        assertThat(challenge.getConsumedAt()).isNull();
        assertThat(audit("OTP_CHALLENGE_VERIFIED", challenge.getId())).isZero();
        assertThat(audit("OTP_CHALLENGE_CONSUMED", challenge.getId())).isZero();
        assertThat(active(owner, NEW)).isEmpty();
        verify(email, never()).send(eq(target), anyString(), anyString());
    }

    private long revision(Fixture owner) {
        return accounts.findById(owner.id()).orElseThrow().getAuthRevision();
    }

    private void assertUnchangedEmail(Fixture owner, long revision) {
        assertThat(jdbc.sql("SELECT email FROM customer WHERE user_account_id = :owner")
                .param("owner", owner.id()).query(String.class).single()).isEqualTo(owner.email());
        assertThat(revision(owner)).isEqualTo(revision);
    }

    private record Actor(UUID userId, String role) implements AuthenticatedIdentity {
        @Override public String getName() { return userId.toString(); }
    }

    private void replacePrimaryEmail(Fixture owner, String email) {
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            accounts.findByIdForUpdate(owner.id()).orElseThrow();
            jdbc.sql("UPDATE customer SET email = :email WHERE user_account_id = :owner")
                    .param("email", email).param("owner", owner.id()).update();
        });
    }
}
