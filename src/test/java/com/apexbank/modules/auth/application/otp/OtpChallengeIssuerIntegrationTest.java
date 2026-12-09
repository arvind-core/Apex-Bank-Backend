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
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.redis.RedisStringStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;


import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

@Import({
        TestcontainersConfiguration.class,
        OtpChallengeIssuerIntegrationTest.FixedClockConfig.class
})
@ActiveProfiles("test")
@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OtpChallengeIssuerIntegrationTest {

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
    void configureEffectivePolicy() {
        org.mockito.Mockito.doReturn(POLICY)
                .when(verificationPolicyResolver).resolve();
    }


    private static final Instant NOW =
            Instant.parse("2026-12-01T10:00:00Z");

    private static final String EMAIL =
            "customer@example.com";

    private static final OtpPolicy POLICY = new OtpPolicy(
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
    private OtpChallengeRepository repository;

    @Autowired
    private UserAccountRepository userAccountRepository;

    @Autowired
    private HmacOtpCodeHasher hasher;

    @MockitoSpyBean
    private SecureRandomOtpGenerator generator;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoBean
    private EmailSender emailSender;

    @MockitoBean
    private RedisStringStore redisStringStore;

    // Real challenge issuance

    @Test
    void issuesLoginChallengeAndPersistsBoundVerifier() {
        UUID ownerId = createOwner().getId();

        var issued = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, ownerId),
                REQUEST_CONTEXT
        );

        assertRealChallenge(
                issued,
                ownerId,
                OtpPurpose.LOGIN
        );
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {"FORGOT_USER_ID", "FORGOT_PASSWORD"}
    )
    void issuesRealRecoveryChallenge(OtpPurpose purpose) {
        UUID ownerId = createOwner().getId();

        var issued = recoveryIssuer.issueRecovery(
                ownerId,
                purpose,
                EMAIL,
                OtpIssuanceTestSupport.identifier(ownerId, purpose),
                REQUEST_CONTEXT
        );

        assertRealChallenge(issued, ownerId, purpose);
    }

    // Synthetic challenge issuance

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {"FORGOT_USER_ID", "FORGOT_PASSWORD"}
    )
    void issuesSyntheticRecoveryWithoutDelivery(OtpPurpose purpose) {
        var issued = recoveryIssuer.issueSyntheticRecovery(
                purpose,
                OtpIssuanceTestSupport.identifier(null, purpose),
                REQUEST_CONTEXT
        );

        assertThat(issued).isNotNull();
        assertThat(issued.challengeReference()).isNotNull();
        assertThat(issued.delivery()).isNull();

        OtpChallenge stored = reload(
                issued.challengeReference()
        );

        assertThat(stored.isSynthetic()).isTrue();
        assertThat(stored.getUserAccount()).isNull();
        assertThat(stored.getTargetEmail()).isNull();
        assertThat(stored.getPurpose()).isEqualTo(purpose);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(stored.getCodeHash())
                .matches("[0-9a-f]{64}");

        assertThat(stored.getAttemptCount()).isZero();

        assertThat(stored.getExpiresAt())
                .isEqualTo(NOW.plus(POLICY.validityDuration()));

        assertThat(issued.expiresAt())
                .isEqualTo(stored.getExpiresAt());
        assertThat(issued.codeChanged()).isTrue();
    }

    // Active challenge protection

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {
                    "LOGIN",
                    "FORGOT_USER_ID",
                    "FORGOT_PASSWORD"
            }
    )
    void reusesPendingChallengeWithinResendCooldown(
            OtpPurpose purpose
    ) {
        UserAccount owner = createOwner();

        UUID reference = UUID.randomUUID();

        Instant createdAt = NOW
                .minus(POLICY.resendCooldown())
                .plusSeconds(1);

        Instant attemptedAt = NOW.minusSeconds(5);

        Instant expiresAt = createdAt.plus(
                POLICY.validityDuration()
        );

        String originalHash = hasher.hash(
                reference,
                purpose,
                "004729"
        );

        OtpChallenge existing = OtpChallenge.create(
                reference,
                owner,
                purpose,
                EMAIL,
                OtpIssuanceTestSupport.context(owner, purpose),
                originalHash,
                null,
                null,
                expiresAt,
                createdAt
        );

        existing.recordFailedAttempt(attemptedAt);

        existing = repository.saveAndFlush(existing);

        var reused = purpose == OtpPurpose.LOGIN
                ? issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
        )
                : recoveryIssuer.issueRecovery(
                owner.getId(),
                purpose,
                EMAIL,
                OtpIssuanceTestSupport.identifier(owner.getId(), purpose),
                REQUEST_CONTEXT
        );

        assertThat(reused).isNotNull();

        assertThat(reused.challengeReference())
                .isEqualTo(reference);

        assertThat(reused.expiresAt())
                .isEqualTo(expiresAt);

        assertThat(reused.delivery()).isNull();

        assertThat(countChallenges(owner.getId()))
                .isEqualTo(1);

        OtpChallenge stored = reload(reference);

        assertThat(stored.getId()).isEqualTo(existing.getId());
        assertThat(stored.getCodeHash()).isEqualTo(originalHash);

        assertThat(stored.getLastCodeIssuedAt())
                .isEqualTo(createdAt);

        assertThat(stored.getUpdatedAt())
                .isEqualTo(attemptedAt);

        assertThat(stored.getCreatedAt()).isEqualTo(createdAt);
        assertThat(stored.getExpiresAt()).isEqualTo(expiresAt);
        assertThat(stored.getAttemptCount()).isEqualTo(1);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
    }

    @Test
    void rejectsIssuanceWhenActiveVerifiedChallengeExists() {
        UserAccount owner = createOwner();

        OtpChallenge existing = seedChallenge(
                owner,
                OtpChallengeStatus.VERIFIED,
                NOW.plusSeconds(60)
        );

        clearInvocations(generator);

        assertThatThrownBy(() -> issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class)
                .hasMessage(
                        "An active OTP challenge already exists"
                );

        verifyNoInteractions(generator);

        assertThat(countChallenges(owner.getId()))
                .isEqualTo(1);

        OtpChallenge unchanged = reload(
                existing.getChallengeReference()
        );

        assertThat(unchanged.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(unchanged.getCodeHash())
                .isEqualTo(existing.getCodeHash());

        assertThat(unchanged.getVerifiedAt())
                .isEqualTo(existing.getVerifiedAt());

        assertThat(unchanged.getExpiresAt())
                .isEqualTo(existing.getExpiresAt());

        assertThat(unchanged.getLastCodeIssuedAt())
                .isEqualTo(existing.getLastCodeIssuedAt());
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpChallengeStatus.class,
            names = {"PENDING", "VERIFIED"}
    )
    void permitsIssuanceAtPreviousChallengeExpiryBoundary(
            OtpChallengeStatus status
    ) {
        UserAccount owner = createOwner();

        OtpChallenge previous = seedChallenge(
                owner,
                status,
                NOW
        );

        var issued = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
        );

        assertRealChallenge(
                issued,
                owner.getId(),
                OtpPurpose.LOGIN
        );

        assertThat(issued.challengeReference())
                .isNotEqualTo(previous.getChallengeReference());

        assertThat(countChallenges(owner.getId())).isEqualTo(2);
    }

    @Test
    void permitsIssuanceAfterPreviousChallengeConsumption() {
        UserAccount owner = createOwner();

        seedChallenge(
                owner,
                OtpChallengeStatus.CONSUMED,
                NOW.plusSeconds(60)
        );

        var issued = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
        );

        assertRealChallenge(
                issued,
                owner.getId(),
                OtpPurpose.LOGIN
        );

        assertThat(countChallenges(owner.getId())).isEqualTo(2);
    }

    @Test
    void permitsIndependentChallengeForDifferentPurpose() {
        UserAccount owner = createOwner();

        seedChallenge(
                owner,
                OtpChallengeStatus.PENDING,
                NOW.plusSeconds(60)
        );

        var issued = recoveryIssuer.issueRecovery(
                owner.getId(),
                OtpPurpose.FORGOT_PASSWORD,
                EMAIL,
                OtpIssuanceTestSupport.identifier(owner.getId(), OtpPurpose.FORGOT_PASSWORD),
                REQUEST_CONTEXT
        );

        assertRealChallenge(
                issued,
                owner.getId(),
                OtpPurpose.FORGOT_PASSWORD
        );

        assertThat(countChallenges(owner.getId())).isEqualTo(2);
    }

    @Test
    void reusesChallengeWithoutGeneratingAnotherCodeOrAudit() {
        UUID ownerId = createOwner().getId();

        var original = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, ownerId),
                REQUEST_CONTEXT
        );

        OtpChallenge existing = reload(
                original.challengeReference()
        );

        clearInvocations(generator);

        var reused = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, ownerId),
                REQUEST_CONTEXT
        );

        verifyNoInteractions(generator);

        assertThat(reused.challengeReference())
                .isEqualTo(original.challengeReference());

        assertThat(reused.expiresAt())
                .isEqualTo(original.expiresAt());

        assertThat(reused.delivery()).isNull();

        assertThat(countChallenges(ownerId)).isEqualTo(1);

        assertThat(jdbcClient.sql("""
            SELECT action
            FROM audit_log
            WHERE entity_id = :entityId
              AND entity_type = 'OTP_CHALLENGE'
            """)
                .param("entityId", existing.getId().toString())
                .query(String.class)
                .list())
                .containsExactly("OTP_CHALLENGE_ISSUED");

        assertThat(original.codeChanged()).isTrue();
        assertThat(reused.codeChanged()).isFalse();
    }

    @Test
    void replacesChallengeWhenAuthoritativeDeliveryDestinationChanges() {
        UUID ownerId = createOwner().getId();
        var original = issuer.issueLogin(OtpIssuanceTestSupport.evidence(userAccountRepository, ownerId),
                REQUEST_CONTEXT);
        OtpChallenge before = reload(original.challengeReference());
        org.mockito.Mockito.when(loginEmailResolver.resolve(org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.Optional.of("different@example.com"));
        clearInvocations(generator);

        var replacement = issuer.issueLogin(OtpIssuanceTestSupport.evidence(userAccountRepository, ownerId),
                REQUEST_CONTEXT);
        assertThat(replacement.challengeReference()).isNotEqualTo(original.challengeReference());
        assertThat(repository.findByChallengeReference(original.challengeReference())).isEmpty();
        assertThat(reload(replacement.challengeReference()).getTargetEmail()).isEqualTo("different@example.com");
        assertThat(reload(replacement.challengeReference()).getCodeHash()).isNotEqualTo(before.getCodeHash());
        assertThat(countChallenges(ownerId)).isEqualTo(1);
        assertThat(jdbcClient.sql("""
                SELECT count(*) FROM audit_log WHERE entity_type = 'OTP_CHALLENGE'
                AND entity_id = :id AND action = 'LOGIN_CHALLENGE_INVALIDATED'
                """).param("id", before.getId().toString()).query(Long.class).single()).isEqualTo(1L);
        verify(generator).generate(POLICY.length());
    }

    @Test
    void rejectsReuseWhenAttemptLimitIsExhausted() {
        UserAccount owner = createOwner();

        Instant createdAt = NOW.minusSeconds(10);

        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                owner,
                OtpPurpose.LOGIN,
                EMAIL,
                LoginChallengeState.context(owner),
                "a".repeat(64),
                null,
                null,
                createdAt.plus(POLICY.validityDuration()),
                createdAt
        );

        for (int i = 0; i < POLICY.maxAttempts(); i++) {
            challenge.recordFailedAttempt(NOW.minusSeconds(1));
        }

        repository.saveAndFlush(challenge);

        clearInvocations(generator);

        assertThatThrownBy(() -> issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(generator);

        OtpChallenge stored = reload(
                challenge.getChallengeReference()
        );

        assertThat(stored.getAttemptCount())
                .isEqualTo(POLICY.maxAttempts());

        assertThat(stored.getCodeHash())
                .isEqualTo("a".repeat(64));

        assertThat(stored.getLastCodeIssuedAt())
                .isEqualTo(createdAt);

        assertThat(countChallenges(owner.getId()))
                .isEqualTo(1);
    }

    @Test
    void rejectsIssuanceWhenMultipleActiveChallengesExist() {
        UserAccount owner = createOwner();

        var first = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
        );

        OtpChallenge second = seedChallenge(
                owner,
                OtpChallengeStatus.PENDING,
                NOW.plusSeconds(60)
        );

        String firstHash = reload(
                first.challengeReference()
        ).getCodeHash();

        clearInvocations(generator);

        assertThatThrownBy(() -> issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class)
                .hasMessage("Multiple active OTP challenges exist");

        verifyNoInteractions(generator);

        assertThat(countChallenges(owner.getId()))
                .isEqualTo(2);

        assertThat(reload(first.challengeReference())
                .getCodeHash())
                .isEqualTo(firstHash);

        assertThat(reload(second.getChallengeReference())
                .getCodeHash())
                .isEqualTo(second.getCodeHash());
    }

    @ParameterizedTest
    @CsvSource({
            "LOGIN, 0",
            "LOGIN, 1",
            "FORGOT_USER_ID, 0",
            "FORGOT_USER_ID, 1",
            "FORGOT_PASSWORD, 0",
            "FORGOT_PASSWORD, 1"
    })
    void rotatesPendingChallengeWhenResendCooldownHasElapsed(
            OtpPurpose purpose,
            long secondsAfterCooldown
    ) {
        UserAccount owner = createOwner();

        UUID reference = UUID.randomUUID();

        String previousCode = "004729";
        String replacementCode = "835162";

        Instant createdAt = NOW.minusSeconds(180);

        Instant lastIssuedAt = NOW
                .minus(POLICY.resendCooldown())
                .minusSeconds(secondsAfterCooldown);

        Instant expiresAt = createdAt.plus(
                POLICY.validityDuration()
        );

        String previousHash = hasher.hash(
                reference,
                purpose,
                previousCode
        );

        OtpChallenge existing = OtpChallenge.create(
                reference,
                owner,
                purpose,
                EMAIL,
                OtpIssuanceTestSupport.context(owner, purpose),
                hasher.hash(reference, purpose, "123456"),
                null,
                null,
                expiresAt,
                createdAt
        );

        existing.rotateCode(previousHash, lastIssuedAt);

        existing.recordFailedAttempt(NOW.minusSeconds(1));

        existing = repository.saveAndFlush(existing);

        clearInvocations(generator);

        doReturn(replacementCode)
                .when(generator)
                .generate(POLICY.length());

        var rotated = purpose == OtpPurpose.LOGIN
                ? issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
        )
                : recoveryIssuer.issueRecovery(
                owner.getId(),
                purpose,
                EMAIL,
                OtpIssuanceTestSupport.identifier(owner.getId(), purpose),
                REQUEST_CONTEXT
        );

        verify(generator).generate(POLICY.length());

        assertThat(rotated.challengeReference())
                .isEqualTo(reference);

        assertThat(rotated.expiresAt())
                .isEqualTo(expiresAt);

        assertThat(rotated.delivery()).isNotNull();

        assertThat(rotated.delivery().targetEmail())
                .isEqualTo(EMAIL);

        assertThat(rotated.delivery().code())
                .isEqualTo(replacementCode);

        assertThat(countChallenges(owner.getId()))
                .isEqualTo(1);

        OtpChallenge stored = reload(reference);

        assertThat(stored.getId()).isEqualTo(existing.getId());

        assertThat(stored.getPurpose()).isEqualTo(purpose);

        assertThat(stored.getTargetEmail()).isEqualTo(EMAIL);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(stored.getAttemptCount()).isEqualTo(1);

        assertThat(stored.getCreatedAt()).isEqualTo(createdAt);
        assertThat(stored.getExpiresAt()).isEqualTo(expiresAt);

        assertThat(stored.getLastCodeIssuedAt()).isEqualTo(NOW);
        assertThat(stored.getUpdatedAt()).isEqualTo(NOW);

        assertThat(stored.getVerifiedAt()).isNull();
        assertThat(stored.getConsumedAt()).isNull();

        assertThat(stored.getCodeHash())
                .isNotEqualTo(previousHash)
                .isEqualTo(hasher.hash(
                        reference,
                        purpose,
                        replacementCode
                ));

        assertThat(hasher.matches(
                reference,
                purpose,
                previousCode,
                stored.getCodeHash()
        )).isFalse();

        assertThat(hasher.matches(
                reference,
                purpose,
                replacementCode,
                stored.getCodeHash()
        )).isTrue();

        assertThat(jdbcClient.sql("""
        SELECT action
        FROM audit_log
        WHERE entity_id = :entityId
          AND entity_type = 'OTP_CHALLENGE'
        """)
                .param("entityId", stored.getId().toString())
                .query(String.class)
                .list())
                .containsExactly("OTP_CHALLENGE_RESENT");
    }

    @Test
    void regeneratesReplacementCodeWhenCurrentCodeIsGenerated() {
        UserAccount owner = createOwner();

        UUID reference = UUID.randomUUID();

        String previousCode = "004729";
        String replacementCode = "835162";

        Instant createdAt = NOW.minusSeconds(120);
        Instant expiresAt = createdAt.plus(
                POLICY.validityDuration()
        );

        String previousHash = hasher.hash(
                reference,
                OtpPurpose.LOGIN,
                previousCode
        );

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                owner,
                OtpPurpose.LOGIN,
                EMAIL,
                LoginChallengeState.context(owner),
                previousHash,
                null,
                null,
                expiresAt,
                createdAt
        );

        challenge.recordFailedAttempt(NOW.minusSeconds(10));

        repository.saveAndFlush(challenge);

        clearInvocations(generator);

        doReturn(previousCode, replacementCode)
                .when(generator)
                .generate(POLICY.length());

        var rotated = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
        );

        verify(generator, times(2))
                .generate(POLICY.length());

        assertThat(rotated.challengeReference())
                .isEqualTo(reference);

        assertThat(rotated.delivery()).isNotNull();

        assertThat(rotated.delivery().code())
                .isEqualTo(replacementCode);

        OtpChallenge stored = reload(reference);

        assertThat(stored.getCodeHash())
                .isEqualTo(hasher.hash(
                        reference,
                        OtpPurpose.LOGIN,
                        replacementCode
                ))
                .isNotEqualTo(previousHash);

        assertThat(stored.getAttemptCount()).isEqualTo(1);
        assertThat(stored.getExpiresAt()).isEqualTo(expiresAt);
        assertThat(stored.getLastCodeIssuedAt()).isEqualTo(NOW);

        assertThat(countChallenges(owner.getId()))
                .isEqualTo(1);

        assertThat(jdbcClient.sql("""
            SELECT action
            FROM audit_log
            WHERE entity_id = :entityId
              AND entity_type = 'OTP_CHALLENGE'
            """)
                .param("entityId", stored.getId().toString())
                .query(String.class)
                .list())
                .containsExactly("OTP_CHALLENGE_RESENT");
    }

    @Test
    void rejectsRotationWhenReplacementGenerationLimitIsExhausted() {
        UserAccount owner = createOwner();

        UUID reference = UUID.randomUUID();

        String previousCode = "004729";

        Instant createdAt = NOW.minusSeconds(120);
        Instant attemptedAt = NOW.minusSeconds(10);
        Instant expiresAt = createdAt.plus(
                POLICY.validityDuration()
        );

        String previousHash = hasher.hash(
                reference,
                OtpPurpose.LOGIN,
                previousCode
        );

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                owner,
                OtpPurpose.LOGIN,
                EMAIL,
                LoginChallengeState.context(owner),
                previousHash,
                null,
                null,
                expiresAt,
                createdAt
        );

        challenge.recordFailedAttempt(attemptedAt);

        repository.saveAndFlush(challenge);

        clearInvocations(generator);

        doReturn(previousCode)
                .when(generator)
                .generate(POLICY.length());

        assertThatThrownBy(() -> issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class)
                .hasMessage(
                        "Unable to generate a distinct OTP replacement"
                );

        verify(generator, times(5))
                .generate(POLICY.length());

        OtpChallenge stored = reload(reference);

        assertThat(stored.getCodeHash())
                .isEqualTo(previousHash);

        assertThat(stored.getLastCodeIssuedAt())
                .isEqualTo(createdAt);

        assertThat(stored.getUpdatedAt())
                .isEqualTo(attemptedAt);

        assertThat(stored.getCreatedAt()).isEqualTo(createdAt);
        assertThat(stored.getExpiresAt()).isEqualTo(expiresAt);
        assertThat(stored.getAttemptCount()).isEqualTo(1);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(countChallenges(owner.getId()))
                .isEqualTo(1);

        assertThat(jdbcClient.sql("""
            SELECT action
            FROM audit_log
            WHERE entity_id = :entityId
              AND entity_type = 'OTP_CHALLENGE'
            """)
                .param("entityId", stored.getId().toString())
                .query(String.class)
                .list())
                .isEmpty();
    }

    // Explicit login resend

    @Test
    void explicitLoginResendReusesChallengeWithinCooldown() {
        UUID ownerId = createOwner().getId();

        var original = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, ownerId),
                REQUEST_CONTEXT
        );

        OtpChallenge before = reload(
                original.challengeReference()
        );

        clearInvocations(generator);

        var resent = issuer.resendLogin(
                ownerId,
                original.challengeReference(),
                REQUEST_CONTEXT
        );

        verifyNoInteractions(generator);

        assertThat(resent.challengeReference())
                .isEqualTo(original.challengeReference());

        assertThat(resent.expiresAt())
                .isEqualTo(original.expiresAt());

        assertThat(resent.delivery()).isNull();

        OtpChallenge after = reload(
                original.challengeReference()
        );

        assertThat(after.getCodeHash())
                .isEqualTo(before.getCodeHash());

        assertThat(after.getLastCodeIssuedAt())
                .isEqualTo(before.getLastCodeIssuedAt());

        assertThat(after.getUpdatedAt())
                .isEqualTo(before.getUpdatedAt());

        assertThat(countChallenges(ownerId)).isEqualTo(1);
        assertThat(resent.codeChanged()).isFalse();
    }

    @Test
    void explicitLoginResendRotatesChallengeAfterCooldown() {
        UserAccount owner = createOwner();

        UUID reference = UUID.randomUUID();

        Instant createdAt = NOW.minusSeconds(120);

        Instant expiresAt = createdAt.plus(
                POLICY.validityDuration()
        );

        String previousCode = "004729";
        String replacementCode = "835162";

        String previousHash = hasher.hash(
                reference,
                OtpPurpose.LOGIN,
                previousCode
        );

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                owner,
                OtpPurpose.LOGIN,
                EMAIL,
                LoginChallengeState.context(owner),
                previousHash,
                null,
                null,
                expiresAt,
                createdAt
        );

        challenge.recordFailedAttempt(
                NOW.minusSeconds(10)
        );

        repository.saveAndFlush(challenge);

        clearInvocations(generator);

        doReturn(replacementCode)
                .when(generator)
                .generate(POLICY.length());

        var resent = issuer.resendLogin(
                owner.getId(),
                reference,
                REQUEST_CONTEXT
        );

        verify(generator).generate(POLICY.length());

        assertThat(resent.challengeReference())
                .isEqualTo(reference);

        assertThat(resent.expiresAt())
                .isEqualTo(expiresAt);

        assertThat(resent.delivery()).isNotNull();

        assertThat(resent.delivery().targetEmail())
                .isEqualTo(EMAIL);

        assertThat(resent.delivery().code())
                .isEqualTo(replacementCode);

        OtpChallenge stored = reload(reference);

        assertThat(stored.getCodeHash())
                .isEqualTo(hasher.hash(
                        reference,
                        OtpPurpose.LOGIN,
                        replacementCode
                ))
                .isNotEqualTo(previousHash);

        assertThat(stored.getLastCodeIssuedAt())
                .isEqualTo(NOW);

        assertThat(stored.getAttemptCount()).isEqualTo(1);
        assertThat(stored.getExpiresAt()).isEqualTo(expiresAt);

        assertThat(countChallenges(owner.getId()))
                .isEqualTo(1);

        assertThat(resent.codeChanged()).isTrue();
    }

    @Test
    void explicitLoginResendRejectsUnknownChallenge() {
        UUID ownerId = createOwner().getId();

        clearInvocations(generator);

        assertThatThrownBy(() -> issuer.resendLogin(
                ownerId,
                UUID.randomUUID(),
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(generator);

        assertThat(countChallenges(ownerId)).isZero();
    }

    @Test
    void explicitLoginResendRejectsDifferentOwner() {
        UUID ownerId = createOwner().getId();
        UUID differentOwnerId = createOwner().getId();

        var original = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, ownerId),
                REQUEST_CONTEXT
        );

        OtpChallenge before = reload(
                original.challengeReference()
        );

        clearInvocations(generator);

        assertThatThrownBy(() -> issuer.resendLogin(
                differentOwnerId,
                original.challengeReference(),
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(generator);

        OtpChallenge after = reload(
                original.challengeReference()
        );

        assertThat(after.getCodeHash())
                .isEqualTo(before.getCodeHash());

        assertThat(after.getLastCodeIssuedAt())
                .isEqualTo(before.getLastCodeIssuedAt());

        assertThat(countChallenges(ownerId)).isEqualTo(1);

        assertThat(countChallenges(differentOwnerId))
                .isZero();
    }

    // Explicit recovery resend

    @ParameterizedTest
    @CsvSource({
            "FORGOT_USER_ID, 30, false",
            "FORGOT_USER_ID, 60, true",
            "FORGOT_USER_ID, 120, true",
            "FORGOT_PASSWORD, 30, false",
            "FORGOT_PASSWORD, 60, true",
            "FORGOT_PASSWORD, 120, true"
    })
    void explicitRecoveryResendRespectsCooldown(
            OtpPurpose purpose,
            long ageSeconds,
            boolean shouldRotate
    ) {
        UserAccount owner = createOwner();

        UUID reference = UUID.randomUUID();

        String previousCode = "004729";
        String replacementCode = "835162";

        Instant createdAt = NOW.minusSeconds(ageSeconds);

        Instant expiresAt = createdAt.plus(
                POLICY.validityDuration()
        );

        String previousHash = hasher.hash(
                reference,
                purpose,
                previousCode
        );

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                owner,
                purpose,
                EMAIL,
                OtpIssuanceTestSupport.context(owner, purpose),
                previousHash,
                null,
                null,
                expiresAt,
                createdAt
        );

        Instant attemptedAt = NOW.minusSeconds(5);

        challenge.recordFailedAttempt(attemptedAt);

        repository.saveAndFlush(challenge);

        clearInvocations(generator);

        doReturn(replacementCode)
                .when(generator)
                .generate(POLICY.length());

        var result = recoveryIssuer.resendRecovery(
                owner.getId(),
                reference,
                purpose,
                REQUEST_CONTEXT
        );

        assertThat(result.challengeReference())
                .isEqualTo(reference);

        assertThat(result.expiresAt())
                .isEqualTo(expiresAt);

        OtpChallenge stored = reload(reference);

        assertThat(stored.getId())
                .isEqualTo(challenge.getId());

        assertThat(stored.getPurpose()).isEqualTo(purpose);
        assertThat(stored.getTargetEmail()).isEqualTo(EMAIL);
        assertThat(stored.getAttemptCount()).isEqualTo(1);
        assertThat(stored.getCreatedAt()).isEqualTo(createdAt);
        assertThat(stored.getExpiresAt()).isEqualTo(expiresAt);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(countChallenges(owner.getId()))
                .isEqualTo(1);

        if (shouldRotate) {
            verify(generator).generate(POLICY.length());

            assertThat(result.delivery()).isNotNull();

            assertThat(result.delivery().code())
                    .isEqualTo(replacementCode);

            assertThat(result.delivery().targetEmail())
                    .isEqualTo(EMAIL);

            assertThat(stored.getCodeHash())
                    .isEqualTo(hasher.hash(
                            reference,
                            purpose,
                            replacementCode
                    ))
                    .isNotEqualTo(previousHash);

            assertThat(stored.getLastCodeIssuedAt())
                    .isEqualTo(NOW);

            assertThat(stored.getUpdatedAt()).isEqualTo(NOW);

        } else {
            verifyNoInteractions(generator);

            assertThat(result.delivery()).isNull();

            assertThat(stored.getCodeHash())
                    .isEqualTo(previousHash);

            assertThat(stored.getLastCodeIssuedAt())
                    .isEqualTo(createdAt);

            assertThat(stored.getUpdatedAt())
                    .isEqualTo(attemptedAt);
        }

        assertResendAudit(stored, shouldRotate);
        assertThat(result.codeChanged()).isEqualTo(shouldRotate);
    }

    @ParameterizedTest
    @CsvSource({
            "FORGOT_USER_ID, 30, false",
            "FORGOT_USER_ID, 60, true",
            "FORGOT_USER_ID, 120, true",
            "FORGOT_PASSWORD, 30, false",
            "FORGOT_PASSWORD, 60, true",
            "FORGOT_PASSWORD, 120, true"
    })
    void syntheticRecoveryResendRespectsCooldownWithoutDelivery(
            OtpPurpose purpose,
            long ageSeconds,
            boolean shouldRotate
    ) {
        UUID reference = UUID.randomUUID();

        Instant createdAt = NOW.minusSeconds(ageSeconds);

        Instant expiresAt = createdAt.plus(
                POLICY.validityDuration()
        );

        String previousHash = hasher.generateSyntheticVerifier();

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                null,
                purpose,
                null,
                OtpIssuanceTestSupport.context(null, purpose),
                previousHash,
                null,
                null,
                expiresAt,
                createdAt
        );

        Instant attemptedAt = NOW.minusSeconds(5);

        challenge.recordFailedAttempt(attemptedAt);

        repository.saveAndFlush(challenge);

        clearInvocations(generator);

        var result = recoveryIssuer.resendSyntheticRecovery(
                reference,
                purpose,
                REQUEST_CONTEXT
        );

        verifyNoInteractions(generator);

        assertThat(result.challengeReference())
                .isEqualTo(reference);

        assertThat(result.expiresAt())
                .isEqualTo(expiresAt);

        assertThat(result.delivery()).isNull();

        OtpChallenge stored = reload(reference);

        assertThat(stored.getId())
                .isEqualTo(challenge.getId());

        assertThat(stored.isSynthetic()).isTrue();
        assertThat(stored.getUserAccount()).isNull();
        assertThat(stored.getTargetEmail()).isNull();
        assertThat(stored.getPurpose()).isEqualTo(purpose);
        assertThat(stored.getAttemptCount()).isEqualTo(1);
        assertThat(stored.getCreatedAt()).isEqualTo(createdAt);
        assertThat(stored.getExpiresAt()).isEqualTo(expiresAt);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(stored.getVerifiedAt()).isNull();
        assertThat(stored.getConsumedAt()).isNull();

        if (shouldRotate) {
            assertThat(stored.getCodeHash())
                    .matches("[0-9a-f]{64}")
                    .isNotEqualTo(previousHash);

            assertThat(stored.getLastCodeIssuedAt())
                    .isEqualTo(NOW);

            assertThat(stored.getUpdatedAt()).isEqualTo(NOW);

        } else {
            assertThat(stored.getCodeHash())
                    .isEqualTo(previousHash);

            assertThat(stored.getLastCodeIssuedAt())
                    .isEqualTo(createdAt);

            assertThat(stored.getUpdatedAt())
                    .isEqualTo(attemptedAt);
        }

        assertResendAudit(stored, shouldRotate);
        assertThat(result.codeChanged()).isEqualTo(shouldRotate);
    }

    @ParameterizedTest
    @CsvSource({
            "PENDING, 0",
            "PENDING, -1",
            "VERIFIED, 60",
            "CONSUMED, 60"
    })
    void explicitLoginResendRejectsIneligibleChallenge(
            OtpChallengeStatus status,
            long expiryOffsetSeconds
    ) {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedChallenge(
                owner,
                status,
                NOW.plusSeconds(expiryOffsetSeconds)
        );

        clearInvocations(generator);

        assertThatThrownBy(() -> issuer.resendLogin(
                owner.getId(),
                challenge.getChallengeReference(),
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(generator);

        assertChallengeUnchanged(challenge);

        assertThat(countChallenges(owner.getId()))
                .isEqualTo(1);

        assertResendAudit(challenge, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsExplicitRecoveryResendWhenAttemptsAreExhausted(
            boolean synthetic
    ) {
        UserAccount owner = synthetic ? null : createOwner();

        UUID reference = UUID.randomUUID();

        Instant createdAt = NOW.minusSeconds(120);

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                owner,
                OtpPurpose.FORGOT_PASSWORD,
                synthetic ? null : EMAIL,
                OtpIssuanceTestSupport.context(owner, OtpPurpose.FORGOT_PASSWORD),
                hasher.generateSyntheticVerifier(),
                null,
                null,
                createdAt.plus(POLICY.validityDuration()),
                createdAt
        );

        for (int i = 0; i < POLICY.maxAttempts(); i++) {
            challenge.recordFailedAttempt(NOW.minusSeconds(1));
        }

        repository.saveAndFlush(challenge);

        clearInvocations(generator);

        assertThatThrownBy(() -> {
            if (synthetic) {
                recoveryIssuer.resendSyntheticRecovery(
                        reference,
                        OtpPurpose.FORGOT_PASSWORD,
                        REQUEST_CONTEXT
                );
            } else {
                recoveryIssuer.resendRecovery(
                        owner.getId(),
                        reference,
                        OtpPurpose.FORGOT_PASSWORD,
                        REQUEST_CONTEXT
                );
            }
        }).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(generator);

        assertChallengeUnchanged(challenge);
        assertResendAudit(challenge, false);
    }

    @Test
    void rejectsRecoveryResendWithIncorrectPurposeOrOwnershipMode() {
        UserAccount owner = createOwner();

        var real = recoveryIssuer.issueRecovery(
                owner.getId(),
                OtpPurpose.FORGOT_PASSWORD,
                EMAIL,
                OtpIssuanceTestSupport.identifier(owner.getId(), OtpPurpose.FORGOT_PASSWORD),
                REQUEST_CONTEXT
        );

        var synthetic = recoveryIssuer.issueSyntheticRecovery(
                OtpPurpose.FORGOT_PASSWORD,
                OtpIssuanceTestSupport.identifier(null, OtpPurpose.FORGOT_PASSWORD),
                REQUEST_CONTEXT
        );

        OtpChallenge realBefore =
                reload(real.challengeReference());

        OtpChallenge syntheticBefore =
                reload(synthetic.challengeReference());

        clearInvocations(generator);

        assertThatThrownBy(() -> recoveryIssuer.resendRecovery(
                owner.getId(),
                real.challengeReference(),
                OtpPurpose.FORGOT_USER_ID,
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> recoveryIssuer.resendRecovery(
                owner.getId(),
                synthetic.challengeReference(),
                OtpPurpose.FORGOT_PASSWORD,
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> recoveryIssuer.resendSyntheticRecovery(
                real.challengeReference(),
                OtpPurpose.FORGOT_PASSWORD,
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> recoveryIssuer.resendSyntheticRecovery(
                synthetic.challengeReference(),
                OtpPurpose.FORGOT_USER_ID,
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> issuer.resendLogin(
                owner.getId(),
                real.challengeReference(),
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(generator);

        assertChallengeUnchanged(realBefore);
        assertChallengeUnchanged(syntheticBefore);

        assertThat(countChallenges(owner.getId()))
                .isEqualTo(1);
    }

    @Test
    void rejectsExpiredAndUnknownSyntheticChallengeResend() {
        UUID reference = UUID.randomUUID();

        OtpChallenge expired = OtpChallenge.create(
                reference,
                null,
                OtpPurpose.FORGOT_PASSWORD,
                null,
                OtpIssuanceTestSupport.context(null, OtpPurpose.FORGOT_PASSWORD),
                hasher.generateSyntheticVerifier(),
                null,
                null,
                NOW,
                NOW.minusSeconds(300)
        );

        repository.saveAndFlush(expired);

        clearInvocations(generator);

        assertThatThrownBy(() -> recoveryIssuer.resendSyntheticRecovery(
                reference,
                OtpPurpose.FORGOT_PASSWORD,
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> recoveryIssuer.resendSyntheticRecovery(
                UUID.randomUUID(),
                OtpPurpose.FORGOT_PASSWORD,
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(generator);

        assertChallengeUnchanged(expired);
        assertResendAudit(expired, false);
    }

    @ParameterizedTest
    @NullSource
    @EnumSource(
            value = OtpPurpose.class,
            names = {
                    "LOGIN",
                    "REGISTER_CUSTOMER",
                    "UPI_TRANSFER"
            }
    )
    void rejectsUnsupportedExplicitRecoveryResendPurpose(
            OtpPurpose purpose
    ) {
        UUID ownerId = createOwner().getId();
        UUID reference = UUID.randomUUID();

        clearInvocations(generator);

        assertThatThrownBy(() -> recoveryIssuer.resendRecovery(
                ownerId,
                reference,
                purpose,
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> recoveryIssuer.resendSyntheticRecovery(
                reference,
                purpose,
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(generator);

        assertThat(countChallenges(ownerId)).isZero();
    }

    @Test
    void rejectsExplicitResendInsideExistingTransaction() {
        UUID ownerId = createOwner().getId();

        UUID reference = UUID.randomUUID();

        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        clearInvocations(generator);

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status ->
                        issuer.resendLogin(
                                ownerId,
                                reference,
                                REQUEST_CONTEXT
                        )
                )
        ).isInstanceOf(IllegalTransactionStateException.class);

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status ->
                        recoveryIssuer.resendRecovery(
                                ownerId,
                                reference,
                                OtpPurpose.FORGOT_PASSWORD,
                                REQUEST_CONTEXT
                        )
                )
        ).isInstanceOf(IllegalTransactionStateException.class);

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status ->
                        recoveryIssuer.resendSyntheticRecovery(
                                reference,
                                OtpPurpose.FORGOT_PASSWORD,
                                REQUEST_CONTEXT
                        )
                )
        ).isInstanceOf(IllegalTransactionStateException.class);

        verifyNoInteractions(generator);

        assertThat(countChallenges(ownerId)).isZero();
    }

    // Post-commit OTP email delivery

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {
                    "LOGIN",
                    "FORGOT_USER_ID",
                    "FORGOT_PASSWORD"
            }
    )
    void sendsInitialOtpOnlyAfterChallengeAndAuditCommit(
            OtpPurpose purpose
    ) {
        UUID ownerId = createOwner().getId();

        String code = "004729";

        doReturn(code)
                .when(generator)
                .generate(POLICY.length());

        doAnswer(invocation -> {
            assertOutsideTransaction();

            String recipient = invocation.getArgument(0);
            String subject = invocation.getArgument(1);
            String body = invocation.getArgument(2);

            assertThat(recipient).isEqualTo(EMAIL);

            assertThat(subject)
                    .isNotBlank()
                    .doesNotContain(code);

            assertThat(body).contains(code);

            UUID reference = findDeliveryChallengeReference(
                    ownerId,
                    purpose
            );

            OtpChallenge stored = reload(reference);

            assertThat(stored.getCodeHash())
                    .isEqualTo(hasher.hash(
                            reference,
                            purpose,
                            code
                    ));

            assertThat(stored.getStatus())
                    .isEqualTo(OtpChallengeStatus.PENDING);

            assertDeliveryAudit(
                    stored,
                    "OTP_CHALLENGE_ISSUED",
                    1L
            );

            return null;

        }).when(emailSender).send(
                anyString(),
                anyString(),
                anyString()
        );

        var issued = issueForDeliveryTest(
                ownerId,
                purpose
        );

        verify(emailSender).send(
                eq(EMAIL),
                anyString(),
                contains(code)
        );

        var reused = issueForDeliveryTest(
                ownerId,
                purpose
        );

        assertThat(reused.challengeReference())
                .isEqualTo(issued.challengeReference());

        assertThat(reused.delivery()).isNull();

        verify(emailSender, times(1)).send(
                anyString(),
                anyString(),
                anyString()
        );
    }

    @ParameterizedTest
    @CsvSource({
            "LOGIN, false",
            "LOGIN, true",
            "FORGOT_USER_ID, false",
            "FORGOT_USER_ID, true",
            "FORGOT_PASSWORD, false",
            "FORGOT_PASSWORD, true"
    })
    void sendsReplacementOtpAfterCommittedRotation(
            OtpPurpose purpose,
            boolean explicit
    ) {
        UserAccount owner = createOwner();

        OtpChallenge original =
                seedDeliveryChallenge(owner, purpose);

        String replacementCode = "835162";

        doReturn(replacementCode)
                .when(generator)
                .generate(POLICY.length());

        doAnswer(invocation -> {
            assertOutsideTransaction();

            OtpChallenge stored = reload(
                    original.getChallengeReference()
            );

            assertThat(stored.getCodeHash())
                    .isEqualTo(hasher.hash(
                            original.getChallengeReference(),
                            purpose,
                            replacementCode
                    ))
                    .isNotEqualTo(original.getCodeHash());

            assertThat(stored.getLastCodeIssuedAt())
                    .isEqualTo(NOW);

            assertThat(stored.getExpiresAt())
                    .isEqualTo(original.getExpiresAt());

            assertThat(stored.getAttemptCount())
                    .isEqualTo(original.getAttemptCount());

            assertDeliveryAudit(
                    stored,
                    "OTP_CHALLENGE_RESENT",
                    1L
            );

            return null;

        }).when(emailSender).send(
                anyString(),
                anyString(),
                anyString()
        );

        var result = explicit
                ? resendForDeliveryTest(
                owner.getId(),
                original.getChallengeReference(),
                purpose
        )
                : issueForDeliveryTest(
                owner.getId(),
                purpose
        );

        assertThat(result.challengeReference())
                .isEqualTo(original.getChallengeReference());

        verify(emailSender).send(
                eq(EMAIL),
                anyString(),
                contains(replacementCode)
        );

        assertThat(countChallenges(owner.getId()))
                .isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {
                    "FORGOT_USER_ID",
                    "FORGOT_PASSWORD"
            }
    )
    void neverSendsEmailForSyntheticChallengeLifecycle(
            OtpPurpose purpose
    ) {
        var issued = recoveryIssuer.issueSyntheticRecovery(
                purpose,
                OtpIssuanceTestSupport.identifier(null, purpose),
                REQUEST_CONTEXT
        );

        recoveryIssuer.resendSyntheticRecovery(
                issued.challengeReference(),
                purpose,
                REQUEST_CONTEXT
        );

        UUID reference = UUID.randomUUID();

        OtpChallenge eligibleForRotation =
                OtpChallenge.create(
                        reference,
                        null,
                        purpose,
                        null,
                        OtpIssuanceTestSupport.context(null, purpose),
                        hasher.generateSyntheticVerifier(),
                        null,
                        null,
                        NOW.plusSeconds(180),
                        NOW.minusSeconds(120)
                );

        repository.saveAndFlush(eligibleForRotation);

        var rotated = recoveryIssuer.resendSyntheticRecovery(
                reference,
                purpose,
                REQUEST_CONTEXT
        );

        assertThat(rotated.delivery()).isNull();

        assertThat(reload(reference).getLastCodeIssuedAt())
                .isEqualTo(NOW);

        verifyNoInteractions(emailSender);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void emailFailureDoesNotUndoCommittedChallenge(
            boolean rotation
    ) {
        UserAccount owner = createOwner();

        OtpChallenge previous = rotation
                ? seedDeliveryChallenge(
                owner,
                OtpPurpose.LOGIN
        )
                : null;

        String code = "835162";

        doReturn(code)
                .when(generator)
                .generate(POLICY.length());

        doThrow(new EmailDeliveryException())
                .when(emailSender)
                .send(
                        anyString(),
                        anyString(),
                        anyString()
                );

        assertThatThrownBy(() -> {
            if (rotation) {
                issuer.resendLogin(
                        owner.getId(),
                        previous.getChallengeReference(),
                        REQUEST_CONTEXT
                );
            } else {
                issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
                );
            }
        })
                .isExactlyInstanceOf(
                        EmailDeliveryException.class
                )
                .hasMessage("Email submission failed.")
                .hasNoCause();

        UUID reference = findDeliveryChallengeReference(
                owner.getId(),
                OtpPurpose.LOGIN
        );

        OtpChallenge stored = reload(reference);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(stored.getCodeHash())
                .isEqualTo(hasher.hash(
                        reference,
                        OtpPurpose.LOGIN,
                        code
                ));

        assertThat(stored.getLastCodeIssuedAt())
                .isEqualTo(NOW);

        assertDeliveryAudit(
                stored,
                rotation
                        ? "OTP_CHALLENGE_RESENT"
                        : "OTP_CHALLENGE_ISSUED",
                1L
        );

        if (rotation) {
            assertThat(reference)
                    .isEqualTo(previous.getChallengeReference());

            assertThat(stored.getExpiresAt())
                    .isEqualTo(previous.getExpiresAt());

            assertThat(stored.getAttemptCount())
                    .isEqualTo(previous.getAttemptCount());
        }

        var immediateRetry = issuer.resendLogin(
                owner.getId(),
                reference,
                REQUEST_CONTEXT
        );

        assertThat(immediateRetry.delivery()).isNull();

        verify(emailSender, times(1)).send(
                anyString(),
                anyString(),
                anyString()
        );

        assertThat(countChallenges(owner.getId()))
                .isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void neverSendsEmailWhenChallengeTransactionRollsBack(
            boolean rotation
    ) {
        UserAccount owner = createOwner();

        OtpChallenge previous = rotation
                ? seedDeliveryChallenge(
                owner,
                OtpPurpose.LOGIN
        )
                : null;

        doReturn("835162")
                .when(generator)
                .generate(POLICY.length());

        // Reject new OTP issuance and resend audit records.
        // Existing audit records remain unaffected.
        jdbcClient.sql("""
            ALTER TABLE audit_log
            ADD CONSTRAINT chk_test_otp_audit_reject
            CHECK (
                entity_type <> 'OTP_CHALLENGE'
                OR action NOT IN (
                    'OTP_CHALLENGE_ISSUED',
                    'OTP_CHALLENGE_RESENT'
                )
            ) NOT VALID
            """).update();

        try {
            assertThatThrownBy(() -> {
                if (rotation) {
                    issuer.resendLogin(
                            owner.getId(),
                            previous.getChallengeReference(),
                            REQUEST_CONTEXT
                    );
                } else {
                    issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
                    );
                }
            })
                    .isInstanceOf(
                            DataIntegrityViolationException.class
                    )
                    .hasStackTraceContaining(
                            "chk_test_otp_audit_reject"
                    );

            verifyNoInteractions(emailSender);

            if (rotation) {
                assertChallengeUnchanged(previous);

                assertDeliveryAudit(
                        previous,
                        "OTP_CHALLENGE_RESENT",
                        0L
                );

                assertThat(countChallenges(owner.getId()))
                        .isEqualTo(1);

            } else {
                assertThat(countChallenges(owner.getId()))
                        .isZero();
            }

        } finally {
            jdbcClient.sql("""
                ALTER TABLE audit_log
                DROP CONSTRAINT chk_test_otp_audit_reject
                """).update();
        }
    }

    // Input and purpose validation

    @Test
    void rejectsMissingOrNonexistentOwner() {
        assertThatThrownBy(() -> issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, null),
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, UUID.randomUUID()),
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMissingAuthoritativeDestination() {
        UUID ownerId = createOwner().getId();
        org.mockito.Mockito.when(loginEmailResolver.resolve(org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.Optional.empty());
        assertThatThrownBy(() -> issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, ownerId), REQUEST_CONTEXT))
                .isInstanceOfSatisfying(com.apexbank.shared.exception.ApexBankException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AUTHENTICATION_FAILED"));
        assertThat(countChallenges(ownerId)).isZero();
    }

    @Test
    void rejectsMissingEffectivePolicy() {
        UUID ownerId = createOwner().getId();

        org.mockito.Mockito.doThrow(
                new com.apexbank.shared.exception.ApexBankException(
                        "OTP_POLICY_UNAVAILABLE",
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "OTP functionality is temporarily unavailable."
                )
        ).when(verificationPolicyResolver).resolve();

        assertThatThrownBy(() ->
                issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, ownerId),
                REQUEST_CONTEXT)
        ).isInstanceOfSatisfying(
                com.apexbank.shared.exception.ApexBankException.class,
                exception -> {
                    assertThat(exception.getErrorCode())
                            .isEqualTo("OTP_POLICY_UNAVAILABLE");
                    assertThat(exception.getStatus())
                            .isEqualTo(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
                }
        );

        assertThat(countChallenges(ownerId)).isZero();

        org.mockito.Mockito.verify(verificationRateLimiter).enforce(java.util.List.of(
                new com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Counter(
                        com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Scope.ISSUE_IP,
                        REQUEST_CONTEXT.clientIp())));
        org.mockito.Mockito.verifyNoMoreInteractions(verificationRateLimiter);
    }

    @ParameterizedTest
    @NullSource
    @EnumSource(
            value = OtpPurpose.class,
            names = {
                    "LOGIN",
                    "REGISTER_CUSTOMER",
                    "UPI_TRANSFER"
            }
    )
    void rejectsUnsupportedRecoveryPurpose(OtpPurpose purpose) {
        UUID ownerId = createOwner().getId();

        assertThatThrownBy(() -> recoveryIssuer.issueRecovery(
                ownerId,
                purpose,
                EMAIL,
                OtpIssuanceTestSupport.identifier(ownerId, purpose),
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> recoveryIssuer.issueSyntheticRecovery(
                purpose,
                OtpIssuanceTestSupport.identifier(null, purpose),
                REQUEST_CONTEXT
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(countChallenges(ownerId)).isZero();
    }

    // Transaction boundaries

    @Test
    void rejectsStandaloneIssuanceInsideExistingTransaction() {
        UUID ownerId = createOwner().getId();

        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status ->
                        issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, ownerId),
                REQUEST_CONTEXT
                        )
                )
        ).isInstanceOf(IllegalTransactionStateException.class);

        assertThat(countChallenges(ownerId)).isZero();
    }

    // Concurrent issuance

    @Test
    void concurrentInitialRequestsShareOneChallengeAndOneDelivery()
            throws Exception {

        UUID ownerId = createOwner().getId();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        try {
            Future<OtpChallengeIssuer.IssuedChallenge> first =
                    executor.submit(() ->
                            attemptConcurrentIssuance(
                                    ownerId, ready, start
                            )
                    );

            Future<OtpChallengeIssuer.IssuedChallenge> second =
                    executor.submit(() ->
                            attemptConcurrentIssuance(
                                    ownerId, ready, start
                            )
                    );

            assertThat(ready.await(10, TimeUnit.SECONDS))
                    .isTrue();

            start.countDown();

            var firstResult = first.get(15, TimeUnit.SECONDS);
            var secondResult = second.get(15, TimeUnit.SECONDS);

            assertThat(firstResult).isNotNull();
            assertThat(secondResult).isNotNull();

            assertThat(firstResult.challengeReference())
                    .isEqualTo(secondResult.challengeReference());

            assertThat(firstResult.expiresAt())
                    .isEqualTo(secondResult.expiresAt());

            assertThat(
                    (firstResult.delivery() != null)
                            ^ (secondResult.delivery() != null)
            ).isTrue();

            assertThat(countChallenges(ownerId)).isEqualTo(1);

            var delivered = firstResult.delivery() != null
                    ? firstResult
                    : secondResult;

            assertRealChallenge(
                    delivered,
                    ownerId,
                    OtpPurpose.LOGIN
            );

        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    // Sensitive-data protection

    @Test
    void deliveryStringRepresentationsRedactSensitiveData() {
        String code = "004729";

        var delivery = new OtpChallengeIssuer.Delivery(
                EMAIL,
                code
        );

        var issued = new OtpChallengeIssuer.IssuedChallenge(
                UUID.randomUUID(),
                NOW.plusSeconds(300),
                delivery,
                true
        );

        assertThat(delivery.toString())
                .doesNotContain(EMAIL, code);

        assertThat(issued.toString())
                .doesNotContain(EMAIL, code);
    }

    @Test
    void concurrentSyntheticIssuanceSharesOneChallenge()
            throws Exception {

        String submitted = "unknown-" + UUID.randomUUID();

        var start =
                new java.util.concurrent.CountDownLatch(1);

        try (var executor =
                     java.util.concurrent.Executors
                             .newFixedThreadPool(2)) {

            java.util.concurrent.Callable<
                    OtpChallengeIssuer.IssuedChallenge> operation =
                    () -> {
                        start.await();

                        return recoveryIssuer.issueSyntheticRecovery(
                                OtpPurpose.FORGOT_PASSWORD,
                                submitted,
                                REQUEST_CONTEXT
                        );
                    };

            var first = executor.submit(operation);
            var second = executor.submit(operation);

            start.countDown();

            var a = first.get(
                    15, java.util.concurrent.TimeUnit.SECONDS);

            var b = second.get(
                    15, java.util.concurrent.TimeUnit.SECONDS);

            assertThat(a.challengeReference())
                    .isEqualTo(b.challengeReference());

            assertThat(a.expiresAt())
                    .isEqualTo(b.expiresAt());

            assertThat(a.delivery()).isNull();
            assertThat(b.delivery()).isNull();

            OtpChallenge stored =
                    reload(a.challengeReference());

            assertThat(stored.isSynthetic()).isTrue();

            long count = jdbcClient.sql("""
                    SELECT COUNT(*)
                    FROM otp_challenge
                    WHERE purpose = 'FORGOT_PASSWORD'
                      AND context_payload ->> 'recoveryIdentityDigest'
                          = :digest
                    """)
                    .param(
                            "digest",
                            OtpRecoveryIdentity
                                    .fromContextPayload(
                                            stored.getContextPayload())
                                    .orElseThrow()
                                    .digest()
                    )
                    .query(Long.class)
                    .single();

            assertThat(count).isEqualTo(1L);

            verifyNoInteractions(generator, emailSender);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void implicitRecoveryRotationUsesResendQuota(
            boolean synthetic
    ) {

        UserAccount owner =
                synthetic ? null : createOwner();

        UUID ownerId =
                owner == null ? null : owner.getId();

        String submitted =
                OtpIssuanceTestSupport.identifier(
                        ownerId, OtpPurpose.FORGOT_PASSWORD);

        String digest = OtpIssuanceTestSupport.digest(
                OtpRecoveryIdentity.canonicalIdentifier(
                        OtpPurpose.FORGOT_PASSWORD,
                        submitted
                )
        );

        UUID reference = UUID.randomUUID();

        Instant created = NOW.minusSeconds(120);

        String previousHash = synthetic
                ? hasher.generateSyntheticVerifier()
                : hasher.hash(
                reference,
                OtpPurpose.FORGOT_PASSWORD,
                "123456"
        );

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                owner,
                OtpPurpose.FORGOT_PASSWORD,
                synthetic ? null : EMAIL,
                new OtpRecoveryIdentity(digest, OtpIssuanceTestSupport.digest(
                        "rate:" + OtpRecoveryIdentity.canonicalIdentifier(
                                OtpPurpose.FORGOT_PASSWORD, submitted)))
                        .toContextPayload(),
                previousHash,
                null,
                null,
                created.plus(POLICY.validityDuration()),
                created
        );

        challenge.recordFailedAttempt(
                NOW.minusSeconds(10));

        repository.saveAndFlush(challenge);

        clearInvocations(
                verificationRateLimiter,
                emailSender
        );

        var issued = synthetic
                ? recoveryIssuer.issueSyntheticRecovery(
                OtpPurpose.FORGOT_PASSWORD,
                submitted,
                REQUEST_CONTEXT)
                : recoveryIssuer.issueRecovery(
                ownerId,
                OtpPurpose.FORGOT_PASSWORD,
                EMAIL,
                submitted,
                REQUEST_CONTEXT);

        assertThat(issued.challengeReference())
                .isEqualTo(reference);

        OtpChallenge stored = reload(reference);

        assertThat(stored.getAttemptCount()).isEqualTo(1);
        assertThat(stored.getExpiresAt())
                .isEqualTo(challenge.getExpiresAt());

        assertThat(stored.getCodeHash())
                .isNotEqualTo(previousHash);

        assertThat(stored.getLastCodeIssuedAt())
                .isEqualTo(NOW);

        org.mockito.Mockito.verify(
                verificationRateLimiter
        ).enforce(org.mockito.ArgumentMatchers.argThat(
                counters -> counters.size() == 4
                        && counters.stream().anyMatch(counter ->
                        counter.scope()
                                == com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Scope.RESEND_CHALLENGE
                                && counter.canonicalIdentifier()
                                .equals(reference.toString()))
        ));

        assertResendAudit(stored, true);

        if (synthetic) {
            assertThat(issued.delivery()).isNull();
            verifyNoInteractions(emailSender);
        } else {
            assertThat(issued.delivery()).isNotNull();
        }
    }

    // Test helpers

    private void assertRealChallenge(
            OtpChallengeIssuer.IssuedChallenge issued,
            UUID ownerId,
            OtpPurpose purpose
    ) {
        assertThat(issued).isNotNull();
        assertThat(issued.challengeReference()).isNotNull();
        assertThat(issued.delivery()).isNotNull();

        String code = issued.delivery().code();

        assertThat(code).matches("[0-9]{6}");

        assertThat(issued.delivery().targetEmail())
                .isEqualTo(EMAIL);

        OtpChallenge stored = reload(
                issued.challengeReference()
        );

        assertThat(stored.getId())
                .isNotEqualTo(issued.challengeReference());

        assertThat(stored.getPurpose()).isEqualTo(purpose);
        assertThat(stored.isSynthetic()).isFalse();

        assertThat(stored.getTargetEmail()).isEqualTo(EMAIL);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(stored.getAttemptCount()).isZero();
        assertThat(stored.getVerifiedAt()).isNull();
        assertThat(stored.getConsumedAt()).isNull();
        assertThat(stored.getContextPayload())
                .isEqualTo(OtpIssuanceTestSupport.context(
                        userAccountRepository.findById(ownerId).orElseThrow(), purpose));
        assertThat(stored.getRequestFingerprint()).isNull();
        assertThat(stored.getIdempotencyKey()).isNull();

        assertThat(stored.getCreatedAt()).isEqualTo(NOW);
        assertThat(stored.getUpdatedAt()).isEqualTo(NOW);

        assertThat(stored.getExpiresAt())
                .isEqualTo(NOW.plus(POLICY.validityDuration()));

        assertThat(issued.expiresAt())
                .isEqualTo(stored.getExpiresAt());

        assertThat(stored.getCodeHash())
                .matches("[0-9a-f]{64}")
                .isNotEqualTo(code);

        assertThat(hasher.matches(
                issued.challengeReference(),
                purpose,
                code,
                stored.getCodeHash()
        )).isTrue();

        UUID storedOwner = jdbcClient.sql("""
                SELECT user_account_id
                FROM otp_challenge
                WHERE challenge_reference = :reference
                """)
                .param("reference", issued.challengeReference())
                .query(UUID.class)
                .single();

        assertThat(storedOwner).isEqualTo(ownerId);
    }

    private UserAccount createOwner() {
        return userAccountRepository.saveAndFlush(
                UserAccount.create(
                        "otp-test-" + UUID.randomUUID(),
                        "test-password-hash",
                        UserRole.CUSTOMER,
                        NOW.minusSeconds(3600)
                )
        );
    }

    private OtpChallenge reload(UUID reference) {
        return repository.findByChallengeReference(reference)
                .orElseThrow();
    }

    private long countChallenges(UUID ownerId) {
        return jdbcClient.sql("""
                SELECT COUNT(*)
                FROM otp_challenge
                WHERE user_account_id = :ownerId
                """)
                .param("ownerId", ownerId)
                .query(Long.class)
                .single();
    }

    private OtpChallenge seedChallenge(
            UserAccount owner,
            OtpChallengeStatus status,
            Instant deadline
    ) {
        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                owner,
                OtpPurpose.LOGIN,
                EMAIL,
                LoginChallengeState.context(owner),
                "a".repeat(64),
                null,
                null,
                deadline,
                NOW.minusSeconds(120)
        );

        if (status != OtpChallengeStatus.PENDING) {
            challenge.markVerified(
                    NOW.minusSeconds(30),
                    deadline
            );
        }

        if (status == OtpChallengeStatus.CONSUMED) {
            challenge.markConsumed(
                    NOW.minusSeconds(10)
            );
        }

        return repository.saveAndFlush(challenge);
    }

    private OtpChallengeIssuer.IssuedChallenge attemptConcurrentIssuance(
            UUID ownerId,
            CountDownLatch ready,
            CountDownLatch start
    ) throws InterruptedException {

        ready.countDown();

        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new AssertionError(
                    "Concurrent issuance start timed out"
            );
        }

        return issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, ownerId),
                REQUEST_CONTEXT
        );
    }

    private void assertChallengeUnchanged(
            OtpChallenge before
    ) {
        OtpChallenge after = reload(
                before.getChallengeReference()
        );

        assertThat(after.getId())
                .isEqualTo(before.getId());

        assertThat(after.getChallengeReference())
                .isEqualTo(before.getChallengeReference());

        assertThat(after.getCodeHash())
                .isEqualTo(before.getCodeHash());

        assertThat(after.getLastCodeIssuedAt())
                .isEqualTo(before.getLastCodeIssuedAt());

        assertThat(after.getCreatedAt())
                .isEqualTo(before.getCreatedAt());

        assertThat(after.getUpdatedAt())
                .isEqualTo(before.getUpdatedAt());

        assertThat(after.getExpiresAt())
                .isEqualTo(before.getExpiresAt());

        assertThat(after.getAttemptCount())
                .isEqualTo(before.getAttemptCount());

        assertThat(after.getStatus())
                .isEqualTo(before.getStatus());

        assertThat(after.getPurpose())
                .isEqualTo(before.getPurpose());

        assertThat(after.getTargetEmail())
                .isEqualTo(before.getTargetEmail());

        assertThat(after.getVerifiedAt())
                .isEqualTo(before.getVerifiedAt());

        assertThat(after.getConsumedAt())
                .isEqualTo(before.getConsumedAt());
    }

    private void assertResendAudit(
            OtpChallenge challenge,
            boolean expected
    ) {
        long count = jdbcClient.sql("""
            SELECT COUNT(*)
            FROM audit_log
            WHERE entity_id = :entityId
              AND entity_type = 'OTP_CHALLENGE'
              AND action = 'OTP_CHALLENGE_RESENT'
            """)
                .param("entityId", challenge.getId().toString())
                .query(Long.class)
                .single();

        assertThat(count)
                .isEqualTo(expected ? 1L : 0L);
    }

    private void assertOutsideTransaction() {
        assertThat(TransactionSynchronizationManager
                .isActualTransactionActive()).isFalse();

        assertThat(TransactionSynchronizationManager
                .isSynchronizationActive()).isFalse();
    }

    private OtpChallengeIssuer.IssuedChallenge issueForDeliveryTest(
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

    private OtpChallengeIssuer.IssuedChallenge resendForDeliveryTest(
            UUID ownerId,
            UUID reference,
            OtpPurpose purpose
    ) {
        if (purpose == OtpPurpose.LOGIN) {
            return issuer.resendLogin(
                    ownerId,
                    reference,
                    REQUEST_CONTEXT
            );
        }

        return recoveryIssuer.resendRecovery(
                ownerId,
                reference,
                purpose,
                REQUEST_CONTEXT
        );
    }

    private OtpChallenge seedDeliveryChallenge(
            UserAccount owner,
            OtpPurpose purpose
    ) {
        UUID reference = UUID.randomUUID();

        Instant createdAt = NOW.minusSeconds(120);

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                owner,
                purpose,
                EMAIL,
                OtpIssuanceTestSupport.context(owner, purpose),
                hasher.hash(
                        reference,
                        purpose,
                        "004729"
                ),
                null,
                null,
                createdAt.plus(POLICY.validityDuration()),
                createdAt
        );

        challenge.recordFailedAttempt(
                NOW.minusSeconds(10)
        );

        return repository.saveAndFlush(challenge);
    }

    private UUID findDeliveryChallengeReference(
            UUID ownerId,
            OtpPurpose purpose
    ) {
        return jdbcClient.sql("""
            SELECT challenge_reference
            FROM otp_challenge
            WHERE user_account_id = :ownerId
              AND purpose = :purpose
            """)
                .param("ownerId", ownerId)
                .param("purpose", purpose.name())
                .query(UUID.class)
                .single();
    }

    private void assertDeliveryAudit(
            OtpChallenge challenge,
            String action,
            long expectedCount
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

        assertThat(count).isEqualTo(expectedCount);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedClockConfig {

        @Bean
        @Primary
        Clock otpTestClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}