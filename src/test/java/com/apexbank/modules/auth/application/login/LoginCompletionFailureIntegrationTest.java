package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.redis.RedisStringStore;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class LoginCompletionFailureIntegrationTest extends LoginCompletionFixture {
    @MockitoSpyBean TokenOperations tokens;
    @MockitoSpyBean RedisStringStore redis;
    @MockitoSpyBean SecureRandomOtpGenerator generator;

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"CUSTOMER", "ADMIN"})
    void refreshSigningFailureRollsBackEvenAfterAccessSigning(UserRole role) {
        var started = start(role);
        doThrow(new IllegalStateException("test-private-signing-diagnostic"))
                .when(tokens).issueRefreshToken(started.owner().id(), account(started).getAuthRevision());
        assertThatThrownBy(() -> complete(started)).isInstanceOfSatisfying(ApexBankException.class,
                failure -> {
                    assertThat(failure.getErrorCode()).isEqualTo("AUTHENTICATION_UNAVAILABLE");
                    assertThat(failure.getMessage()).doesNotContain("test-private-signing-diagnostic");
                    assertThat(failure.getCause()).isNull();
                });
        verify(tokens).issueAccessToken(started.owner().id(), role);
        assertRolledBack(started);
        assertThat(redis.get(cacheKey(started))).isPresent();
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"CUSTOMER", "ADMIN"})
    void successfulLoginAuditInsertFailureRollsBackAllPriorWrites(UserRole role) {
        var started = start(role);
        jdbc.sql("""
                ALTER TABLE audit_log ADD CONSTRAINT chk_test_9c_login_audit
                CHECK (action <> 'LOGIN_SUCCEEDED') NOT VALID
                """).update();
        try {
            assertError("AUTHENTICATION_UNAVAILABLE", () -> complete(started));
            assertRolledBack(started);
            verifyNoInteractions(tokens);
        } finally {
            jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT chk_test_9c_login_audit").update();
        }
    }

    @Test
    void lastLoginPersistenceFailureDoesNotConsumeChallengeOrIssueTokens() {
        var started = start(UserRole.CUSTOMER);
        jdbc.sql("""
                ALTER TABLE user_account ADD CONSTRAINT chk_test_9c_last_login
                CHECK (last_login_at IS NULL) NOT VALID
                """).update();
        try {
            assertError("AUTHENTICATION_UNAVAILABLE", () -> complete(started));
            assertRolledBack(started);
            verifyNoInteractions(tokens);
        } finally {
            jdbc.sql("ALTER TABLE user_account DROP CONSTRAINT chk_test_9c_last_login").update();
        }
    }

    @Test
    void realDeferredPostgresqlCommitFailurePreventsReturnOfSignedTokens() {
        var started = start(UserRole.CUSTOMER);
        jdbc.sql("""
                CREATE FUNCTION test_9c_reject_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'Test-only deferred failure' USING ERRCODE = '23514';
                END;
                $$
                """).update();
        try {
            jdbc.sql("""
                    CREATE CONSTRAINT TRIGGER trg_test_9c_reject_commit
                    AFTER UPDATE ON user_account DEFERRABLE INITIALLY DEFERRED
                    FOR EACH ROW WHEN (NEW.last_login_at IS NOT NULL)
                    EXECUTE FUNCTION test_9c_reject_commit()
                    """).update();
            try {
                assertError("AUTHENTICATION_UNAVAILABLE", () -> complete(started));
                verify(tokens).issueAccessToken(started.owner().id(), UserRole.CUSTOMER);
                verify(tokens).issueRefreshToken(started.owner().id(), account(started).getAuthRevision());
                assertRolledBack(started);
                assertThat(redis.get(cacheKey(started))).isPresent();
            } finally {
                jdbc.sql("DROP TRIGGER trg_test_9c_reject_commit ON user_account").update();
            }
        } finally {
            jdbc.sql("DROP FUNCTION test_9c_reject_commit()").update();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cacheMissOrTimeoutFallsBackOnlyAfterRealRateAdmission(boolean unavailable) {
        var started = start(UserRole.CUSTOMER);
        if (unavailable) {
            doThrow(new QueryTimeoutException("Test-only cache timeout")).when(redis).get(cacheKey(started));
        } else {
            redis.delete(cacheKey(started));
        }
        assertThat(complete(started).status()).isEqualTo("AUTHENTICATED");
        assertThat(reload(started).getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"CUSTOMER", "ADMIN"})
    void mandatoryRealRedisFailureDoesNotEnterVerificationOrSign(UserRole role) throws Exception {
        var started = start(role);
        clearInvocations(redis, tokens);
        try {
            var pause = redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "5000", "ALL");
            assertThat(pause.getExitCode()).isZero();
            assertThat(pause.getStdout().trim()).isEqualTo("OK");
            assertError("OTP_RATE_LIMIT_UNAVAILABLE", () -> complete(started));
            verifyNoInteractions(redis, tokens);
            assertRolledBack(started);
        } finally {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
    }

    @Test
    void signingIsInsideAndCacheInvalidationIsOutsideCommittedTransaction() {
        var started = start(UserRole.CUSTOMER);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return invocation.callRealMethod();
        }).when(tokens).issueRefreshToken(started.owner().id(), account(started).getAuthRevision());
        doAnswer(invocation -> {
            assertOutsideTransaction();
            assertThat(reload(started).getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
            assertThat(audit("LOGIN_SUCCEEDED", started.owner().id())).isEqualTo(1);
            return invocation.callRealMethod();
        }).when(redis).delete(cacheKey(started));
        assertThat(complete(started).status()).isEqualTo("AUTHENTICATED");
        verify(redis).delete(cacheKey(started));
    }

    @Test
    void callerOwnedTransactionCannotReceiveUncommittedLoginResult() {
        var started = start(UserRole.CUSTOMER);
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            assertError("AUTHENTICATION_UNAVAILABLE", () -> complete(started));
            status.setRollbackOnly();
        });
        assertRolledBack(started);
        verifyNoInteractions(tokens);
    }

    @Test
    void resendBetweenCacheReadAndLockCannotAuthenticateOldGeneration() throws Exception {
        var started = start(UserRole.CUSTOMER);
        String replacement = wrongCode(started.code());
        doReturn(replacement).when(generator).generate(6);
        var read = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertOutsideTransaction();
            Object oldValue = invocation.callRealMethod();
            read.countDown();
            await(resume);
            return oldValue;
        }).when(redis).get(cacheKey(started));
        var executor = Executors.newSingleThreadExecutor();
        try {
            var attempt = executor.submit(() -> {
                try { return complete(started).status(); }
                catch (ApexBankException rejected) { return rejected.getErrorCode(); }
            });
            await(read);
            clock.advance(61);
            assertThat(login.resend(started.reference(), ip(), false).challengeId()).isEqualTo(started.reference());
            assertThat(deliveredCode()).isEqualTo(replacement);
            resume.countDown();
            assertThat(attempt.get(15, TimeUnit.SECONDS)).isEqualTo("INVALID_OTP");
            assertThat(reload(started).getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
            assertThat(reload(started).getAttemptCount()).isEqualTo(1);
            assertNotAuthenticated(started);
            doCallRealMethod().when(redis).get(cacheKey(started));
            assertThat(completion.completeCustomer(started.reference(), replacement, ip()).status()).isEqualTo("AUTHENTICATED");
            assertThat(reload(started).getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
        } finally {
            resume.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }
}
