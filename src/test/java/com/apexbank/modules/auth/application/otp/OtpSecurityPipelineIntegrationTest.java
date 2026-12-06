package com.apexbank.modules.auth.application.otp;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.exception.ApexBankException;
import io.lettuce.core.protocol.CommandType;
import io.lettuce.core.protocol.RedisCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, OtpSecurityPipelineIntegrationTest.Infrastructure.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OtpSecurityPipelineIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final String EMAIL = "customer@example.com";

    @Autowired private OtpChallengeIssuer issuer;
    @Autowired private OtpChallengeVerifier verifier;
    @Autowired private UserAccountRepository users;
    @Autowired private JdbcClient jdbc;
    @Autowired private LettuceConnectionFactory connectionFactory;
    @MockitoSpyBean private OtpChallengeRepository challenges;
    @MockitoSpyBean private BankConfigurationService configuration;
    @MockitoBean private EmailSender email;

    @BeforeEach
    void configurePolicy() {
        jdbc.sql("""
                INSERT INTO bank_configuration (
                    id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds,
                    created_at, updated_at
                ) VALUES (1, 6, 300, 3, 120, 60, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """).update();
    }

    @AfterEach
    void removePolicy() {
        jdbc.sql("DELETE FROM bank_configuration WHERE id = 1").update();
    }

    @Test
    void actualPolicyChangesApplyWithoutRewritingIssuedCodeOrExpiry() {
        UserAccount owner = owner("policy-" + UUID.randomUUID());
        var context = new OtpRequestContext("192.0.2.61");
        var issued = issuer.issueLogin(owner.getId(), EMAIL, context);
        UUID reference = issued.challengeReference();
        String code = issued.delivery().code();
        String wrong = code.equals("000000") ? "111111" : "000000";
        assertThat(code).matches("[0-9]{6}");
        assertThat(issued.expiresAt()).isEqualTo(NOW.plusSeconds(300));

        jdbc.sql("""
                UPDATE bank_configuration SET otp_length = 4,
                    otp_validity_seconds = 60, otp_max_attempts = 2,
                    otp_consumption_seconds = 90, otp_resend_cooldown_seconds = 30,
                    updated_at = CURRENT_TIMESTAMP WHERE id = 1
                """).update();

        for (int i = 0; i < 2; i++) {
            assertThat(verifier.verifyOwned(owner.getId(), reference,
                    OtpPurpose.LOGIN, wrong, context)).isEqualTo(OtpVerificationOutcome.INVALID_OTP);
        }
        assertThat(verifier.verifyOwned(owner.getId(), reference,
                OtpPurpose.LOGIN, code, context)).isEqualTo(OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED);
        assertThat(reload(reference).getExpiresAt()).isEqualTo(issued.expiresAt());
        jdbc.sql("UPDATE bank_configuration SET otp_max_attempts = 3 WHERE id = 1").update();
        assertThat(verifier.verifyOwned(owner.getId(), reference,
                OtpPurpose.LOGIN, code, context)).isEqualTo(OtpVerificationOutcome.VERIFIED);
        assertThat(reload(reference).getExpiresAt()).isEqualTo(NOW.plusSeconds(90));
        assertThat(reload(reference).getAttemptCount()).isEqualTo(2);
    }

    @Test
    void realHmacSeparatesCaseSensitiveBindingsButSharesQuota() {
        String upper = "Customer-" + UUID.randomUUID();
        String lower = upper.toLowerCase(java.util.Locale.ROOT);
        UserAccount owner = owner(upper);
        var context = new OtpRequestContext("192.0.2.62");
        var synthetic = issuer.issueSyntheticRecovery(OtpPurpose.FORGOT_PASSWORD, lower, context);
        var real = issuer.issueRecovery(owner.getId(), OtpPurpose.FORGOT_PASSWORD, EMAIL, upper, context);
        assertThat(real.challengeReference()).isNotEqualTo(synthetic.challengeReference());
        var syntheticBinding = binding(synthetic.challengeReference());
        var realBinding = binding(real.challengeReference());
        assertThat(realBinding.digest()).isNotEqualTo(syntheticBinding.digest());
        assertThat(realBinding.rateLimitDigest()).isEqualTo(syntheticBinding.rateLimitDigest());
        assertThat(realBinding.digest()).isNotEqualTo(realBinding.rateLimitDigest());
        assertThat(real.delivery()).isNotNull();
        assertThat(synthetic.delivery()).isNull();

        for (int i = 0; i < 3; i++) {
            assertThat(issuer.issueSyntheticRecovery(OtpPurpose.FORGOT_PASSWORD, lower, context)
                    .challengeReference()).isEqualTo(synthetic.challengeReference());
        }
        assertError(() -> issuer.issueRecovery(owner.getId(), OtpPurpose.FORGOT_PASSWORD, EMAIL, upper, context),
                "RATE_LIMIT_EXCEEDED", 429);
        assertThat(verifier.verifyPublicRecovery(real.challengeReference(), OtpPurpose.FORGOT_PASSWORD,
                real.delivery().code(), context)).isEqualTo(OtpVerificationOutcome.VERIFIED);
        assertThat(verifier.verifyPublicRecovery(synthetic.challengeReference(), OtpPurpose.FORGOT_PASSWORD,
                real.delivery().code(), context)).isEqualTo(OtpVerificationOutcome.INVALID_OTP);
    }

    @Test
    void identityRejectionsStillConsumeIpBudgetBeforeDatabaseAdmission() {
        UserAccount owner = owner("quota-" + UUID.randomUUID());
        var context = new OtpRequestContext("192.0.2.63");
        for (int i = 0; i < 5; i++) {
            issuer.issueLogin(owner.getId(), EMAIL, context);
        }
        for (int i = 5; i < 30; i++) {
            assertError(() -> issuer.issueLogin(owner.getId(), EMAIL, context), "RATE_LIMIT_EXCEEDED", 429);
        }
        clearInvocations(configuration, challenges, email);
        assertError(() -> issuer.issueLogin(owner.getId(), EMAIL, context), "RATE_LIMIT_EXCEEDED", 429);
        verifyNoInteractions(configuration, challenges, email);
    }

    @Test
    void invalidVerificationRequestsExhaustIpBudgetBeforeDatabaseLookup() {
        var context = new OtpRequestContext("192.0.2.64");
        for (int i = 0; i < 120; i++) {
            assertThat(verifier.verifyPublicRecovery(UUID.randomUUID(), OtpPurpose.FORGOT_PASSWORD,
                    "000000", context)).isEqualTo(OtpVerificationOutcome.INVALID_CHALLENGE);
        }
        clearInvocations(configuration, challenges);
        assertError(() -> verifier.verifyPublicRecovery(UUID.randomUUID(), OtpPurpose.FORGOT_PASSWORD,
                "000000", context), "RATE_LIMIT_EXCEEDED", 429);
        verifyNoInteractions(configuration, challenges);
    }

    @Test
    void invalidRecoveryResendsExhaustRecoveryIpBudgetBeforeLookup() {
        var context = new OtpRequestContext("192.0.2.67");
        for (int i = 0; i < 20; i++) {
            assertThatThrownBy(() -> issuer.resendSyntheticRecovery(UUID.randomUUID(),
                    OtpPurpose.FORGOT_PASSWORD, context))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Invalid OTP challenge");
        }
        clearInvocations(configuration, challenges, email);
        assertError(() -> issuer.resendSyntheticRecovery(UUID.randomUUID(),
                OtpPurpose.FORGOT_PASSWORD, context), "RATE_LIMIT_EXCEEDED", 429);
        verifyNoInteractions(configuration, challenges, email);
    }

    @Test
    void stalePreliminaryReadCannotAuthorizeImplicitRotation() {
        UserAccount owner = owner("race-" + UUID.randomUUID());
        var context = new OtpRequestContext("192.0.2.65");
        var initial = issuer.issueLogin(owner.getId(), EMAIL, context);
        UUID reference = initial.challengeReference();
        // Seed an eligible existing row; simulate a preliminary read that missed it.
        jdbc.sql("""
                UPDATE otp_challenge SET created_at = :earlier,
                    last_code_issued_at = :earlier
                WHERE challenge_reference = :reference
                """)
                .param("earlier", java.sql.Timestamp.from(NOW.minusSeconds(120)))
                .param("reference", reference).update();
        OtpChallenge before = reload(reference);
        doReturn(List.of()).when(challenges).findByOwnerAndPurpose(
                eq(owner.getId()), eq(OtpPurpose.LOGIN), anyList());
        clearInvocations(email);
        assertError(() -> issuer.issueLogin(owner.getId(), EMAIL, context),
                "OTP_ISSUANCE_RETRY_REQUIRED", 409);
        OtpChallenge after = reload(reference);
        assertThat(after.getCodeHash()).isEqualTo(before.getCodeHash());
        assertThat(after.getLastCodeIssuedAt()).isEqualTo(before.getLastCodeIssuedAt());
        assertThat(after.getExpiresAt()).isEqualTo(before.getExpiresAt());
        assertThat(after.getAttemptCount()).isEqualTo(before.getAttemptCount());
        assertThat(after.getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        verifyNoInteractions(email);
    }

    @Test
    void missingPersistedPolicyPreventsIssuanceAndVerification() {
        UserAccount owner = owner("missing-" + UUID.randomUUID());
        var context = new OtpRequestContext("192.0.2.66");
        var initial = issuer.issueLogin(owner.getId(), EMAIL, context);
        jdbc.sql("DELETE FROM bank_configuration WHERE id = 1").update();
        clearInvocations(email);
        assertError(() -> issuer.resendLogin(owner.getId(), initial.challengeReference(), context),
                "OTP_POLICY_UNAVAILABLE", 503);
        assertError(() -> verifier.verifyOwned(owner.getId(), initial.challengeReference(), OtpPurpose.LOGIN,
                initial.delivery().code(), context), "OTP_POLICY_UNAVAILABLE", 503);
        assertError(() -> issuer.issueLogin(owner.getId(), EMAIL, context), "OTP_POLICY_UNAVAILABLE", 503);
        OtpChallenge stored = reload(initial.challengeReference());
        assertThat(stored.getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(stored.getAttemptCount()).isZero();
        verifyNoInteractions(email);
    }

    @Test
    void configuredDriverExcludesLuaExecutionFromReplay() {
        var options = connectionFactory.getClientConfiguration().getClientOptions().orElseThrow();
        RedisCommand<?, ?, ?> command = mock(RedisCommand.class);
        when(command.getType()).thenReturn(CommandType.EVAL);
        assertThat(options.getReplayFilter().test(command)).isTrue();
        when(command.getType()).thenReturn(CommandType.EVALSHA);
        assertThat(options.getReplayFilter().test(command)).isTrue();
        when(command.getType()).thenReturn(CommandType.GET);
        assertThat(options.getReplayFilter().test(command)).isFalse();
    }

    private UserAccount owner(String login) {
        return users.saveAndFlush(UserAccount.create(login, "test-password-hash", UserRole.CUSTOMER, NOW.minusSeconds(3600)));
    }

    private OtpChallenge reload(UUID reference) {
        return challenges.findByChallengeReference(reference).orElseThrow();
    }

    private OtpRecoveryIdentity binding(UUID reference) {
        return OtpRecoveryIdentity.fromContextPayload(reload(reference).getContextPayload()).orElseThrow();
    }

    private static void assertError(Runnable operation, String code, int status) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ApexBankException.class, ex -> {
            assertThat(ex.getErrorCode()).isEqualTo(code);
            assertThat(ex.getStatus().value()).isEqualTo(status);
        });
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Infrastructure {
        @Bean @ServiceConnection(name = "redis")
        GenericContainer<?> redisContainer() {
            return new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);
        }

        @Bean @Primary
        Clock securityTestClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}
