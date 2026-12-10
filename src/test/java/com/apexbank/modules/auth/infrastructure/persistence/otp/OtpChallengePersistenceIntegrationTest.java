package com.apexbank.modules.auth.infrastructure.persistence.otp;

import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
@Transactional
class OtpChallengePersistenceIntegrationTest {

    private static final Instant NOW =
            Instant.parse("2026-11-30T10:00:00Z");

    private static final Instant EXPIRES_AT =
            NOW.plusSeconds(600);

    private static final String EMAIL =
            "customer@example.com";

    private static final String CODE_HASH =
            "test-otp-hash";

    private static final String TEST_HMAC_KEY =
            "000102030405060708090a0b0c0d0e0f"
                    + "101112131415161718191a1b1c1d1e1f";

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private UserAccountRepository userAccountRepository;

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void persistsAndReloadsPendingChallenge() {
        UserAccount user = createPersistedUser();

        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                user,
                OtpPurpose.LOGIN,
                EMAIL,
                null,
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        );

        UUID reference = challenge.getChallengeReference();
        UUID userId = user.getId();

        OtpChallenge loaded = persistAndReload(challenge);

        assertThat(loaded).isNotSameAs(challenge);
        assertThat(loaded.getId()).isNotNull();
        assertThat(loaded.getId()).isNotEqualTo(reference);

        assertThat(loaded.getChallengeReference())
                .isEqualTo(reference);

        assertThat(loaded.getUserAccount().getId())
                .isEqualTo(userId);

        assertThat(loaded.getPurpose())
                .isEqualTo(OtpPurpose.LOGIN);

        assertThat(loaded.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(loaded.getTargetEmail()).isEqualTo(EMAIL);
        assertThat(loaded.getCodeHash()).isEqualTo(CODE_HASH);
        assertThat(loaded.getAttemptCount()).isZero();

        assertThat(loaded.getCreatedAt()).isEqualTo(NOW);
        assertThat(loaded.getUpdatedAt()).isEqualTo(NOW);
        assertThat(loaded.getExpiresAt()).isEqualTo(EXPIRES_AT);

        assertThat(loaded.getVerifiedAt()).isNull();
        assertThat(loaded.getConsumedAt()).isNull();
        assertThat(loaded.getContextPayload()).isNull();
        assertThat(loaded.getRequestFingerprint()).isNull();
        assertThat(loaded.getIdempotencyKey()).isNull();
        assertThat(loaded.isSynthetic()).isFalse();

        Boolean correctDatabaseValues = jdbcClient.sql("""
                        SELECT purpose = 'LOGIN'
                            AND status = 'PENDING'
                            AND code_hash = :codeHash
                            AND user_account_id = :userId
                        FROM otp_challenge
                        WHERE id = :id
                        """)
                .param("id", loaded.getId())
                .param("codeHash", CODE_HASH)
                .param("userId", userId)
                .query(Boolean.class)
                .single();

        assertThat(correctDatabaseValues).isTrue();
    }

    @Test
    void persistsLifecycleTransitionsAcrossReloads() {
        OtpChallenge challenge = persistAndReload(
                createLoginChallenge()
        );

        Instant attemptedAt = NOW.plusSeconds(10);
        Instant verifiedAt = NOW.plusSeconds(20);
        Instant consumptionDeadline = NOW.plusSeconds(120);
        Instant consumedAt = NOW.plusSeconds(30);

        challenge.recordFailedAttempt(attemptedAt);

        challenge = flushAndReload(challenge.getId());

        assertThat(challenge.getAttemptCount()).isEqualTo(1);
        assertThat(challenge.getUpdatedAt()).isEqualTo(attemptedAt);

        challenge.markVerified(
                verifiedAt,
                consumptionDeadline
        );

        challenge = flushAndReload(challenge.getId());

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(challenge.getVerifiedAt())
                .isEqualTo(verifiedAt);

        assertThat(challenge.getExpiresAt())
                .isEqualTo(consumptionDeadline);

        assertThat(challenge.getConsumedAt()).isNull();

        challenge.markConsumed(consumedAt);

        OtpChallenge consumed = flushAndReload(
                challenge.getId()
        );

        assertThat(consumed.getStatus())
                .isEqualTo(OtpChallengeStatus.CONSUMED);

        assertThat(consumed.getVerifiedAt())
                .isEqualTo(verifiedAt);

        assertThat(consumed.getConsumedAt())
                .isEqualTo(consumedAt);

        assertThat(consumed.getUpdatedAt())
                .isEqualTo(consumedAt);

        assertThat(consumed.getAttemptCount()).isEqualTo(1);

        assertThatThrownBy(() ->
                consumed.markConsumed(NOW.plusSeconds(40))
        ).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void persistsRegistrationAndClearsContextOnConsumption() {
        Map<String, Object> registrationContext = Map.of(
                "loginId", "pending-customer",
                "passwordHash", "test-password-hash"
        );

        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                null,
                OtpPurpose.REGISTER_CUSTOMER,
                EMAIL,
                registrationContext,
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        );

        challenge = persistAndReload(challenge);

        assertThat(challenge.getUserAccount()).isNull();
        assertThat(challenge.isSynthetic()).isFalse();

        assertThat(challenge.getContextPayload())
                .isEqualTo(registrationContext);

        challenge.markVerified(
                NOW.plusSeconds(10),
                NOW.plusSeconds(120)
        );

        challenge = flushAndReload(challenge.getId());

        assertThat(challenge.getContextPayload())
                .isEqualTo(registrationContext);

        challenge.markConsumed(NOW.plusSeconds(20));

        OtpChallenge consumed = flushAndReload(
                challenge.getId()
        );

        assertThat(consumed.getStatus())
                .isEqualTo(OtpChallengeStatus.CONSUMED);

        assertThat(consumed.getContextPayload()).isNull();
        assertThat(consumed.getUserAccount()).isNull();

        Boolean contextRemoved = jdbcClient.sql("""
                        SELECT context_payload IS NULL
                            AND user_account_id IS NULL
                            AND status = 'CONSUMED'
                        FROM otp_challenge
                        WHERE id = :id
                        """)
                .param("id", consumed.getId())
                .query(Boolean.class)
                .single();

        assertThat(contextRemoved).isTrue();
    }

    @Test
    void persistsOwnerlessSyntheticChallenge() {
        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                null,
                OtpPurpose.FORGOT_PASSWORD,
                null,
                null,
                "test-synthetic-hash",
                null,
                null,
                EXPIRES_AT,
                NOW
        );

        OtpChallenge loaded = persistAndReload(challenge);

        assertThat(loaded.isSynthetic()).isTrue();
        assertThat(loaded.getUserAccount()).isNull();
        assertThat(loaded.getTargetEmail()).isNull();

        loaded.recordFailedAttempt(NOW.plusSeconds(10));

        OtpChallenge reloaded = flushAndReload(loaded.getId());

        assertThat(reloaded.getAttemptCount()).isEqualTo(1);

        assertThat(reloaded.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThatThrownBy(() -> reloaded.markVerified(
                NOW.plusSeconds(20),
                NOW.plusSeconds(120)
        )).isInstanceOf(IllegalStateException.class);

        assertThat(reloaded.getVerifiedAt()).isNull();
        assertThat(reloaded.getConsumedAt()).isNull();
    }

    @Test
    void preservesProtectedJsonContextAndBindingAfterReload() {
        Map<String, Object> context = Map.of(
                "amount", 25000,
                "recipient", Map.of(
                        "accountId", "test-account"
                ),
                "tags", List.of("transfer"),
                "requiresConfirmation", true
        );

        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                createPersistedUser(),
                OtpPurpose.UPI_TRANSFER,
                EMAIL,
                context,
                CODE_HASH,
                "test-request-fingerprint",
                "test-idempotency-key",
                EXPIRES_AT,
                NOW
        );

        OtpChallenge loaded = persistAndReload(challenge);

        assertThat(loaded.getContextPayload())
                .isEqualTo(context);

        assertThat(loaded.getRequestFingerprint())
                .isEqualTo("test-request-fingerprint");

        assertThat(loaded.getIdempotencyKey())
                .isEqualTo("test-idempotency-key");

        assertThatThrownBy(() ->
                loaded.getContextPayload().clear()
        ).isInstanceOf(UnsupportedOperationException.class);

        assertThatThrownBy(() ->
                ((Map<?, ?>) loaded.getContextPayload()
                        .get("recipient")).clear()
        ).isInstanceOf(UnsupportedOperationException.class);

        assertThatThrownBy(() ->
                ((List<?>) loaded.getContextPayload()
                        .get("tags")).clear()
        ).isInstanceOf(UnsupportedOperationException.class);

        OtpChallenge reloaded = flushAndReload(loaded.getId());

        assertThat(reloaded.getContextPayload())
                .isEqualTo(context);

        assertThat(reloaded.toString())
                .doesNotContain(
                        EMAIL,
                        CODE_HASH,
                        "test-account",
                        "test-request-fingerprint",
                        "test-idempotency-key"
                );

        Boolean jsonPreserved = jdbcClient.sql("""
                        SELECT context_payload @>
                            '{
                                "amount": 25000,
                                "recipient": {
                                    "accountId": "test-account"
                                },
                                "tags": ["transfer"],
                                "requiresConfirmation": true
                            }'::JSONB
                        FROM otp_challenge
                        WHERE id = :id
                        """)
                .param("id", reloaded.getId())
                .query(Boolean.class)
                .single();

        assertThat(jsonPreserved).isTrue();
    }

    @Test
    void usesPersistentIdentityForEquality() {
        OtpChallenge original = createLoginChallenge();
        OtpChallenge other = createLoginChallenge();

        assertThat(original).isNotEqualTo(other);

        int hashBeforePersistence = original.hashCode();

        OtpChallenge loaded = persistAndReload(original);

        assertThat(original).isEqualTo(loaded);
        assertThat(loaded).isEqualTo(original);

        assertThat(original.hashCode())
                .isEqualTo(hashBeforePersistence);

        assertThat(loaded.hashCode())
                .isEqualTo(original.hashCode());
    }

    @Test
    void persistsBoundVerifierAndMatchesCodeAfterReload() {
        UUID reference = UUID.fromString(
                "123e4567-e89b-12d3-a456-426614174000"
        );

        String code = "004729";

        HmacOtpCodeHasher hasher = createTestHasher();

        String verifier = hasher.hash(
                reference,
                OtpPurpose.LOGIN,
                code
        );

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                createPersistedUser(),
                OtpPurpose.LOGIN,
                EMAIL,
                null,
                verifier,
                null,
                null,
                EXPIRES_AT,
                NOW
        );

        OtpChallenge loaded = persistAndReload(challenge);

        assertThat(loaded.getChallengeReference())
                .isEqualTo(reference);

        assertThat(loaded.getCodeHash())
                .isEqualTo(verifier)
                .isNotEqualTo(code)
                .matches("[0-9a-f]{64}");

        assertThat(hasher.matches(
                loaded.getChallengeReference(),
                loaded.getPurpose(),
                code,
                loaded.getCodeHash()
        )).isTrue();

        assertThat(hasher.matches(
                loaded.getChallengeReference(),
                loaded.getPurpose(),
                "004728",
                loaded.getCodeHash()
        )).isFalse();

        assertThat(hasher.matches(
                loaded.getId(),
                loaded.getPurpose(),
                code,
                loaded.getCodeHash()
        )).isFalse();

        String storedVerifier = jdbcClient.sql("""
                    SELECT code_hash
                    FROM otp_challenge
                    WHERE id = :id
                    """)
                .param("id", loaded.getId())
                .query(String.class)
                .single();

        assertThat(storedVerifier)
                .isEqualTo(verifier)
                .isNotEqualTo(code);

        assertThat(loaded.toString())
                .doesNotContain(code, verifier);

        assertThat(loaded.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(loaded.getVerifiedAt()).isNull();
        assertThat(loaded.getAttemptCount()).isZero();
    }

    @Test
    void rejectsSyntheticVerificationEvenWhenCodeMatches() {
        UUID reference = UUID.fromString(
                "123e4567-e89b-12d3-a456-426614174001"
        );

        String code = "004729";

        HmacOtpCodeHasher hasher = createTestHasher();

        String matchingVerifier = hasher.hash(
                reference,
                OtpPurpose.FORGOT_PASSWORD,
                code
        );

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                null,
                OtpPurpose.FORGOT_PASSWORD,
                null,
                null,
                matchingVerifier,
                null,
                null,
                EXPIRES_AT,
                NOW
        );

        OtpChallenge loaded = persistAndReload(challenge);

        assertThat(loaded.isSynthetic()).isTrue();

        assertThat(hasher.matches(
                loaded.getChallengeReference(),
                loaded.getPurpose(),
                code,
                loaded.getCodeHash()
        )).isTrue();

        assertThatThrownBy(() -> loaded.markVerified(
                NOW.plusSeconds(10),
                NOW.plusSeconds(120)
        )).isInstanceOf(IllegalStateException.class);

        assertThat(loaded.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(loaded.getVerifiedAt()).isNull();
        assertThat(loaded.getConsumedAt()).isNull();
    }

    @Test
    void persistsRotatedVerifierAndInvalidatesPreviousCodeAfterReload() {
        UUID reference = UUID.randomUUID();

        String originalCode = "004729";
        String replacementCode = "835162";

        HmacOtpCodeHasher hasher = createTestHasher();

        String originalHash = hasher.hash(
                reference,
                OtpPurpose.LOGIN,
                originalCode
        );

        String replacementHash = hasher.hash(
                reference,
                OtpPurpose.LOGIN,
                replacementCode
        );

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                createPersistedUser(),
                OtpPurpose.LOGIN,
                EMAIL,
                null,
                originalHash,
                null,
                null,
                EXPIRES_AT,
                NOW
        );

        challenge = persistAndReload(challenge);

        UUID challengeId = challenge.getId();
        UUID ownerId = challenge.getUserAccount().getId();

        challenge.recordFailedAttempt(NOW.plusSeconds(10));

        Instant rotatedAt = NOW.plusSeconds(60);

        challenge.rotateCode(replacementHash, rotatedAt);

        OtpChallenge rotated = flushAndReload(challengeId);

        assertThat(rotated.getId()).isEqualTo(challengeId);

        assertThat(rotated.getChallengeReference())
                .isEqualTo(reference);

        assertThat(rotated.getUserAccount().getId())
                .isEqualTo(ownerId);

        assertThat(rotated.getCodeHash())
                .isEqualTo(replacementHash)
                .isNotEqualTo(originalHash)
                .isNotEqualTo(replacementCode);

        assertThat(rotated.getLastCodeIssuedAt())
                .isEqualTo(rotatedAt);

        assertThat(rotated.getUpdatedAt())
                .isEqualTo(rotatedAt);

        assertThat(rotated.getCreatedAt()).isEqualTo(NOW);
        assertThat(rotated.getExpiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(rotated.getAttemptCount()).isEqualTo(1);

        assertThat(rotated.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(hasher.matches(
                rotated.getChallengeReference(),
                rotated.getPurpose(),
                originalCode,
                rotated.getCodeHash()
        )).isFalse();

        assertThat(hasher.matches(
                rotated.getChallengeReference(),
                rotated.getPurpose(),
                replacementCode,
                rotated.getCodeHash()
        )).isTrue();
    }

    // Test helpers

    private UserAccount createPersistedUser() {
        return userAccountRepository.saveAndFlush(
                UserAccount.create(
                        "otp-test-" + UUID.randomUUID(),
                        "test-password-hash",
                        UserRole.CUSTOMER,
                        NOW
                )
        );
    }

    private OtpChallenge createLoginChallenge() {
        return OtpChallenge.create(
                UUID.randomUUID(),
                createPersistedUser(),
                OtpPurpose.LOGIN,
                EMAIL,
                null,
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        );
    }

    private OtpChallenge persistAndReload(
            OtpChallenge challenge
    ) {
        assertThatCode(() ->
                entityManager.getMetamodel()
                        .entity(OtpChallenge.class)
        )
                .as("OtpChallenge must be a managed JPA entity")
                .doesNotThrowAnyException();

        entityManager.persist(challenge);
        entityManager.flush();

        assertThat(challenge.getId()).isNotNull();

        return flushAndReload(challenge.getId());
    }

    private OtpChallenge flushAndReload(UUID id) {
        entityManager.flush();
        entityManager.clear();

        OtpChallenge reloaded = entityManager.find(
                OtpChallenge.class,
                id
        );

        assertThat(reloaded).isNotNull();

        return reloaded;
    }

    private HmacOtpCodeHasher createTestHasher() {
        return new HmacOtpCodeHasher(
                HexFormat.of().parseHex(TEST_HMAC_KEY),
                new SecureRandom()
        );
    }
}
