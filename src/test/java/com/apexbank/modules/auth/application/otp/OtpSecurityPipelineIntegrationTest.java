package com.apexbank.modules.auth.application.otp;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Counter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Scope;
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
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.Map;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;

@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, OtpSecurityPipelineIntegrationTest.Infrastructure.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OtpSecurityPipelineIntegrationTest {

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver loginEmailResolver;

    @org.junit.jupiter.api.BeforeEach
    void configureLoginDestinationFixture() {
        OtpIssuanceTestSupport.customerDestination(loginEmailResolver, java.util.Optional.of(EMAIL));
    }


    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final String EMAIL = "customer@example.com";

    @Autowired private OtpChallengeIssuer issuer;

    @Autowired
    private RecoveryOtpIssuer recoveryIssuer;
    @Autowired private OtpChallengeVerifier verifier;
    @Autowired private UserAccountRepository users;
    @Autowired private JdbcClient jdbc;
    @Autowired private LettuceConnectionFactory connectionFactory;
    @MockitoSpyBean private OtpChallengeRepository challenges;
    @MockitoSpyBean private BankConfigurationService configuration;
    @MockitoBean private EmailSender email;
    @Autowired
    private OtpRateLimiter limiter;

    @Autowired
    private GenericContainer<?> redisContainer;

    @Autowired
    private MockMvc securedMvc;

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private HmacOtpCodeHasher hasher;

    private MockMvc contractMvc;

    @BeforeEach
    void configurePolicy() {
        jdbc.sql("""
                INSERT INTO bank_configuration (
                    id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds,
                    created_at, updated_at
                ) VALUES (1, 6, 300, 3, 120, 60, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """).update();

        contractMvc = MockMvcBuilders
                .webAppContextSetup(webApplicationContext)
                .build();
    }

    @AfterEach
    void removePolicy() {
        jdbc.sql("DELETE FROM bank_configuration WHERE id = 1").update();
    }

    @Test
    void actualPolicyChangesApplyWithoutRewritingIssuedCodeOrExpiry() {
        UserAccount owner = owner("policy-" + UUID.randomUUID());
        var context = new OtpRequestContext("192.0.2.61");
        var issued = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(users, owner.getId()),
                context);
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
        var synthetic = recoveryIssuer.issueSyntheticRecovery(OtpPurpose.FORGOT_PASSWORD, lower, context);
        var real = recoveryIssuer.issueRecovery(owner.getId(), OtpPurpose.FORGOT_PASSWORD, EMAIL, upper, context);
        assertThat(real.challengeReference()).isNotEqualTo(synthetic.challengeReference());
        var syntheticBinding = binding(synthetic.challengeReference());
        var realBinding = binding(real.challengeReference());
        assertThat(realBinding.digest()).isNotEqualTo(syntheticBinding.digest());
        assertThat(realBinding.rateLimitDigest()).isEqualTo(syntheticBinding.rateLimitDigest());
        assertThat(realBinding.digest()).isNotEqualTo(realBinding.rateLimitDigest());
        assertThat(real.delivery()).isNotNull();
        assertThat(synthetic.delivery()).isNull();

        for (int i = 0; i < 3; i++) {
            assertThat(recoveryIssuer.issueSyntheticRecovery(OtpPurpose.FORGOT_PASSWORD, lower, context)
                    .challengeReference()).isEqualTo(synthetic.challengeReference());
        }
        assertError(() -> recoveryIssuer.issueRecovery(owner.getId(), OtpPurpose.FORGOT_PASSWORD, EMAIL, upper, context),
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
            issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(users, owner.getId()),
                context);
        }
        for (int i = 5; i < 30; i++) {
            assertError(() -> issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(users, owner.getId()),
                context), "RATE_LIMIT_EXCEEDED", 429);
        }
        clearInvocations(configuration, challenges, email);
        assertError(() -> issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(users, owner.getId()),
                context), "RATE_LIMIT_EXCEEDED", 429);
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
            assertThatThrownBy(() -> recoveryIssuer.resendSyntheticRecovery(UUID.randomUUID(),
                    OtpPurpose.FORGOT_PASSWORD, context))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Invalid OTP challenge");
        }
        clearInvocations(configuration, challenges, email);
        assertError(() -> recoveryIssuer.resendSyntheticRecovery(UUID.randomUUID(),
                OtpPurpose.FORGOT_PASSWORD, context), "RATE_LIMIT_EXCEEDED", 429);
        verifyNoInteractions(configuration, challenges, email);
    }

    @Test
    void stalePreliminaryReadCannotAuthorizeImplicitRotation() {
        UserAccount owner = owner("race-" + UUID.randomUUID());
        var context = new OtpRequestContext("192.0.2.65");
        var initial = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(users, owner.getId()),
                context);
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
        assertError(() -> issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(users, owner.getId()),
                context),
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
        var initial = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(users, owner.getId()),
                context);
        jdbc.sql("DELETE FROM bank_configuration WHERE id = 1").update();
        clearInvocations(email);
        assertError(() -> issuer.resendLogin(owner.getId(), initial.challengeReference(), context),
                "OTP_POLICY_UNAVAILABLE", 503);
        assertError(() -> verifier.verifyOwned(owner.getId(), initial.challengeReference(), OtpPurpose.LOGIN,
                initial.delivery().code(), context), "OTP_POLICY_UNAVAILABLE", 503);
        assertError(() -> issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(users, owner.getId()),
                context), "OTP_POLICY_UNAVAILABLE", 503);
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

    @Test
    void registrationVerificationReturnsCommittedMetadata()
            throws Exception {

        UUID reference = seedRegistration("004729");

        contractMvc.perform(
                        post(
                                "/api/v1/auth/challenges/{id}/verify",
                                reference
                        )
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                    {"code":"004729"}
                    """)
                )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.challengeId")
                        .value(reference.toString()))
                .andExpect(jsonPath("$.purpose")
                        .value("REGISTER_CUSTOMER"))
                .andExpect(jsonPath("$.status")
                        .value("VERIFIED"))
                .andExpect(jsonPath("$.expiresAt")
                        .value(NOW.plusSeconds(120).toString()))
                .andExpect(jsonPath("$.code").doesNotExist())
                .andExpect(jsonPath("$.targetEmail").doesNotExist())
                .andExpect(jsonPath("$.codeHash").doesNotExist())
                .andExpect(jsonPath("$.contextPayload").doesNotExist())
                .andExpect(header().string(
                        "Cache-Control",
                        "no-store"
                ));

        OtpChallenge stored = reload(reference);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(stored.getExpiresAt())
                .isEqualTo(NOW.plusSeconds(120));

        assertThat(stored.getContextPayload())
                .isNotNull();

        verifyNoInteractions(email);
    }

    @Test
    void failedHttpVerificationPreservesAttemptCounter()
            throws Exception {

        UUID reference = seedRegistration("004729");

        contractMvc.perform(
                        post(
                                "/api/v1/auth/challenges/{id}/verify",
                                reference
                        )
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                    {"code":"111111"}
                    """)
                )
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_OTP"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());

        OtpChallenge stored = reload(reference);

        assertThat(stored.getAttemptCount()).isEqualTo(1);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
    }

    @Test
    void loginChallengeCannotUseGenericVerification()
            throws Exception {

        UserAccount owner = owner(
                "generic-login-" + UUID.randomUUID()
        );

        var issued = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(users, owner.getId()),
                new OtpRequestContext("192.0.2.80")
        );

        String code = issued.delivery().code();

        contractMvc.perform(
                        post(
                                "/api/v1/auth/challenges/{id}/verify",
                                issued.challengeReference()
                        )
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"code\":\"" + code + "\"}")
                )
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_CHALLENGE"));

        OtpChallenge stored =
                reload(issued.challengeReference());

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(stored.getAttemptCount()).isZero();
    }

    @Test
    void unsupportedResendDoesNotModifyChallengeOrSendEmail()
            throws Exception {

        UUID reference = seedRegistration("004729");

        OtpChallenge before = reload(reference);

        clearInvocations(email);

        contractMvc.perform(
                        post(
                                "/api/v1/auth/challenges/{id}/resend",
                                reference
                        )
                )
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_CHALLENGE"));

        OtpChallenge after = reload(reference);

        assertThat(after.getCodeHash())
                .isEqualTo(before.getCodeHash());

        assertThat(after.getExpiresAt())
                .isEqualTo(before.getExpiresAt());

        assertThat(after.getLastCodeIssuedAt())
                .isEqualTo(before.getLastCodeIssuedAt());

        assertThat(after.getAttemptCount())
                .isEqualTo(before.getAttemptCount());

        verifyNoInteractions(email);
    }

    @Test
    void actualSecurityChainRejectsAnonymousChallengeRequests()
            throws Exception {

        UUID reference = seedRegistration("004729");

        securedMvc.perform(
                        post(
                                "/api/v1/auth/challenges/{id}/verify",
                                reference
                        )
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                    {"code":"004729"}
                    """)
                )
                .andExpect(status().isUnauthorized());

        securedMvc.perform(
                        post(
                                "/api/v1/auth/challenges/{id}/resend",
                                reference
                        )
                )
                .andExpect(status().isUnauthorized());

        assertThat(reload(reference).getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
    }

    @Test
    void actualSecurityChainRejectsAllAuthenticatedRoles()
            throws Exception {

        UUID reference = seedRegistration("004729");

        for (String role : List.of(
                "CUSTOMER",
                "MANAGER",
                "ADMIN"
        )) {
            securedMvc.perform(
                            post(
                                    "/api/v1/auth/challenges/{id}/verify",
                                    reference
                            )
                                    .with(user("test-user").roles(role))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("""
                        {"code":"004729"}
                        """)
                    )
                    .andExpect(status().isForbidden());

            securedMvc.perform(
                            post(
                                    "/api/v1/auth/challenges/{id}/resend",
                                    reference
                            )
                                    .with(user("test-user").roles(role))
                    )
                    .andExpect(status().isForbidden());
        }

        assertThat(reload(reference).getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
    }

    @Test
    void malformedChallengeIdentifiersAreRejectedBeforeLookup()
            throws Exception {

        clearInvocations(configuration, challenges, email);

        for (String reference : List.of(
                "invalid-uuid",
                "1-1-1-1-1",
                "12345678-1234-1234-1234-12345678901"
        )) {
            contractMvc.perform(post(
                            "/api/v1/auth/challenges/{challengeId}/verify",
                            reference
                    )
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                        {"code":"004729"}
                        """))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code")
                            .value("VALIDATION_FAILED"));

            contractMvc.perform(post(
                            "/api/v1/auth/challenges/{challengeId}/resend",
                            reference
                    ))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code")
                            .value("VALIDATION_FAILED"));
        }

        verifyNoInteractions(configuration, challenges, email);
    }

    @Test
    void invalidOtpRepresentationsAreRejectedBeforeLookup()
            throws Exception {

        UUID reference = UUID.randomUUID();

        clearInvocations(configuration, challenges, email);

        for (String body : List.of(
                "{}",
                "{\"code\":null}",
                "{\"code\":123456}",
                "{\"code\":true}",
                "{\"code\":[]}",
                "{\"code\":{}}",
                "{\"code\":\"\"}",
                "{\"code\":\"123 45\"}",
                "{\"code\":\" 123456\"}",
                "{\"code\":\"1234567890123\"}",
                "{\"code\":\"１２３４５６\"}",
                "{\"code\":\"sensitive-input-probe\"}"
        )) {
            var result = contractMvc.perform(post(
                            "/api/v1/auth/challenges/{challengeId}/verify",
                            reference
                    )
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code")
                            .value("VALIDATION_FAILED"))
                    .andReturn();

            assertThat(result.getResponse().getContentAsString())
                    .doesNotContain("sensitive-input-probe");
        }

        verifyNoInteractions(configuration, challenges, email);
    }

    @Test
    void malformedOrMissingRequestBodyIsRejected()
            throws Exception {

        UUID reference = UUID.randomUUID();

        clearInvocations(configuration, challenges, email);

        for (String body : List.of(
                "",
                "{",
                "{\"code\":"
        )) {
            contractMvc.perform(post(
                            "/api/v1/auth/challenges/{challengeId}/verify",
                            reference
                    )
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code")
                            .value("MALFORMED_REQUEST_BODY"));
        }

        verifyNoInteractions(configuration, challenges, email);
    }

    @Test
    void unknownChallengeReturnsSafeBusinessError()
            throws Exception {

        UUID reference = UUID.randomUUID();

        contractMvc.perform(post(
                        "/api/v1/auth/challenges/{challengeId}/verify",
                        reference
                )
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                    {"code":"004729"}
                    """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_CHALLENGE"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());

        verifyNoInteractions(email);
    }

    @Test
    void expiredRegistrationChallengeReturnsConflict()
            throws Exception {

        UUID reference = seedRegistration("004729");

        jdbc.sql("""
            UPDATE otp_challenge
            SET expires_at = :expiry
            WHERE challenge_reference = :reference
            """)
                .param("expiry",
                        java.sql.Timestamp.from(NOW.minusSeconds(1)))
                .param("reference", reference)
                .update();

        contractMvc.perform(post(
                        "/api/v1/auth/challenges/{challengeId}/verify",
                        reference
                )
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                    {"code":"004729"}
                    """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code")
                        .value("CHALLENGE_EXPIRED"));

        assertThat(reload(reference).getAttemptCount()).isZero();

        verifyNoInteractions(email);
    }

    @Test
    void exhaustedAttemptsPreventCorrectCodeVerification()
            throws Exception {

        UUID reference = seedRegistration("004729");

        for (int attempt = 1; attempt <= 3; attempt++) {
            contractMvc.perform(post(
                            "/api/v1/auth/challenges/{challengeId}/verify",
                            reference
                    )
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                        {"code":"111111"}
                        """))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code")
                            .value("INVALID_OTP"));

            assertThat(reload(reference).getAttemptCount())
                    .isEqualTo(attempt);
        }

        contractMvc.perform(post(
                        "/api/v1/auth/challenges/{challengeId}/verify",
                        reference
                )
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                    {"code":"004729"}
                    """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code")
                        .value("OTP_ATTEMPTS_EXCEEDED"));

        OtpChallenge stored = reload(reference);

        assertThat(stored.getAttemptCount()).isEqualTo(3);
        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        verifyNoInteractions(email);
    }

    @Test
    void missingPolicyReturnsServiceUnavailableAtHttpBoundary()
            throws Exception {

        UUID reference = seedRegistration("004729");

        jdbc.sql("DELETE FROM bank_configuration WHERE id = 1")
                .update();

        clearInvocations(challenges, email);

        contractMvc.perform(post(
                        "/api/v1/auth/challenges/{challengeId}/verify",
                        reference
                )
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                    {"code":"004729"}
                    """))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code")
                        .value("OTP_POLICY_UNAVAILABLE"));

        contractMvc.perform(post(
                        "/api/v1/auth/challenges/{challengeId}/resend",
                        reference
                ))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code")
                        .value("OTP_POLICY_UNAVAILABLE"));

        verifyNoInteractions(challenges, email);

        OtpChallenge stored = reload(reference);

        assertThat(stored.getAttemptCount()).isZero();
        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
    }

    @Test
    void forgedForwardingHeadersCannotBypassVerificationIpLimit()
            throws Exception {

        String transportIp = "192.0.2.101";

        for (int i = 0; i < 120; i++) {

            String forgedIp = "198.51.100." + (i + 1);

            contractMvc.perform(post(
                            "/api/v1/auth/challenges/{challengeId}/verify",
                            UUID.randomUUID()
                    )
                            .with(request -> {
                                request.setRemoteAddr(transportIp);
                                return request;
                            })
                            .header("X-Forwarded-For", forgedIp)
                            .header("Forwarded", "for=" + forgedIp)
                            .header("X-Real-IP", forgedIp)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                        {"code":"004729"}
                        """))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code")
                            .value("INVALID_CHALLENGE"));
        }

        clearInvocations(configuration, challenges, email);

        contractMvc.perform(post(
                        "/api/v1/auth/challenges/{challengeId}/verify",
                        UUID.randomUUID()
                )
                        .with(request -> {
                            request.setRemoteAddr(transportIp);
                            return request;
                        })
                        .header("X-Forwarded-For", "203.0.113.200")
                        .header("Forwarded", "for=203.0.113.200")
                        .header("X-Real-IP", "203.0.113.200")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                    {"code":"004729"}
                    """))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code")
                        .value("RATE_LIMIT_EXCEEDED"));

        verifyNoInteractions(configuration, challenges, email);
    }

    @Test
    void forgedForwardingHeadersCannotBypassResendIpLimit()
            throws Exception {

        String transportIp = "192.0.2.102";

        for (int i = 0; i < 30; i++) {

            String forgedIp = "198.51.100." + (i + 1);

            contractMvc.perform(post(
                            "/api/v1/auth/challenges/{challengeId}/resend",
                            UUID.randomUUID()
                    )
                            .with(request -> {
                                request.setRemoteAddr(transportIp);
                                return request;
                            })
                            .header("X-Forwarded-For", forgedIp)
                            .header("Forwarded", "for=" + forgedIp)
                            .header("X-Real-IP", forgedIp))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code")
                            .value("INVALID_CHALLENGE"));
        }

        clearInvocations(configuration, challenges, email);

        contractMvc.perform(post(
                        "/api/v1/auth/challenges/{challengeId}/resend",
                        UUID.randomUUID()
                )
                        .with(request -> {
                            request.setRemoteAddr(transportIp);
                            return request;
                        })
                        .header("X-Forwarded-For", "203.0.113.201")
                        .header("Forwarded", "for=203.0.113.201")
                        .header("X-Real-IP", "203.0.113.201"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code")
                        .value("RATE_LIMIT_EXCEEDED"));

        verifyNoInteractions(configuration, challenges, email);
    }

    @Test
    void registrationVerificationChargesEachApplicableScopeExactlyOnce()
            throws Exception {

        UUID reference = seedRegistration("004729");

        String transportIp = "192.0.2.103";

        String identity = "registration:"
                + reload(reference).getTargetEmail()
                .strip()
                .toLowerCase(java.util.Locale.ROOT);

        Counter ipCounter = new Counter(
                Scope.VERIFY_IP,
                transportIp
        );

        Counter challengeCounter = new Counter(
                Scope.VERIFY_CHALLENGE,
                reference.toString()
        );

        Counter identityCounter = new Counter(
                Scope.VERIFY_IDENTITY,
                identity
        );

        for (int i = 0; i < 119; i++) {
            limiter.enforce(List.of(ipCounter));
        }

        for (int i = 0; i < 9; i++) {
            limiter.enforce(List.of(challengeCounter));
        }

        for (int i = 0; i < 19; i++) {
            limiter.enforce(List.of(identityCounter));
        }

        contractMvc.perform(post(
                        "/api/v1/auth/challenges/{challengeId}/verify",
                        reference
                )
                        .with(request -> {
                            request.setRemoteAddr(transportIp);
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                    {"code":"004729"}
                    """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status")
                        .value("VERIFIED"));

        for (Counter counter : List.of(
                ipCounter,
                challengeCounter,
                identityCounter
        )) {
            assertError(
                    () -> limiter.enforce(List.of(counter)),
                    "RATE_LIMIT_EXCEEDED",
                    429
            );
        }

        OtpChallenge stored = reload(reference);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(stored.getAttemptCount()).isZero();

        assertThat(stored.getExpiresAt())
                .isEqualTo(NOW.plusSeconds(120));

        verifyNoInteractions(email);
    }

    @Test
    void unsupportedResendStillEnforcesChallengeQuota()
            throws Exception {

        UUID reference = seedRegistration("004729");

        OtpChallenge before = reload(reference);

        for (int i = 0; i < 4; i++) {

            String transportIp = "192.0.2." + (110 + i);

            var result = contractMvc.perform(post(
                    "/api/v1/auth/challenges/{challengeId}/resend",
                    reference
            )
                    .with(request -> {
                        request.setRemoteAddr(transportIp);
                        return request;
                    }));

            if (i < 3) {

                result.andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code")
                                .value("INVALID_CHALLENGE"));

            } else {

                result.andExpect(status().isTooManyRequests())
                        .andExpect(jsonPath("$.code")
                                .value("RATE_LIMIT_EXCEEDED"));
            }
        }

        OtpChallenge after = reload(reference);

        assertThat(after.getCodeHash())
                .isEqualTo(before.getCodeHash());

        assertThat(after.getLastCodeIssuedAt())
                .isEqualTo(before.getLastCodeIssuedAt());

        assertThat(after.getExpiresAt())
                .isEqualTo(before.getExpiresAt());

        assertThat(after.getAttemptCount())
                .isEqualTo(before.getAttemptCount());

        assertThat(after.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        verifyNoInteractions(email);
    }

    @Test
    void invalidTransportIpCannotBeReplacedByForwardingHeaders()
            throws Exception {

        UUID reference = seedRegistration("004729");

        clearInvocations(configuration, challenges, email);

        contractMvc.perform(post(
                        "/api/v1/auth/challenges/{challengeId}/verify",
                        reference
                )
                        .with(request -> {
                            request.setRemoteAddr("0.0.0.0");
                            return request;
                        })
                        .header("X-Forwarded-For", "198.51.100.10")
                        .header("Forwarded", "for=198.51.100.10")
                        .header("X-Real-IP", "198.51.100.10")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                    {"code":"004729"}
                    """))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code")
                        .value("OTP_CLIENT_IP_UNAVAILABLE"));

        contractMvc.perform(post(
                        "/api/v1/auth/challenges/{challengeId}/resend",
                        reference
                )
                        .with(request -> {
                            request.setRemoteAddr("0.0.0.0");
                            return request;
                        })
                        .header("X-Forwarded-For", "198.51.100.10")
                        .header("Forwarded", "for=198.51.100.10"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code")
                        .value("OTP_CLIENT_IP_UNAVAILABLE"));

        verifyNoInteractions(configuration, challenges, email);

        OtpChallenge stored = reload(reference);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(stored.getAttemptCount()).isZero();
    }

    @Test
    void actualRedisTimeoutFailsClosedAtHttpBoundary()
            throws Exception {

        UUID reference = seedRegistration("004729");

        OtpChallenge before = reload(reference);

        clearInvocations(configuration, challenges, email);

        try {

            var pause = redisContainer.execInContainer(
                    "redis-cli",
                    "CLIENT",
                    "PAUSE",
                    "15000",
                    "ALL"
            );

            assertThat(pause.getExitCode()).isZero();

            assertThat(pause.getStdout().trim())
                    .isEqualTo("OK");

            contractMvc.perform(post(
                            "/api/v1/auth/challenges/{challengeId}/verify",
                            reference
                    )
                            .with(request -> {
                                request.setRemoteAddr("192.0.2.104");
                                return request;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                        {"code":"004729"}
                        """))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code")
                            .value("OTP_RATE_LIMIT_UNAVAILABLE"));

            contractMvc.perform(post(
                            "/api/v1/auth/challenges/{challengeId}/resend",
                            reference
                    )
                            .with(request -> {
                                request.setRemoteAddr("192.0.2.104");
                                return request;
                            }))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code")
                            .value("OTP_RATE_LIMIT_UNAVAILABLE"));

            verifyNoInteractions(configuration, challenges, email);

        } finally {

            var unpause = redisContainer.execInContainer(
                    "redis-cli",
                    "CLIENT",
                    "UNPAUSE"
            );

            assertThat(unpause.getExitCode()).isZero();
        }

        OtpChallenge after = reload(reference);

        assertThat(after.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(after.getAttemptCount())
                .isEqualTo(before.getAttemptCount());

        assertThat(after.getCodeHash())
                .isEqualTo(before.getCodeHash());

        assertThat(after.getExpiresAt())
                .isEqualTo(before.getExpiresAt());

        assertThat(after.getLastCodeIssuedAt())
                .isEqualTo(before.getLastCodeIssuedAt());
    }

    @Test
    void genericChallengeApiRejectsEveryNonRegistrationPurpose(@Autowired EmployeeRepository employees)
            throws Exception {

        for (OtpPurpose purpose : OtpPurpose.values()) {

            if (purpose == OtpPurpose.REGISTER_CUSTOMER) {
                continue;
            }

            var employee = purpose.isEmployeeRecovery()
                    ? EmployeeRecoveryChallengeFixture.create(purpose, NOW.minusSeconds(3600), users, employees, limiter)
                    : null;
            UserAccount owner = employee == null ? owner("isolation-" + UUID.randomUUID()) : employee.owner();
            String code = employee == null ? "004729" : EmployeeRecoveryChallengeFixture.CODE;
            UUID reference = UUID.randomUUID();

            boolean bound = purpose.isProvisioningStepUp() || purpose.isCustomerBoundAction();
            OtpChallenge challenge = OtpChallenge.create(
                    reference,
                    owner,
                    purpose,
                    employee == null ? EMAIL : employee.email(),
                    employee == null ? OtpIssuanceTestSupport.context(owner, purpose) : employee.context(),
                    hasher.hash(reference, purpose, code),
                    bound ? "a".repeat(64) : null,
                    bound ? "b".repeat(64) : null,
                    NOW.plusSeconds(300),
                    NOW.minusSeconds(30)
            );

            challenges.saveAndFlush(challenge);
            OtpChallenge before = reload(reference);

            assertGenericChallengeRejected(reference, "198.51.100." + (purpose.ordinal() + 1), code);
            if (bound) {
                assertThat(verifier.verifyOwned(owner.getId(), reference, purpose, "004729",
                        new OtpRequestContext("192.0.2.89"))).isEqualTo(OtpVerificationOutcome.INVALID_CHALLENGE);
            }

            assertChallengeRemainsUnchanged(before);
        }

        for (OtpPurpose purpose : List.of(
                OtpPurpose.FORGOT_USER_ID,
                OtpPurpose.FORGOT_PASSWORD
        )) {

            UUID reference = UUID.randomUUID();

            OtpChallenge synthetic = OtpChallenge.create(
                    reference,
                    null,
                    purpose,
                    null,
                    OtpIssuanceTestSupport.context(null, purpose),
                    hasher.hash(reference, purpose, "004729"),
                    null,
                    null,
                    NOW.plusSeconds(300),
                    NOW.minusSeconds(30)
            );

            challenges.saveAndFlush(synthetic);

            assertGenericChallengeRejected(reference, "203.0.113." + (purpose.ordinal() + 1));

            assertChallengeRemainsUnchanged(synthetic);

            assertThat(reload(reference).isSynthetic()).isTrue();
        }

        verifyNoInteractions(email);
    }

    @Test
    void concurrentRegistrationVerificationAllowsOnlyOneSuccess()
            throws Exception {

        UUID reference = seedRegistration("004729");

        List<MvcResult> results = concurrentVerifications(
                reference,
                "004729",
                2,
                "192.0.2.122"
        );

        assertThat(results)
                .extracting(result ->
                        result.getResponse().getStatus())
                .containsExactlyInAnyOrder(200, 400);

        for (MvcResult result : results) {

            String body = result.getResponse()
                    .getContentAsString();

            if (result.getResponse().getStatus() == 200) {

                assertThat(body)
                        .contains("VERIFIED")
                        .contains(reference.toString());

            } else {

                assertThat(body)
                        .contains("INVALID_CHALLENGE");
            }
        }

        OtpChallenge stored = reload(reference);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(stored.getAttemptCount()).isZero();

        assertThat(stored.getVerifiedAt()).isEqualTo(NOW);

        assertThat(stored.getExpiresAt())
                .isEqualTo(NOW.plusSeconds(120));

        assertThat(countChallengeAudit(
                stored,
                "OTP_CHALLENGE_VERIFIED"
        )).isEqualTo(1L);

        verifyNoInteractions(email);
    }

    @Test
    void concurrentHttpFailuresCannotExceedAttemptLimit()
            throws Exception {

        UUID reference = seedRegistration("004729");

        List<MvcResult> results = concurrentVerifications(
                reference,
                "111111",
                5,
                "192.0.2.123"
        );

        assertThat(results)
                .extracting(result ->
                        result.getResponse().getStatus())
                .containsExactlyInAnyOrder(
                        400, 400, 400, 409, 409
                );

        for (MvcResult result : results) {

            String body = result.getResponse()
                    .getContentAsString();

            if (result.getResponse().getStatus() == 400) {

                assertThat(body).contains("INVALID_OTP");

            } else {

                assertThat(body)
                        .contains("OTP_ATTEMPTS_EXCEEDED");
            }
        }

        OtpChallenge stored = reload(reference);

        assertThat(stored.getAttemptCount()).isEqualTo(3);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(stored.getVerifiedAt()).isNull();

        assertThat(countChallengeAudit(
                stored,
                "OTP_VERIFICATION_FAILED"
        )).isEqualTo(3L);

        verifyNoInteractions(email);
    }

    @Test
    void verifiedAndConsumedRegistrationChallengesRejectReplay()
            throws Exception {

        UUID reference = seedRegistration("004729");

        contractMvc.perform(post(
                        "/api/v1/auth/challenges/{challengeId}/verify",
                        reference
                )
                        .with(request -> {
                            request.setRemoteAddr("192.0.2.124");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                    {"code":"004729"}
                    """))
                .andExpect(status().isOk());

        OtpChallenge verified = reload(reference);

        assertGenericChallengeRejected(reference);

        assertChallengeRemainsUnchanged(verified);

        // Prepare consumed state without invoking
        // a registration workflow that does not exist yet.
        verified.markConsumed(NOW);

        challenges.saveAndFlush(verified);

        OtpChallenge consumed = reload(reference);

        assertGenericChallengeRejected(reference);

        assertChallengeRemainsUnchanged(consumed);

        assertThat(consumed.getStatus())
                .isEqualTo(OtpChallengeStatus.CONSUMED);

        assertThat(consumed.getContextPayload()).isNull();

        assertThat(countChallengeAudit(
                consumed,
                "OTP_CHALLENGE_VERIFIED"
        )).isEqualTo(1L);

        verifyNoInteractions(email);
    }

    private List<MvcResult> concurrentVerifications(
            UUID reference,
            String code,
            int requestCount,
            String transportIp
    ) throws Exception {

        CountDownLatch ready =
                new CountDownLatch(requestCount);

        CountDownLatch start =
                new CountDownLatch(1);

        try (var executor =
                     Executors.newFixedThreadPool(requestCount)) {

            List<Future<MvcResult>> futures =
                    new ArrayList<>();

            try {

                for (int i = 0; i < requestCount; i++) {

                    futures.add(executor.submit(() -> {

                        ready.countDown();

                        if (!start.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "Concurrent verification start timed out"
                            );
                        }

                        return contractMvc.perform(post(
                                        "/api/v1/auth/challenges/{challengeId}/verify",
                                        reference
                                )
                                        .with(request -> {
                                            request.setRemoteAddr(transportIp);
                                            return request;
                                        })
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("""
                                    {"code":"%s"}
                                    """.formatted(code)))
                                .andReturn();
                    }));
                }

                assertThat(ready.await(10, TimeUnit.SECONDS))
                        .isTrue();

                start.countDown();

                List<MvcResult> results = new ArrayList<>();

                for (Future<MvcResult> future : futures) {

                    results.add(
                            future.get(30, TimeUnit.SECONDS)
                    );
                }

                return results;

            } finally {
                start.countDown();
            }
        }
    }

    private long countChallengeAudit(
            OtpChallenge challenge,
            String action
    ) {

        return jdbc.sql("""
            SELECT COUNT(*)
            FROM audit_log
            WHERE entity_type = 'OTP_CHALLENGE'
              AND entity_id = :entityId
              AND action = :action
            """)
                .param("entityId", challenge.getId().toString())
                .param("action", action)
                .query(Long.class)
                .single();
    }

    private void assertGenericChallengeRejected(UUID reference)
            throws Exception {
        assertGenericChallengeRejected(reference, "192.0.2.121");
    }

    private void assertGenericChallengeRejected(UUID reference, String transportIp)
            throws Exception {
        assertGenericChallengeRejected(reference, transportIp, "004729");
    }

    private void assertGenericChallengeRejected(UUID reference, String transportIp, String code) throws Exception {
        contractMvc.perform(post(
                        "/api/v1/auth/challenges/{challengeId}/verify",
                        reference
                )
                        .with(request -> {
                            request.setRemoteAddr(transportIp);
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                    {"code":"%s"}
                    """.formatted(code)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_CHALLENGE"));

        contractMvc.perform(post(
                        "/api/v1/auth/challenges/{challengeId}/resend",
                        reference
                )
                        .with(request -> {
                            request.setRemoteAddr(transportIp);
                            return request;
                        }))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_CHALLENGE"));
    }

    private void assertChallengeRemainsUnchanged(OtpChallenge before) {

        OtpChallenge after = reload(
                before.getChallengeReference()
        );

        assertThat(after.getStatus())
                .isEqualTo(before.getStatus());

        assertThat(after.getAttemptCount())
                .isEqualTo(before.getAttemptCount());

        assertThat(after.getCodeHash())
                .isEqualTo(before.getCodeHash());

        assertThat(after.getExpiresAt())
                .isEqualTo(before.getExpiresAt());

        assertThat(after.getLastCodeIssuedAt())
                .isEqualTo(before.getLastCodeIssuedAt());

        assertThat(after.getVerifiedAt())
                .isEqualTo(before.getVerifiedAt());

        assertThat(after.getConsumedAt())
                .isEqualTo(before.getConsumedAt());

        assertThat(after.getContextPayload())
                .isEqualTo(before.getContextPayload());
    }

    private UUID seedRegistration(String code) {

        UUID reference = UUID.randomUUID();

        challenges.saveAndFlush(
                OtpChallenge.create(
                        reference,
                        null,
                        OtpPurpose.REGISTER_CUSTOMER,
                        "registration-" + reference
                                + "@example.com",
                        Map.of(
                                "loginId",
                                "pending-" + reference
                        ),
                        hasher.hash(
                                reference,
                                OtpPurpose.REGISTER_CUSTOMER,
                                code
                        ),
                        null,
                        null,
                        NOW.plusSeconds(300),
                        NOW.minusSeconds(30)
                )
        );

        return reference;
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
