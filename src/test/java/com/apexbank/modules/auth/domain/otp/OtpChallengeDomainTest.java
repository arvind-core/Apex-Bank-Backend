package com.apexbank.modules.auth.domain.otp;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OtpChallengeDomainTest {

    private static final Instant NOW =
            Instant.parse("2026-11-30T10:00:00Z");

    private static final Instant EXPIRES_AT =
            NOW.plusSeconds(600);

    private static final String EMAIL =
            "customer@example.com";

    private static final String CODE_HASH =
            "test-otp-hash";

    // Challenge construction

    @Test
    void createsPendingChallengeWithExpectedInitialState() {
        UserAccount userAccount = createUserAccount();

        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                userAccount,
                OtpPurpose.LOGIN,
                "  CUSTOMER@EXAMPLE.COM  ",
                null,
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        );

        assertThat(challenge.getId()).isNull();
        assertThat(challenge.getChallengeReference()).isNotNull();
        assertThat(challenge.getUserAccount()).isSameAs(userAccount);
        assertThat(challenge.getPurpose()).isEqualTo(OtpPurpose.LOGIN);
        assertThat(challenge.getTargetEmail()).isEqualTo(EMAIL);
        assertThat(challenge.getCodeHash()).isEqualTo(CODE_HASH);
        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(challenge.getAttemptCount()).isZero();
        assertThat(challenge.getCreatedAt()).isEqualTo(NOW);
        assertThat(challenge.getUpdatedAt()).isEqualTo(NOW);
        assertThat(challenge.getExpiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(challenge.getVerifiedAt()).isNull();
        assertThat(challenge.getConsumedAt()).isNull();
        assertThat(challenge.getContextPayload()).isNull();
        assertThat(challenge.isSynthetic()).isFalse();
    }

    @Test
    void preservesIndependentChallengeReferences() {
        UUID firstReference = UUID.fromString(
                "123e4567-e89b-12d3-a456-426614174000"
        );

        UUID secondReference = UUID.fromString(
                "123e4567-e89b-12d3-a456-426614174001"
        );

        OtpChallenge first = OtpChallenge.create(
                firstReference,
                createUserAccount(),
                OtpPurpose.LOGIN,
                EMAIL,
                null,
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        );

        OtpChallenge second = OtpChallenge.create(
                secondReference,
                createUserAccount(),
                OtpPurpose.LOGIN,
                EMAIL,
                null,
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        );

        assertThat(first.getChallengeReference())
                .isEqualTo(firstReference)
                .isNotEqualTo(second.getChallengeReference());

        assertThat(second.getChallengeReference())
                .isEqualTo(secondReference);
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {"FORGOT_USER_ID", "FORGOT_PASSWORD"}
    )
    void recognizesOwnerlessRecoveryAsSynthetic(OtpPurpose purpose) {
        OtpChallenge challenge = createSyntheticChallenge(purpose);

        assertThat(challenge.isSynthetic()).isTrue();
        assertThat(challenge.getUserAccount()).isNull();
        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {"FORGOT_USER_ID", "FORGOT_PASSWORD"}
    )
    void recognizesRecoveryWithExistingUserAsReal(OtpPurpose purpose) {
        UserAccount user = createUserAccount();

        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                user,
                purpose,
                EMAIL,
                null,
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        );

        assertThat(challenge.getUserAccount()).isSameAs(user);
        assertThat(challenge.isSynthetic()).isFalse();
    }

    @Test
    void ownerlessRegistrationIsNotSynthetic() {
        OtpChallenge challenge = createRegistrationChallenge();

        assertThat(challenge.getUserAccount()).isNull();
        assertThat(challenge.isSynthetic()).isFalse();
        assertThat(challenge.getContextPayload())
                .containsEntry("passwordHash", "test-password-hash");
    }

    // Construction validation

    @Test
    void rejectsAuthenticatedChallengeWithoutUserAccount() {
        assertThatThrownBy(() -> OtpChallenge.create(
                UUID.randomUUID(),
                null,
                OtpPurpose.LOGIN,
                EMAIL,
                null,
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsRegistrationWithExistingUserAccount() {
        assertThatThrownBy(() -> OtpChallenge.create(
                UUID.randomUUID(),
                createUserAccount(),
                OtpPurpose.REGISTER_CUSTOMER,
                EMAIL,
                registrationContext(),
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMissingPurpose() {
        assertThatThrownBy(() -> OtpChallenge.create(
                UUID.randomUUID(),
                createUserAccount(),
                null,
                EMAIL,
                null,
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t\n "})
    void rejectsMissingOrBlankCodeHash(String codeHash) {
        assertThatThrownBy(() -> OtpChallenge.create(
                UUID.randomUUID(),
                createUserAccount(),
                OtpPurpose.LOGIN,
                EMAIL,
                null,
                codeHash,
                null,
                null,
                EXPIRES_AT,
                NOW
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void rejectsMissingOrBlankEmailForRealChallenge(String email) {
        assertThatThrownBy(() -> OtpChallenge.create(
                UUID.randomUUID(),
                createUserAccount(),
                OtpPurpose.LOGIN,
                email,
                null,
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsRegistrationWithoutContext() {
        assertThatThrownBy(() -> OtpChallenge.create(
                UUID.randomUUID(),
                null,
                OtpPurpose.REGISTER_CUSTOMER,
                EMAIL,
                null,
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNonFutureInitialExpiry() {
        assertThatThrownBy(() -> OtpChallenge.create(
                UUID.randomUUID(),
                createUserAccount(),
                OtpPurpose.LOGIN,
                EMAIL,
                null,
                CODE_HASH,
                null,
                null,
                NOW,
                NOW
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsBlankRequestFingerprint() {
        assertThatThrownBy(() -> OtpChallenge.create(
                UUID.randomUUID(),
                createUserAccount(),
                OtpPurpose.UPI_TRANSFER,
                EMAIL,
                null,
                CODE_HASH,
                "   ",
                "test-idempotency-key",
                EXPIRES_AT,
                NOW
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsBlankIdempotencyKey() {
        assertThatThrownBy(() -> OtpChallenge.create(
                UUID.randomUUID(),
                createUserAccount(),
                OtpPurpose.UPI_TRANSFER,
                EMAIL,
                null,
                CODE_HASH,
                "test-fingerprint",
                "   ",
                EXPIRES_AT,
                NOW
        )).isInstanceOf(IllegalArgumentException.class);
    }

    // Expiry and attempts

    @Test
    void evaluatesExclusiveExpiryBoundary() {
        OtpChallenge challenge = createLoginChallenge();

        assertThat(challenge.isExpiredAt(EXPIRES_AT.minusSeconds(1)))
                .isFalse();

        assertThat(challenge.isExpiredAt(EXPIRES_AT)).isTrue();

        assertThat(challenge.isExpiredAt(EXPIRES_AT.plusSeconds(1)))
                .isTrue();
    }

    @Test
    void recordsFailedAttemptsAndUpdatesTimestamp() {
        OtpChallenge challenge = createLoginChallenge();

        challenge.recordFailedAttempt(NOW.plusSeconds(10));
        challenge.recordFailedAttempt(NOW.plusSeconds(20));

        assertThat(challenge.getAttemptCount()).isEqualTo(2);
        assertThat(challenge.getUpdatedAt())
                .isEqualTo(NOW.plusSeconds(20));
        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(challenge.getExpiresAt()).isEqualTo(EXPIRES_AT);
    }

    @Test
    void rejectsFailedAttemptAfterExpiry() {
        OtpChallenge challenge = createLoginChallenge();

        assertThatThrownBy(() ->
                challenge.recordFailedAttempt(EXPIRES_AT)
        ).isInstanceOf(IllegalStateException.class);

        assertThat(challenge.getAttemptCount()).isZero();
    }

    @Test
    void rejectsFailedAttemptAfterVerification() {
        OtpChallenge challenge = createVerifiedChallenge();

        assertThatThrownBy(() ->
                challenge.recordFailedAttempt(NOW.plusSeconds(20))
        ).isInstanceOf(IllegalStateException.class);
    }

    // Code rotation

    @Test
    void rotatesPendingCodeWithoutResettingChallengeState() {
        OtpChallenge challenge = createLoginChallenge();

        UUID reference = challenge.getChallengeReference();
        UserAccount owner = challenge.getUserAccount();

        challenge.recordFailedAttempt(NOW.plusSeconds(10));

        Instant rotatedAt = NOW.plusSeconds(60);
        String replacementHash = "replacement-otp-hash";

        challenge.rotateCode(replacementHash, rotatedAt);

        assertThat(challenge.getCodeHash())
                .isEqualTo(replacementHash);

        assertThat(challenge.getLastCodeIssuedAt())
                .isEqualTo(rotatedAt);

        assertThat(challenge.getUpdatedAt())
                .isEqualTo(rotatedAt);

        assertThat(challenge.getChallengeReference())
                .isEqualTo(reference);

        assertThat(challenge.getUserAccount())
                .isSameAs(owner);

        assertThat(challenge.getPurpose())
                .isEqualTo(OtpPurpose.LOGIN);

        assertThat(challenge.getTargetEmail())
                .isEqualTo(EMAIL);

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(challenge.getAttemptCount()).isEqualTo(1);
        assertThat(challenge.getCreatedAt()).isEqualTo(NOW);
        assertThat(challenge.getExpiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(challenge.getVerifiedAt()).isNull();
        assertThat(challenge.getConsumedAt()).isNull();
    }

    @Test
    void rejectsCodeRotationAtExpiryBoundary() {
        OtpChallenge challenge = createLoginChallenge();

        assertThatThrownBy(() -> challenge.rotateCode(
                "replacement-otp-hash",
                EXPIRES_AT
        )).isInstanceOf(IllegalStateException.class);

        assertThat(challenge.getCodeHash()).isEqualTo(CODE_HASH);

        assertThat(challenge.getLastCodeIssuedAt())
                .isEqualTo(NOW);
    }

    @Test
    void rejectsCodeRotationAfterVerification() {
        OtpChallenge challenge = createVerifiedChallenge();

        assertThatThrownBy(() -> challenge.rotateCode(
                "replacement-otp-hash",
                NOW.plusSeconds(60)
        )).isInstanceOf(IllegalStateException.class);

        assertThat(challenge.getCodeHash()).isEqualTo(CODE_HASH);

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);
    }

    @Test
    void rejectsCodeRotationAfterConsumption() {
        OtpChallenge challenge = createVerifiedChallenge();

        challenge.markConsumed(NOW.plusSeconds(20));

        assertThatThrownBy(() -> challenge.rotateCode(
                "replacement-otp-hash",
                NOW.plusSeconds(60)
        )).isInstanceOf(IllegalStateException.class);

        assertThat(challenge.getCodeHash()).isEqualTo(CODE_HASH);

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.CONSUMED);
    }

    @Test
    void rejectsRotationWithIdenticalCodeHash() {
        OtpChallenge challenge = createLoginChallenge();

        challenge.recordFailedAttempt(NOW.plusSeconds(10));

        assertThatThrownBy(() -> challenge.rotateCode(
                CODE_HASH,
                NOW.plusSeconds(60)
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(challenge.getCodeHash()).isEqualTo(CODE_HASH);

        assertThat(challenge.getLastCodeIssuedAt())
                .isEqualTo(NOW);

        assertThat(challenge.getUpdatedAt())
                .isEqualTo(NOW.plusSeconds(10));

        assertThat(challenge.getAttemptCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void rejectsMissingOrBlankReplacementCodeHash(String hash) {
        OtpChallenge challenge = createLoginChallenge();

        assertThatThrownBy(() -> challenge.rotateCode(
                hash,
                NOW.plusSeconds(60)
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(challenge.getCodeHash()).isEqualTo(CODE_HASH);

        assertThat(challenge.getLastCodeIssuedAt())
                .isEqualTo(NOW);

        assertThat(challenge.getUpdatedAt()).isEqualTo(NOW);
    }

    @Test
    void rejectsBackwardsCodeRotationTimestamp() {
        OtpChallenge challenge = createLoginChallenge();

        challenge.recordFailedAttempt(NOW.plusSeconds(30));

        assertThatThrownBy(() -> challenge.rotateCode(
                "replacement-otp-hash",
                NOW.plusSeconds(20)
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(challenge.getCodeHash()).isEqualTo(CODE_HASH);

        assertThat(challenge.getLastCodeIssuedAt())
                .isEqualTo(NOW);

        assertThat(challenge.getUpdatedAt())
                .isEqualTo(NOW.plusSeconds(30));
    }

    @Test
    void rotatesSyntheticChallengeWithoutMakingItVerifiable() {
        OtpChallenge challenge =
                createSyntheticChallenge(OtpPurpose.FORGOT_PASSWORD);

        challenge.recordFailedAttempt(NOW.plusSeconds(10));

        Instant rotatedAt = NOW.plusSeconds(60);

        challenge.rotateCode(
                "replacement-synthetic-hash",
                rotatedAt
        );

        assertThat(challenge.isSynthetic()).isTrue();
        assertThat(challenge.getUserAccount()).isNull();
        assertThat(challenge.getTargetEmail()).isNull();

        assertThat(challenge.getCodeHash())
                .isEqualTo("replacement-synthetic-hash");

        assertThat(challenge.getLastCodeIssuedAt())
                .isEqualTo(rotatedAt);

        assertThat(challenge.getAttemptCount()).isEqualTo(1);
        assertThat(challenge.getExpiresAt()).isEqualTo(EXPIRES_AT);

        assertThatThrownBy(() -> challenge.markVerified(
                NOW.plusSeconds(70),
                NOW.plusSeconds(190)
        )).isInstanceOf(IllegalStateException.class);

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(challenge.getVerifiedAt()).isNull();
    }

    @Test
    void preservesOperationBindingsDuringCodeRotation() {
        Map<String, Object> context = Map.of(
                "amount", 25000,
                "recipient", "test-recipient"
        );

        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                createUserAccount(),
                OtpPurpose.UPI_TRANSFER,
                EMAIL,
                context,
                CODE_HASH,
                "test-request-fingerprint",
                "test-idempotency-key",
                EXPIRES_AT,
                NOW
        );

        UUID reference = challenge.getChallengeReference();

        challenge.rotateCode(
                "replacement-otp-hash",
                NOW.plusSeconds(60)
        );

        assertThat(challenge.getChallengeReference())
                .isEqualTo(reference);

        assertThat(challenge.getPurpose())
                .isEqualTo(OtpPurpose.UPI_TRANSFER);

        assertThat(challenge.getContextPayload())
                .isEqualTo(context);

        assertThat(challenge.getRequestFingerprint())
                .isEqualTo("test-request-fingerprint");

        assertThat(challenge.getIdempotencyKey())
                .isEqualTo("test-idempotency-key");
    }

    // Verification

    @Test
    void marksPendingChallengeVerifiedWithNewDeadline() {
        OtpChallenge challenge = createLoginChallenge();

        Instant verifiedAt = NOW.plusSeconds(30);
        Instant consumptionDeadline = verifiedAt.plusSeconds(120);

        challenge.recordFailedAttempt(NOW.plusSeconds(10));
        challenge.markVerified(verifiedAt, consumptionDeadline);

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(challenge.getVerifiedAt()).isEqualTo(verifiedAt);
        assertThat(challenge.getUpdatedAt()).isEqualTo(verifiedAt);
        assertThat(challenge.getExpiresAt())
                .isEqualTo(consumptionDeadline);
        assertThat(challenge.getConsumedAt()).isNull();
        assertThat(challenge.getAttemptCount()).isEqualTo(1);
    }

    @Test
    void rejectsVerificationAtOtpExpiryBoundary() {
        OtpChallenge challenge = createLoginChallenge();

        assertThatThrownBy(() -> challenge.markVerified(
                EXPIRES_AT,
                EXPIRES_AT.plusSeconds(120)
        )).isInstanceOf(IllegalStateException.class);

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(challenge.getVerifiedAt()).isNull();
    }

    @Test
    void rejectsInvalidConsumptionDeadline() {
        OtpChallenge challenge = createLoginChallenge();
        Instant verifiedAt = NOW.plusSeconds(30);

        assertThatThrownBy(() -> challenge.markVerified(
                verifiedAt,
                verifiedAt
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {"FORGOT_USER_ID", "FORGOT_PASSWORD"}
    )
    void rejectsSuccessfulSyntheticVerification(OtpPurpose purpose) {
        OtpChallenge challenge = createSyntheticChallenge(purpose);

        challenge.recordFailedAttempt(NOW.plusSeconds(10));

        assertThatThrownBy(() -> challenge.markVerified(
                NOW.plusSeconds(20),
                NOW.plusSeconds(120)
        )).isInstanceOf(IllegalStateException.class);

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(challenge.getAttemptCount()).isEqualTo(1);
        assertThat(challenge.getVerifiedAt()).isNull();
    }

    @Test
    void rejectsRepeatedVerification() {
        OtpChallenge challenge = createVerifiedChallenge();

        assertThatThrownBy(() -> challenge.markVerified(
                NOW.plusSeconds(20),
                NOW.plusSeconds(180)
        )).isInstanceOf(IllegalStateException.class);
    }

    // Consumption

    @Test
    void rejectsConsumptionBeforeVerification() {
        OtpChallenge challenge = createLoginChallenge();

        assertThatThrownBy(() ->
                challenge.markConsumed(NOW.plusSeconds(10))
        ).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void consumesVerifiedRegistrationAndRemovesContext() {
        OtpChallenge challenge = createRegistrationChallenge();

        Instant verifiedAt = NOW.plusSeconds(10);
        Instant consumedAt = NOW.plusSeconds(20);

        challenge.markVerified(
                verifiedAt,
                NOW.plusSeconds(120)
        );

        challenge.markConsumed(consumedAt);

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.CONSUMED);
        assertThat(challenge.getVerifiedAt()).isEqualTo(verifiedAt);
        assertThat(challenge.getConsumedAt()).isEqualTo(consumedAt);
        assertThat(challenge.getUpdatedAt()).isEqualTo(consumedAt);
        assertThat(challenge.getContextPayload()).isNull();
        assertThat(challenge.getUserAccount()).isNull();
    }

    @Test
    void rejectsRepeatedConsumption() {
        OtpChallenge challenge = createVerifiedChallenge();

        challenge.markConsumed(NOW.plusSeconds(20));

        assertThatThrownBy(() ->
                challenge.markConsumed(NOW.plusSeconds(30))
        ).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsConsumptionAtVerifiedExpiryBoundary() {
        OtpChallenge challenge = createVerifiedChallenge();

        assertThatThrownBy(() ->
                challenge.markConsumed(NOW.plusSeconds(120))
        ).isInstanceOf(IllegalStateException.class);

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(challenge.getConsumedAt()).isNull();
    }

    @Test
    void rejectsBackwardsTransitionTimestamp() {
        OtpChallenge challenge = createLoginChallenge();

        challenge.recordFailedAttempt(NOW.plusSeconds(30));

        assertThatThrownBy(() -> challenge.markVerified(
                NOW.plusSeconds(20),
                NOW.plusSeconds(120)
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(challenge.getUpdatedAt())
                .isEqualTo(NOW.plusSeconds(30));
        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
    }

    // Protected context

    @Test
    void preservesOperationBindingAndDefensivelyCopiesNestedContext() {
        Map<String, Object> recipient = new HashMap<>();
        recipient.put("accountId", "original-account");

        List<String> tags = new ArrayList<>();
        tags.add("transfer");

        Map<String, Object> context = new HashMap<>();
        context.put("amount", new BigDecimal("25000.00"));
        context.put("recipient", recipient);
        context.put("tags", tags);

        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                createUserAccount(),
                OtpPurpose.UPI_TRANSFER,
                EMAIL,
                context,
                CODE_HASH,
                "test-request-fingerprint",
                "test-idempotency-key",
                EXPIRES_AT,
                NOW
        );

        // Mutate the original objects.
        recipient.put("accountId", "different-account");
        tags.add("unexpected-tag");
        context.clear();

        assertThat(challenge.getContextPayload())
                .containsEntry("amount", new BigDecimal("25000.00"))
                .containsEntry(
                        "recipient",
                        Map.of("accountId", "original-account")
                )
                .containsEntry("tags", List.of("transfer"));

        assertThat(challenge.getRequestFingerprint())
                .isEqualTo("test-request-fingerprint");

        assertThat(challenge.getIdempotencyKey())
                .isEqualTo("test-idempotency-key");

        // Prevent mutation through the getter.
        assertThatThrownBy(() ->
                challenge.getContextPayload().clear()
        ).isInstanceOf(UnsupportedOperationException.class);

        assertThatThrownBy(() ->
                ((Map<?, ?>) challenge.getContextPayload()
                        .get("recipient")).clear()
        ).isInstanceOf(UnsupportedOperationException.class);

        assertThatThrownBy(() ->
                ((List<?>) challenge.getContextPayload()
                        .get("tags")).clear()
        ).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void stringRepresentationDoesNotExposeSensitiveValues() {
        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                createUserAccount(),
                OtpPurpose.UPI_TRANSFER,
                EMAIL,
                Map.of("recipient", "sensitive-recipient"),
                CODE_HASH,
                "sensitive-fingerprint",
                "sensitive-idempotency-key",
                EXPIRES_AT,
                NOW
        );

        assertThat(challenge.toString())
                .doesNotContain(
                        EMAIL,
                        CODE_HASH,
                        "sensitive-recipient",
                        "sensitive-fingerprint",
                        "sensitive-idempotency-key"
                );
    }

    @Test
    void preservesProvidedChallengeReference() {
        UUID reference = UUID.fromString(
                "123e4567-e89b-12d3-a456-426614174000"
        );

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                createUserAccount(),
                OtpPurpose.LOGIN,
                EMAIL,
                null,
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        );

        assertThat(challenge.getChallengeReference())
                .isEqualTo(reference);

        assertThat(challenge.getId()).isNull();

        assertThat(challenge.getCodeHash())
                .isEqualTo(CODE_HASH);

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
    }

    @Test
    void rejectsMissingChallengeReference() {
        assertThatThrownBy(() -> OtpChallenge.create(
                null,
                createUserAccount(),
                OtpPurpose.LOGIN,
                EMAIL,
                null,
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        )).isInstanceOf(IllegalArgumentException.class);
    }

    // Test helpers

    private UserAccount createUserAccount() {
        return UserAccount.create(
                "otp-test-user",
                "test-password-hash",
                UserRole.CUSTOMER,
                NOW
        );
    }

    private OtpChallenge createLoginChallenge() {
        return OtpChallenge.create(
                UUID.randomUUID(),
                createUserAccount(),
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

    private OtpChallenge createSyntheticChallenge(OtpPurpose purpose) {
        return OtpChallenge.create(
                UUID.randomUUID(),
                null,
                purpose,
                purpose == OtpPurpose.FORGOT_PASSWORD
                        ? null
                        : EMAIL,
                null,
                "test-synthetic-hash",
                null,
                null,
                EXPIRES_AT,
                NOW
        );
    }

    private OtpChallenge createRegistrationChallenge() {
        return OtpChallenge.create(
                UUID.randomUUID(),
                null,
                OtpPurpose.REGISTER_CUSTOMER,
                EMAIL,
                registrationContext(),
                CODE_HASH,
                null,
                null,
                EXPIRES_AT,
                NOW
        );
    }

    private Map<String, Object> registrationContext() {
        return Map.of(
                "loginId", "pending-customer",
                "passwordHash", "test-password-hash"
        );
    }

    private OtpChallenge createVerifiedChallenge() {
        OtpChallenge challenge = createLoginChallenge();

        challenge.markVerified(
                NOW.plusSeconds(10),
                NOW.plusSeconds(120)
        );

        return challenge;
    }
}
