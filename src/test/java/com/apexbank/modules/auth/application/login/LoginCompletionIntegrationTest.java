package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.redis.RedisStringStore;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class LoginCompletionIntegrationTest extends LoginCompletionFixture {
    @Autowired TokenOperations tokens;
    @Autowired JwtDecoder accessJwtDecoder;
    @Autowired JsonMapper jsonMapper;
    @Autowired RedisStringStore redis;
    @Autowired HmacOtpCodeHasher hasher;

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void completesFreshChallengeAndIssuesRealTokens(UserRole role) {
        var started = start(role);
        long revision = account(started).getAuthRevision();
        var before = SecurityContextHolder.getContext().getAuthentication();
        clock.advance(1);
        var result = complete(started);
        assertThat(result.status()).isEqualTo("AUTHENTICATED");
        assertThat(result.tokenType()).isEqualTo("Bearer");
        assertThat(result.user().userId()).isEqualTo(started.owner().id());
        assertThat(result.user().role()).isEqualTo(role);
        var access = accessJwtDecoder.decode(result.accessToken());
        assertThat(access.getSubject()).isEqualTo(started.owner().id().toString());
        assertThat(access.getClaimAsString("role")).isEqualTo(role.name());
        assertThat(access.getClaimAsString("token_use")).isEqualTo("access");
        assertThat(access.getClaimAsString("iss")).isEqualTo("apexbank");
        assertThat(access.getAudience()).containsExactly("apexbank-api");
        assertThat(access.getExpiresAt()).isEqualTo(access.getIssuedAt().plusSeconds(300));
        assertThat(result.expiresAt()).isEqualTo(access.getExpiresAt());
        var refresh = tokens.verifyRefreshToken(result.refreshToken());
        assertThat(refresh.userId()).isEqualTo(started.owner().id());
        assertThat(refresh.tokenId().version()).isEqualTo(4);
        assertThat(refresh.expiresAt()).isEqualTo(refresh.issuedAt().plusSeconds(7200));
        assertThat(result.refreshToken()).isNotEqualTo(result.accessToken());
        var stored = reload(started);
        assertThat(stored.getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
        assertThat(stored.getVerifiedAt()).isNotNull();
        assertThat(stored.getConsumedAt()).isNotNull();
        assertThat(account(started).getLastLoginAt()).isEqualTo(clock.instant());
        assertThat(account(started).getUpdatedAt()).isEqualTo(clock.instant());
        assertThat(account(started).getAuthRevision()).isEqualTo(revision);
        assertThat(audit("LOGIN_CREDENTIALS_ACCEPTED", started.owner().id())).isEqualTo(1);
        assertThat(audit("LOGIN_SUCCEEDED", started.owner().id())).isEqualTo(1);
        assertThat(audit("OTP_CHALLENGE_VERIFIED", stored.getId())).isEqualTo(1);
        assertThat(audit("OTP_CHALLENGE_CONSUMED", stored.getId())).isEqualTo(1);
        assertThat(jdbc.sql("""
                SELECT actor_role FROM audit_log WHERE action = 'LOGIN_SUCCEEDED'
                AND user_account_id = :id AND entity_type = 'USER_ACCOUNT'
                """).param("id", started.owner().id()).query(String.class).single()).isEqualTo(role.name());
        assertThat(redis.get(cacheKey(started))).isEmpty();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(before);
        assertError("INVALID_CHALLENGE", () -> complete(started));
        assertThat(audit("LOGIN_SUCCEEDED", started.owner().id())).isEqualTo(1);
    }

    @Test
    void resultJsonAndOperationalLogsDoNotExposeRefreshCredential(CapturedOutput output) {
        var started = start(UserRole.MANAGER);
        var result = complete(started);
        String json = jsonMapper.writeValueAsString(result);
        var tree = jsonMapper.readTree(json);
        assertThat(tree.get("status").stringValue()).isEqualTo("AUTHENTICATED");
        assertThat(tree.get("accessToken").stringValue()).isEqualTo(result.accessToken());
        assertThat(tree.get("tokenType").stringValue()).isEqualTo("Bearer");
        assertThat(tree.has("expiresAt")).isTrue();
        assertThat(tree.get("user").get("userId").stringValue()).isEqualTo(started.owner().id().toString());
        assertThat(tree.get("user").get("role").stringValue()).isEqualTo("MANAGER");
        assertThat(tree.has("refreshToken")).isFalse();
        assertThat(json).doesNotContain(result.refreshToken(), started.code(), started.reference().toString());
        assertThat(result.toString()).doesNotContain(result.accessToken(), result.refreshToken(), started.owner().id().toString());
        assertThat(output.getAll()).doesNotContain(result.accessToken(), result.refreshToken(),
                started.code(), started.reference().toString(), PASSWORD);
    }

    @Test
    void unknownReferenceIsThrottledBeforeProtectedVerification() {
        UUID unknown = UUID.randomUUID();
        for (int i = 0; i < 10; i++) {
            assertError("INVALID_CHALLENGE", () -> completion.completeCustomer(unknown, "123456", ip()));
        }
        assertError("RATE_LIMIT_EXCEEDED", () -> completion.completeCustomer(unknown, "123456", ip()));
    }

    @ParameterizedTest
    @EnumSource(value = OtpPurpose.class, names = {"REGISTER_CUSTOMER", "FORGOT_USER_ID", "FORGOT_PASSWORD", "UPI_TRANSFER"})
    void rejectsOtherPurposesEvenWithTheirCorrectCode(OtpPurpose purpose) {
        var fixture = create(UserRole.CUSTOMER);
        var reference = UUID.randomUUID();
        String code = "123456";
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            var owner = accounts.findByIdForUpdate(fixture.id()).orElseThrow();
            challenges.saveAndFlush(OtpChallenge.create(reference,
                    purpose == OtpPurpose.REGISTER_CUSTOMER ? null : owner, purpose, fixture.email(),
                    Map.of("testContext", "test-only"), hasher.hash(reference, purpose, code),
                    null, null, clock.instant().plusSeconds(300), clock.instant()));
        });
        assertError("INVALID_CHALLENGE", () -> completion.completeCustomer(reference, code, ip()));
        var stored = challenges.findByChallengeReference(reference).orElseThrow();
        assertThat(stored.getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(stored.getAttemptCount()).isZero();
        assertThat(accounts.findById(fixture.id()).orElseThrow().getLastLoginAt()).isNull();
    }

    @Test
    void expiredDurableChallengeCannotBeRevivedByCache() {
        var started = start(UserRole.CUSTOMER);
        assertThat(redis.get(cacheKey(started))).isPresent();
        clock.advance(300);
        assertError("CHALLENGE_EXPIRED", () -> complete(started));
        assertRolledBack(started);
    }

    @Test
    void wrongAttemptsCommitBeforeRejectionAndExhaustTheEffectivePolicy() {
        var started = start(UserRole.CUSTOMER);
        for (int i = 1; i <= 3; i++) {
            assertError("INVALID_OTP", () -> completion.completeCustomer(started.reference(), wrongCode(started.code()), ip()));
            assertThat(reload(started).getAttemptCount()).isEqualTo(i);
            assertThat(audit("OTP_VERIFICATION_FAILED", reload(started).getId())).isEqualTo(i);
            assertNotAuthenticated(started);
        }
        assertError("OTP_ATTEMPTS_EXCEEDED", () -> complete(started));
        assertThat(reload(started).getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(redis.get(cacheKey(started))).isEmpty();
    }

    @Test
    void employeeAttemptLimitIsNotCustomerPolicy() {
        var started = start(UserRole.ADMIN);
        for (int i = 0; i < 2; i++) {
            assertError("INVALID_OTP", () -> completion.completeEmployee(started.reference(), wrongCode(started.code()), ip()));
        }
        assertError("OTP_ATTEMPTS_EXCEEDED", () -> complete(started));
        assertThat(reload(started).getAttemptCount()).isEqualTo(2);
        assertNotAuthenticated(started);
    }

    @Test
    void previouslyVerifiedChallengeIsNotAnAuthenticationCredential() {
        var started = start(UserRole.CUSTOMER);
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            accounts.findByIdForUpdate(started.owner().id()).orElseThrow();
            var challenge = challenges.findByChallengeReferenceForUpdate(started.reference()).orElseThrow();
            challenge.markVerified(clock.instant(), clock.instant().plusSeconds(120));
            challenges.saveAndFlush(challenge);
        });
        assertError("INVALID_CHALLENGE", () -> complete(started));
        assertThat(reload(started).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertNotAuthenticated(started);
    }

    @ParameterizedTest
    @ValueSource(strings = {"account-status", "email"})
    void changeAndRestoreCannotReauthorizeOldChallenge(String mutation) {
        var started = start(UserRole.CUSTOMER);
        long oldRevision = account(started).getAuthRevision();
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            accounts.findByIdForUpdate(started.owner().id()).orElseThrow();
            if (mutation.equals("account-status")) {
                jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id")
                        .param("id", started.owner().id()).update();
                jdbc.sql("UPDATE user_account SET status = 'ACTIVE' WHERE id = :id")
                        .param("id", started.owner().id()).update();
            } else {
                jdbc.sql("UPDATE customer SET email = :email WHERE user_account_id = :id")
                        .param("email", UUID.randomUUID() + "@example.com").param("id", started.owner().id()).update();
                jdbc.sql("UPDATE customer SET email = :email WHERE user_account_id = :id")
                        .param("email", started.owner().email()).param("id", started.owner().id()).update();
            }
        });
        assertThat(account(started).getAuthRevision()).isEqualTo(oldRevision + 2);
        assertError("INVALID_CHALLENGE", () -> complete(started));
        assertRolledBack(started);
    }

    @Test
    void malformedLoginContextCannotBypassChallengeQuota() {
        var started = start(UserRole.CUSTOMER);
        jdbc.sql("UPDATE otp_challenge SET context_payload = '{}'::jsonb WHERE challenge_reference = :ref")
                .param("ref", started.reference()).update();
        for (int i = 0; i < 10; i++) assertError("INVALID_CHALLENGE", () -> complete(started));
        assertError("RATE_LIMIT_EXCEEDED", () -> complete(started));
        assertRolledBack(started);
    }

    @Test
    void managerDeadlineIsRecheckedWithoutAnyRevisionChange() {
        var fixture = create(UserRole.MANAGER);
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            accounts.findByIdForUpdate(fixture.id()).orElseThrow();
            jdbc.sql("""
                    UPDATE employee SET status = 'DEACTIVATION_SCHEDULED',
                        deactivation_scheduled_at = :deadline WHERE user_account_id = :id
                    """).param("deadline", java.sql.Timestamp.from(clock.instant().plusSeconds(30)))
                    .param("id", fixture.id()).update();
        });
        var started = start(fixture);
        long revision = account(started).getAuthRevision();
        clock.advance(30);
        assertError("INVALID_CHALLENGE", () -> complete(started));
        assertThat(account(started).getAuthRevision()).isEqualTo(revision);
        assertRolledBack(started);
    }

    @Test
    void missingPolicyAndMalformedInputFailClosed() {
        var started = start(UserRole.CUSTOMER);
        assertError("VALIDATION_FAILED", () -> completion.completeCustomer(null, started.code(), ip()));
        assertError("VALIDATION_FAILED", () -> completion.completeCustomer(started.reference(), "not-an-otp", ip()));
        assertError("OTP_CLIENT_IP_UNAVAILABLE", () -> completion.completeCustomer(started.reference(), started.code(), "untrusted"));
        jdbc.sql("DELETE FROM bank_configuration WHERE id = 1").update();
        assertError("OTP_POLICY_UNAVAILABLE", () -> complete(started));
        assertRolledBack(started);
    }

    @Test
    void failedLaterLoginPreservesEarlierSuccessfulLastLoginTimestamp() {
        var first = start(UserRole.CUSTOMER);
        complete(first);
        var previous = account(first).getLastLoginAt();
        clock.advance(5);
        var second = start(first.owner());
        assertThat(second.reference()).isNotEqualTo(first.reference());
        assertError("INVALID_OTP", () -> completion.completeCustomer(second.reference(), wrongCode(second.code()), ip()));
        assertThat(account(second).getLastLoginAt()).isEqualTo(previous);
        assertThat(audit("LOGIN_SUCCEEDED", first.owner().id())).isEqualTo(1);
        complete(second);
        assertThat(account(second).getLastLoginAt()).isEqualTo(clock.instant()).isAfter(previous);
        assertThat(audit("LOGIN_SUCCEEDED", first.owner().id())).isEqualTo(2);
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"CUSTOMER", "MANAGER"})
    void concurrentCompletionReturnsOnlyOneTokenPair(UserRole role) throws Exception {
        var started = start(role);
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<String> operation = () -> {
                await(gate);
                try { return complete(started).status(); }
                catch (ApexBankException rejected) { return rejected.getErrorCode(); }
            };
            var first = executor.submit(operation);
            var second = executor.submit(operation);
            gate.countDown();
            assertThat(java.util.List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("AUTHENTICATED", "INVALID_CHALLENGE");
        }
        assertThat(reload(started).getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
        assertThat(audit("LOGIN_SUCCEEDED", started.owner().id())).isEqualTo(1);
        assertThat(audit("OTP_CHALLENGE_CONSUMED", reload(started).getId())).isEqualTo(1);
    }
}
