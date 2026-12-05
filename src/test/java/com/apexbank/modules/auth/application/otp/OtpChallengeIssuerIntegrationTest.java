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
                ownerId,
                " Customer@Example.com ",
                POLICY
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

        var issued = issuer.issueRecovery(
                ownerId,
                purpose,
                EMAIL,
                POLICY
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
        var issued = issuer.issueSyntheticRecovery(
                purpose,
                POLICY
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
                null,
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
                owner.getId(),
                EMAIL,
                POLICY
        )
                : issuer.issueRecovery(
                owner.getId(),
                purpose,
                EMAIL,
                POLICY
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
                owner.getId(),
                EMAIL,
                POLICY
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
                owner.getId(),
                EMAIL,
                POLICY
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
                owner.getId(),
                EMAIL,
                POLICY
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

        var issued = issuer.issueRecovery(
                owner.getId(),
                OtpPurpose.FORGOT_PASSWORD,
                EMAIL,
                POLICY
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
                ownerId,
                EMAIL,
                POLICY
        );

        OtpChallenge existing = reload(
                original.challengeReference()
        );

        clearInvocations(generator);

        var reused = issuer.issueLogin(
                ownerId,
                " Customer@Example.com ",
                POLICY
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
    }

    @Test
    void rejectsReuseWithDifferentDeliveryDestination() {
        UUID ownerId = createOwner().getId();

        var original = issuer.issueLogin(
                ownerId,
                EMAIL,
                POLICY
        );

        OtpChallenge before = reload(
                original.challengeReference()
        );

        clearInvocations(generator);

        assertThatThrownBy(() -> issuer.issueLogin(
                ownerId,
                "different@example.com",
                POLICY
        )).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(generator);

        OtpChallenge after = reload(
                original.challengeReference()
        );

        assertThat(after.getTargetEmail()).isEqualTo(EMAIL);
        assertThat(after.getCodeHash())
                .isEqualTo(before.getCodeHash());

        assertThat(after.getLastCodeIssuedAt())
                .isEqualTo(before.getLastCodeIssuedAt());

        assertThat(countChallenges(ownerId)).isEqualTo(1);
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
                null,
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
                owner.getId(),
                EMAIL,
                POLICY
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
                owner.getId(),
                EMAIL,
                POLICY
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
                owner.getId(),
                EMAIL,
                POLICY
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
                null,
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
                owner.getId(),
                EMAIL,
                POLICY
        )
                : issuer.issueRecovery(
                owner.getId(),
                purpose,
                EMAIL,
                POLICY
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
                null,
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
                owner.getId(),
                EMAIL,
                POLICY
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
                null,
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
                owner.getId(),
                EMAIL,
                POLICY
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
                ownerId,
                EMAIL,
                POLICY
        );

        OtpChallenge before = reload(
                original.challengeReference()
        );

        clearInvocations(generator);

        var resent = issuer.resendLogin(
                ownerId,
                original.challengeReference(),
                POLICY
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
                null,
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
                POLICY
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
    }

    @Test
    void explicitLoginResendRejectsUnknownChallenge() {
        UUID ownerId = createOwner().getId();

        clearInvocations(generator);

        assertThatThrownBy(() -> issuer.resendLogin(
                ownerId,
                UUID.randomUUID(),
                POLICY
        )).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(generator);

        assertThat(countChallenges(ownerId)).isZero();
    }

    @Test
    void explicitLoginResendRejectsDifferentOwner() {
        UUID ownerId = createOwner().getId();
        UUID differentOwnerId = createOwner().getId();

        var original = issuer.issueLogin(
                ownerId,
                EMAIL,
                POLICY
        );

        OtpChallenge before = reload(
                original.challengeReference()
        );

        clearInvocations(generator);

        assertThatThrownBy(() -> issuer.resendLogin(
                differentOwnerId,
                original.challengeReference(),
                POLICY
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
                null,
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

        var result = issuer.resendRecovery(
                owner.getId(),
                reference,
                purpose,
                POLICY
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
                null,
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

        var result = issuer.resendSyntheticRecovery(
                reference,
                purpose,
                POLICY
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
                POLICY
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
                null,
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
                issuer.resendSyntheticRecovery(
                        reference,
                        OtpPurpose.FORGOT_PASSWORD,
                        POLICY
                );
            } else {
                issuer.resendRecovery(
                        owner.getId(),
                        reference,
                        OtpPurpose.FORGOT_PASSWORD,
                        POLICY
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

        var real = issuer.issueRecovery(
                owner.getId(),
                OtpPurpose.FORGOT_PASSWORD,
                EMAIL,
                POLICY
        );

        var synthetic = issuer.issueSyntheticRecovery(
                OtpPurpose.FORGOT_PASSWORD,
                POLICY
        );

        OtpChallenge realBefore =
                reload(real.challengeReference());

        OtpChallenge syntheticBefore =
                reload(synthetic.challengeReference());

        clearInvocations(generator);

        assertThatThrownBy(() -> issuer.resendRecovery(
                owner.getId(),
                real.challengeReference(),
                OtpPurpose.FORGOT_USER_ID,
                POLICY
        )).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> issuer.resendRecovery(
                owner.getId(),
                synthetic.challengeReference(),
                OtpPurpose.FORGOT_PASSWORD,
                POLICY
        )).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> issuer.resendSyntheticRecovery(
                real.challengeReference(),
                OtpPurpose.FORGOT_PASSWORD,
                POLICY
        )).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> issuer.resendSyntheticRecovery(
                synthetic.challengeReference(),
                OtpPurpose.FORGOT_USER_ID,
                POLICY
        )).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> issuer.resendLogin(
                owner.getId(),
                real.challengeReference(),
                POLICY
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
                null,
                hasher.generateSyntheticVerifier(),
                null,
                null,
                NOW,
                NOW.minusSeconds(300)
        );

        repository.saveAndFlush(expired);

        clearInvocations(generator);

        assertThatThrownBy(() -> issuer.resendSyntheticRecovery(
                reference,
                OtpPurpose.FORGOT_PASSWORD,
                POLICY
        )).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> issuer.resendSyntheticRecovery(
                UUID.randomUUID(),
                OtpPurpose.FORGOT_PASSWORD,
                POLICY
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

        assertThatThrownBy(() -> issuer.resendRecovery(
                ownerId,
                reference,
                purpose,
                POLICY
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> issuer.resendSyntheticRecovery(
                reference,
                purpose,
                POLICY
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
                                POLICY
                        )
                )
        ).isInstanceOf(IllegalTransactionStateException.class);

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status ->
                        issuer.resendRecovery(
                                ownerId,
                                reference,
                                OtpPurpose.FORGOT_PASSWORD,
                                POLICY
                        )
                )
        ).isInstanceOf(IllegalTransactionStateException.class);

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status ->
                        issuer.resendSyntheticRecovery(
                                reference,
                                OtpPurpose.FORGOT_PASSWORD,
                                POLICY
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
        var issued = issuer.issueSyntheticRecovery(
                purpose,
                POLICY
        );

        issuer.resendSyntheticRecovery(
                issued.challengeReference(),
                purpose,
                POLICY
        );

        UUID reference = UUID.randomUUID();

        OtpChallenge eligibleForRotation =
                OtpChallenge.create(
                        reference,
                        null,
                        purpose,
                        null,
                        null,
                        hasher.generateSyntheticVerifier(),
                        null,
                        null,
                        NOW.plusSeconds(180),
                        NOW.minusSeconds(120)
                );

        repository.saveAndFlush(eligibleForRotation);

        var rotated = issuer.resendSyntheticRecovery(
                reference,
                purpose,
                POLICY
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
                        POLICY
                );
            } else {
                issuer.issueLogin(
                        owner.getId(),
                        EMAIL,
                        POLICY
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
                POLICY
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
                            POLICY
                    );
                } else {
                    issuer.issueLogin(
                            owner.getId(),
                            EMAIL,
                            POLICY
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
                null,
                EMAIL,
                POLICY
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> issuer.issueLogin(
                UUID.randomUUID(),
                EMAIL,
                POLICY
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "not-an-email",
            "Name <customer@example.com>",
            "customer@example.com\r\nBcc: other@example.com"
    })
    void rejectsInvalidDeliveryDestination(String email) {
        UUID ownerId = createOwner().getId();

        assertThatThrownBy(() -> issuer.issueLogin(
                ownerId,
                email,
                POLICY
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(countChallenges(ownerId)).isZero();
    }

    @Test
    void rejectsMissingEffectivePolicy() {
        UUID ownerId = createOwner().getId();

        assertThatThrownBy(() -> issuer.issueLogin(
                ownerId,
                EMAIL,
                null
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(countChallenges(ownerId)).isZero();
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

        assertThatThrownBy(() -> issuer.issueRecovery(
                ownerId,
                purpose,
                EMAIL,
                POLICY
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> issuer.issueSyntheticRecovery(
                purpose,
                POLICY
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
                                ownerId,
                                EMAIL,
                                POLICY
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
                delivery
        );

        assertThat(delivery.toString())
                .doesNotContain(EMAIL, code);

        assertThat(issued.toString())
                .doesNotContain(EMAIL, code);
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
        assertThat(stored.getContextPayload()).isNull();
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
                null,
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
                ownerId,
                EMAIL,
                POLICY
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
                    ownerId,
                    EMAIL,
                    POLICY
            );
        }

        return issuer.issueRecovery(
                ownerId,
                purpose,
                EMAIL,
                POLICY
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
                    POLICY
            );
        }

        return issuer.resendRecovery(
                ownerId,
                reference,
                purpose,
                POLICY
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
                null,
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