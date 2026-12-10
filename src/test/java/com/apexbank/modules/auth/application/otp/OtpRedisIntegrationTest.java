
package com.apexbank.modules.auth.application.otp;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.redis.RedisStringStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
})
@ActiveProfiles("test")
@Import({
        TestcontainersConfiguration.class,
        OtpRedisIntegrationTest.RedisTestConfig.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OtpRedisIntegrationTest {

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver loginEmailResolver;

    @org.junit.jupiter.api.BeforeEach
    void configureLoginDestinationFixture() {
        org.mockito.Mockito.when(loginEmailResolver.resolve(org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.Optional.of(EMAIL));
    }


    @org.junit.jupiter.api.BeforeEach
    void configureRecoveryBinding() {
        org.mockito.Mockito.doAnswer(invocation ->
                OtpIssuanceTestSupport.digest(
                        invocation.getArgument(0, String.class))
        ).when(verificationRateLimiter)
                .recoveryIdentityDigest(
                        org.mockito.ArgumentMatchers.anyString());
    }


    private static final OtpRequestContext REQUEST_CONTEXT =
            new OtpRequestContext("192.0.2.10");

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private OtpPolicyResolver verificationPolicyResolver;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter
            verificationRateLimiter;

    @org.junit.jupiter.api.BeforeEach
    void configureVerificationDependencies() {
        org.mockito.Mockito.doReturn(POLICY)
                .when(verificationPolicyResolver).resolve();
    }


    private static final Instant NOW =
            Instant.parse("2026-12-01T10:00:00Z");

    private static final String EMAIL =
            "customer@example.com";

    private static final String CODE = "004729";

    private static final String REPLACEMENT = "835162";

    private static final String WRONG_CODE = "123456";

    private static final String PREFIX =
            "apexbank:otp:active:";

    private static final OtpPolicy POLICY =
            new OtpPolicy(
                    6,
                    Duration.ofMinutes(5),
                    3,
                    Duration.ofMinutes(2),
                    Duration.ofSeconds(60)
            );

    @Autowired
    private OtpChallengeIssuer issuer;

    @Autowired
    private RecoveryOtpIssuer recoveryIssuer;

    @Autowired
    private OtpChallengeVerifier verifier;

    @Autowired
    private OtpChallengeRepository repository;

    @Autowired
    private UserAccountRepository userAccountRepository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private JdbcClient jdbcClient;

    @MockitoSpyBean
    private RedisStringStore redisStringStore;

    @MockitoSpyBean
    private HmacOtpCodeHasher hasher;

    @MockitoSpyBean
    private SecureRandomOtpGenerator generator;

    @MockitoBean
    private EmailSender emailSender;

    // Initial caching and cooldown reuse

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {
                    "LOGIN",
                    "FORGOT_USER_ID",
                    "FORGOT_PASSWORD"
            }
    )
    void cachesCommittedChallengeBeforeEmailWithoutExtendingReuseTtl(
            OtpPurpose purpose
    ) {
        UserAccount owner = createOwner();

        doReturn(CODE)
                .when(generator)
                .generate(POLICY.length());

        doAnswer(invocation -> {
            assertOutsideTransaction();

            String cacheKey = invocation.getArgument(0);
            String value = invocation.getArgument(1);
            Duration ttl = invocation.getArgument(2);

            UUID reference = UUID.fromString(
                    cacheKey.substring(PREFIX.length())
            );

            OtpChallenge stored = reload(reference);

            assertThat(value)
                    .isEqualTo(cacheValue(stored));

            assertThat(ttl)
                    .isEqualTo(Duration.between(
                            NOW,
                            stored.getExpiresAt()
                    ));

            assertAudit(stored, "OTP_CHALLENGE_ISSUED");

            return invocation.callRealMethod();

        }).when(redisStringStore).set(
                anyString(),
                anyString(),
                any(Duration.class)
        );

        // Cache publication must precede SMTP submission.
        doAnswer(invocation -> {
            assertOutsideTransaction();

            UUID reference = jdbcClient.sql("""
                    SELECT challenge_reference
                    FROM otp_challenge
                    WHERE user_account_id = :ownerId
                      AND purpose = :purpose
                    """)
                    .param("ownerId", owner.getId())
                    .param("purpose", purpose.name())
                    .query(UUID.class)
                    .single();

            OtpChallenge stored = reload(reference);

            assertThat(redisStringStore.get(key(reference)))
                    .contains(cacheValue(stored));

            return null;

        }).when(emailSender).send(
                anyString(),
                anyString(),
                anyString()
        );

        var issued = issue(owner.getId(), purpose);

        OtpChallenge stored = reload(
                issued.challengeReference()
        );

        assertCached(stored);

        var reused = issue(owner.getId(), purpose);

        assertThat(reused.challengeReference())
                .isEqualTo(issued.challengeReference());

        assertThat(reused.delivery()).isNull();

        verify(redisStringStore, times(1)).set(
                eq(key(issued.challengeReference())),
                anyString(),
                any(Duration.class)
        );

        verify(emailSender, times(1)).send(
                anyString(),
                anyString(),
                anyString()
        );
    }

    // Synthetic challenge caching

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {
                    "FORGOT_USER_ID",
                    "FORGOT_PASSWORD"
            }
    )
    void cachesSyntheticIssuanceAndRotationWithoutEmail(
            OtpPurpose purpose
    ) {
        var issued = recoveryIssuer.issueSyntheticRecovery(
                purpose,
                OtpIssuanceTestSupport.identifier(null, purpose),
                REQUEST_CONTEXT
        );

        OtpChallenge initial = reload(
                issued.challengeReference()
        );

        assertThat(initial.isSynthetic()).isTrue();

        assertCached(initial);

        OtpChallenge older = seed(
                null,
                purpose
        );

        cacheFixture(older);

        recoveryIssuer.resendSyntheticRecovery(
                older.getChallengeReference(),
                purpose,
                REQUEST_CONTEXT
        );

        OtpChallenge rotated = reload(
                older.getChallengeReference()
        );

        assertThat(rotated.getCodeHash())
                .isNotEqualTo(older.getCodeHash());

        assertThat(rotated.getLastCodeIssuedAt())
                .isEqualTo(NOW);

        assertThat(rotated.getExpiresAt())
                .isEqualTo(older.getExpiresAt());

        assertCached(rotated);

        verifyNoInteractions(emailSender);
    }

    // Replacement cache publication

    @Test
    void replacesCachedVerifierAfterCommittedRealRotation() {
        UserAccount owner = createOwner();

        OtpChallenge original = seed(
                owner,
                OtpPurpose.LOGIN
        );

        cacheFixture(original);

        doReturn(REPLACEMENT)
                .when(generator)
                .generate(POLICY.length());

        var result = issuer.resendLogin(
                owner.getId(),
                original.getChallengeReference(),
                REQUEST_CONTEXT
        );

        OtpChallenge rotated = reload(
                result.challengeReference()
        );

        assertThat(rotated.getCodeHash())
                .isNotEqualTo(original.getCodeHash());

        assertThat(rotated.getExpiresAt())
                .isEqualTo(original.getExpiresAt());

        assertThat(redisStringStore.get(
                key(rotated.getChallengeReference())
        )).contains(cacheValue(rotated));

        assertCached(rotated);

        assertAudit(rotated, "OTP_CHALLENGE_RESENT");
    }

    // Current cache hit

    @Test
    void evaluatesCurrentCachedVerifierOutsideTransactionAndInvalidatesAfterCommit() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN
        );

        cacheFixture(challenge);

        UUID reference = challenge.getChallengeReference();

        String cacheKey = key(reference);

        clearInvocations(redisStringStore, hasher);

        doAnswer(invocation -> {
            assertOutsideTransaction();
            return invocation.callRealMethod();

        }).when(redisStringStore).get(cacheKey);

        doAnswer(invocation -> {
            assertOutsideTransaction();
            return invocation.callRealMethod();

        }).when(hasher).matches(
                eq(reference),
                eq(OtpPurpose.LOGIN),
                eq(CODE),
                eq(challenge.getCodeHash())
        );

        doAnswer(invocation -> {
            assertOutsideTransaction();

            OtpChallenge stored = reload(reference);

            assertThat(stored.getStatus())
                    .isEqualTo(OtpChallengeStatus.VERIFIED);

            assertAudit(stored, "OTP_CHALLENGE_VERIFIED");

            return invocation.callRealMethod();

        }).when(redisStringStore).delete(cacheKey);

        assertThat(verifyLogin(owner, challenge, CODE))
                .isEqualTo(OtpVerificationOutcome.VERIFIED);

        verify(redisStringStore).get(cacheKey);

        verify(hasher, times(1)).matches(
                reference,
                OtpPurpose.LOGIN,
                CODE,
                challenge.getCodeHash()
        );

        verify(redisStringStore).delete(cacheKey);

        assertThat(redisStringStore.get(cacheKey))
                .isEmpty();
    }

    // Stale cache safety

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void staleCacheCannotOverrideCurrentPostgresqlVerifier(
            boolean submitCurrentCode
    ) {
        UserAccount owner = createOwner();

        OtpChallenge original = seed(
                owner,
                OtpPurpose.LOGIN
        );

        cacheFixture(original);

        UUID reference = original.getChallengeReference();

        String oldCacheValue = cacheValue(original);

        OtpChallenge rotated = reload(reference);

        rotated.rotateCode(
                hasher.hash(
                        reference,
                        OtpPurpose.LOGIN,
                        REPLACEMENT
                ),
                NOW.minusSeconds(10)
        );

        repository.saveAndFlush(rotated);

        // Redis deliberately still contains the old verifier.
        assertThat(redisStringStore.get(key(reference)))
                .contains(oldCacheValue);

        clearInvocations(redisStringStore);

        OtpVerificationOutcome outcome = verifyLogin(
                owner,
                rotated,
                submitCurrentCode ? REPLACEMENT : CODE
        );

        OtpChallenge stored = reload(reference);

        if (submitCurrentCode) {
            assertThat(outcome)
                    .isEqualTo(OtpVerificationOutcome.VERIFIED);

            assertThat(stored.getStatus())
                    .isEqualTo(OtpChallengeStatus.VERIFIED);

            assertThat(stored.getAttemptCount()).isZero();

        } else {
            assertThat(outcome)
                    .isEqualTo(OtpVerificationOutcome.INVALID_OTP);

            assertThat(stored.getStatus())
                    .isEqualTo(OtpChallengeStatus.PENDING);

            assertThat(stored.getAttemptCount())
                    .isEqualTo(1);
        }

        verify(redisStringStore).get(key(reference));
    }

    // Cache miss and Redis read failure

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void verifiesFromPostgresqlWhenRedisIsMissingOrUnavailable(
            boolean unavailable
    ) {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN
        );

        String cacheKey = key(
                challenge.getChallengeReference()
        );

        if (unavailable) {
            doThrow(new QueryTimeoutException(
                    "Test Redis read failure"
            )).when(redisStringStore).get(cacheKey);
        }

        assertThat(verifyLogin(owner, challenge, CODE))
                .isEqualTo(OtpVerificationOutcome.VERIFIED);

        assertThat(reload(challenge.getChallengeReference())
                .getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        verify(redisStringStore).get(cacheKey);
    }

    // Redis write failure

    @Test
    void redisWriteFailureDoesNotPreventCommittedIssuanceOrEmail() {
        UserAccount owner = createOwner();

        doReturn(CODE)
                .when(generator)
                .generate(POLICY.length());

        doThrow(new QueryTimeoutException(
                "Test Redis write failure"
        )).when(redisStringStore).set(
                anyString(),
                anyString(),
                any(Duration.class)
        );

        var issued = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
        );

        OtpChallenge stored = reload(
                issued.challengeReference()
        );

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertAudit(stored, "OTP_CHALLENGE_ISSUED");

        verify(redisStringStore).set(
                eq(key(issued.challengeReference())),
                eq(cacheValue(stored)),
                any(Duration.class)
        );

        verify(emailSender).send(
                eq(EMAIL),
                anyString(),
                anyString()
        );

        assertThat(verifyLogin(owner, stored, CODE))
                .isEqualTo(OtpVerificationOutcome.VERIFIED);
    }

    // Redis invalidation failure

    @Test
    void redisDeleteFailureCannotUndoVerificationOrPermitReplay() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN
        );

        cacheFixture(challenge);

        String cacheKey = key(
                challenge.getChallengeReference()
        );

        doThrow(new QueryTimeoutException(
                "Test Redis delete failure"
        )).when(redisStringStore).delete(cacheKey);

        assertThat(verifyLogin(owner, challenge, CODE))
                .isEqualTo(OtpVerificationOutcome.VERIFIED);

        verify(redisStringStore).delete(cacheKey);

        // Failed deletion leaves the cached verifier present.
        assertThat(redisStringStore.get(cacheKey))
                .contains(cacheValue(challenge));

        // PostgreSQL must reject replay regardless.
        assertThat(verifyLogin(owner, challenge, CODE))
                .isEqualTo(
                        OtpVerificationOutcome.INVALID_CHALLENGE
                );

        assertThat(reload(challenge.getChallengeReference())
                .getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);
    }

    // Attempt exhaustion

    @Test
    void invalidatesCacheWhenAttemptLimitIsReached() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN
        );

        cacheFixture(challenge);

        String cacheKey = key(
                challenge.getChallengeReference()
        );

        for (int attempt = 1;
             attempt <= POLICY.maxAttempts();
             attempt++) {

            assertThat(verifyLogin(
                    owner,
                    challenge,
                    WRONG_CODE
            )).isEqualTo(
                    OtpVerificationOutcome.INVALID_OTP
            );

            if (attempt < POLICY.maxAttempts()) {
                assertThat(redisStringStore.get(cacheKey))
                        .contains(cacheValue(challenge));
            }
        }

        assertThat(redisStringStore.get(cacheKey))
                .isEmpty();

        assertThat(reload(challenge.getChallengeReference())
                .getAttemptCount())
                .isEqualTo(POLICY.maxAttempts());

        assertThat(verifyLogin(owner, challenge, CODE))
                .isEqualTo(
                        OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED
                );
    }

    // Test helpers

    private UserAccount createOwner() {
        return userAccountRepository.saveAndFlush(
                UserAccount.create(
                        "otp-redis-" + UUID.randomUUID(),
                        "test-password-hash",
                        UserRole.CUSTOMER,
                        NOW.minusSeconds(3600)
                )
        );
    }

    private OtpChallenge seed(
            UserAccount owner,
            OtpPurpose purpose
    ) {
        UUID reference = UUID.randomUUID();

        Instant createdAt = NOW.minusSeconds(120);

        String hash = owner == null
                ? hasher.generateSyntheticVerifier()
                : hasher.hash(reference, purpose, CODE);

        return repository.saveAndFlush(
                OtpChallenge.create(
                        reference,
                        owner,
                        purpose,
                        owner == null ? null : EMAIL,
                        OtpIssuanceTestSupport.context(owner, purpose),
                        hash,
                        null,
                        null,
                        createdAt.plus(
                                POLICY.validityDuration()
                        ),
                        createdAt
                )
        );
    }

    private OtpChallenge reload(UUID reference) {
        return repository.findByChallengeReference(reference)
                .orElseThrow();
    }

    private OtpChallengeIssuer.IssuedChallenge issue(
            UUID ownerId,
            OtpPurpose purpose
    ) {
        if (purpose == OtpPurpose.LOGIN) {
            return issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, ownerId),
                REQUEST_CONTEXT
            );
        }

        return recoveryIssuer.issueRecovery(
                ownerId,
                purpose,
                EMAIL,
                OtpIssuanceTestSupport.identifier(ownerId, purpose),
                REQUEST_CONTEXT
        );
    }

    private OtpVerificationOutcome verifyLogin(
            UserAccount owner,
            OtpChallenge challenge,
            String code
    ) {
        return verifier.verifyOwned(
                owner.getId(),
                challenge.getChallengeReference(),
                OtpPurpose.LOGIN,
                code,
                REQUEST_CONTEXT
        );
    }

    private static String key(UUID reference) {
        return PREFIX + reference;
    }

    private static String cacheValue(
            OtpChallenge challenge
    ) {
        return challenge.getLastCodeIssuedAt()
                + "|" + challenge.getCodeHash();
    }

    private void cacheFixture(OtpChallenge challenge) {
        redisStringStore.set(
                key(challenge.getChallengeReference()),
                cacheValue(challenge),
                Duration.between(
                        NOW,
                        challenge.getExpiresAt()
                )
        );
    }

    private void assertCached(OtpChallenge challenge) {
        String cacheKey = key(
                challenge.getChallengeReference()
        );

        assertThat(redisStringStore.get(cacheKey))
                .contains(cacheValue(challenge));

        Long ttl = redisTemplate.getExpire(
                cacheKey,
                TimeUnit.MILLISECONDS
        );

        assertThat(ttl)
                .isPositive()
                .isLessThanOrEqualTo(
                        Duration.between(
                                NOW,
                                challenge.getExpiresAt()
                        ).toMillis()
                );
    }

    private void assertAudit(
            OtpChallenge challenge,
            String action
    ) {
        long count = jdbcClient.sql("""
                SELECT COUNT(*)
                FROM audit_log
                WHERE entity_id = :entityId
                  AND entity_type = 'OTP_CHALLENGE'
                  AND action = :action
                """)
                .param(
                        "entityId",
                        challenge.getId().toString()
                )
                .param("action", action)
                .query(Long.class)
                .single();

        assertThat(count).isEqualTo(1L);
    }

    private void assertOutsideTransaction() {
        assertThat(TransactionSynchronizationManager
                .isActualTransactionActive())
                .isFalse();

        assertThat(TransactionSynchronizationManager
                .isSynchronizationActive())
                .isFalse();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RedisTestConfig {

        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> redisContainer() {
            return new GenericContainer<>(
                    DockerImageName.parse(
                            "redis:7.4-alpine"
                    )
            ).withExposedPorts(6379);
        }

        @Bean
        @Primary
        Clock otpTestClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}
