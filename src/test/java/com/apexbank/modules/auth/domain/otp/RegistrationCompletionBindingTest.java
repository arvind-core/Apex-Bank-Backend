package com.apexbank.modules.auth.domain.otp;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;

class RegistrationCompletionBindingTest {

    private static final Instant NOW =
            Instant.parse("2026-12-07T10:00:00Z");

    private static final Instant DEADLINE =
            NOW.plusSeconds(120);

    private static final String FINGERPRINT =
            "a".repeat(64);

    private static final String KEY_DIGEST =
            "b".repeat(64);

    private static final String OTHER_KEY =
            "c".repeat(64);

    @Test
    void bindsCompletionKeyWithoutChangingRegistrationSnapshot() {

        OtpChallenge challenge = verifiedRegistration();

        var originalContext = challenge.getContextPayload();

        String originalCodeHash = challenge.getCodeHash();

        challenge.bindRegistrationCompletion(
                FINGERPRINT,
                KEY_DIGEST,
                NOW.plusSeconds(1)
        );

        assertThat(challenge.getIdempotencyKey())
                .isEqualTo(KEY_DIGEST);

        assertThat(challenge.getRequestFingerprint())
                .isEqualTo(FINGERPRINT);

        assertThat(challenge.getContextPayload())
                .isEqualTo(originalContext);

        assertThat(challenge.getCodeHash())
                .isEqualTo(originalCodeHash);

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(challenge.getExpiresAt())
                .isEqualTo(DEADLINE);

        assertThat(challenge.getUpdatedAt())
                .isEqualTo(NOW.plusSeconds(1));

        assertThat(challenge.getConsumedAt()).isNull();
    }

    @Test
    void repeatedIdenticalBindingDoesNotChangeTimestamp() {

        OtpChallenge challenge = verifiedRegistration();

        challenge.bindRegistrationCompletion(
                FINGERPRINT,
                KEY_DIGEST,
                NOW.plusSeconds(1)
        );

        challenge.bindRegistrationCompletion(
                FINGERPRINT,
                KEY_DIGEST,
                NOW.plusSeconds(2)
        );

        assertThat(challenge.getUpdatedAt())
                .isEqualTo(NOW.plusSeconds(1));

        assertThat(challenge.getIdempotencyKey())
                .isEqualTo(KEY_DIGEST);
    }

    @Test
    void cannotReplaceEstablishedCompletionKey() {

        OtpChallenge challenge = verifiedRegistration();

        challenge.bindRegistrationCompletion(
                FINGERPRINT,
                KEY_DIGEST,
                NOW.plusSeconds(1)
        );

        assertThatThrownBy(() ->
                challenge.bindRegistrationCompletion(
                        FINGERPRINT,
                        OTHER_KEY,
                        NOW.plusSeconds(2)
                )
        ).isInstanceOf(IllegalStateException.class);

        assertThat(challenge.getIdempotencyKey())
                .isEqualTo(KEY_DIGEST);

        assertThat(challenge.getUpdatedAt())
                .isEqualTo(NOW.plusSeconds(1));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            " ",
            "invalid-fingerprint",
            "ABCDEF"
    })
    void rejectsMalformedExpectedFingerprint(String fingerprint) {

        OtpChallenge challenge = verifiedRegistration();

        assertThatThrownBy(() ->
                challenge.bindRegistrationCompletion(
                        fingerprint,
                        KEY_DIGEST,
                        NOW
                )
        ).isInstanceOf(IllegalArgumentException.class);

        assertThat(challenge.getIdempotencyKey()).isNull();

        assertThat(challenge.getRequestFingerprint())
                .isEqualTo(FINGERPRINT);
    }

    @Test
    void rejectsDifferentCanonicalFingerprint() {

        OtpChallenge challenge = verifiedRegistration();

        assertThatThrownBy(() ->
                challenge.bindRegistrationCompletion(
                        "d".repeat(64),
                        KEY_DIGEST,
                        NOW
                )
        ).isInstanceOf(IllegalArgumentException.class);

        assertThat(challenge.getIdempotencyKey()).isNull();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            " ",
            "raw-client-idempotency-key",
            "ABCDEF"
    })
    void rejectsMalformedCompletionKeyDigest(String digest) {

        OtpChallenge challenge = verifiedRegistration();

        assertThatThrownBy(() ->
                challenge.bindRegistrationCompletion(
                        FINGERPRINT,
                        digest,
                        NOW
                )
        ).isInstanceOf(IllegalArgumentException.class);

        assertThat(challenge.getIdempotencyKey()).isNull();
    }

    @Test
    void rejectsUppercaseHexadecimalDigest() {

        OtpChallenge challenge = verifiedRegistration();

        assertThatThrownBy(() ->
                challenge.bindRegistrationCompletion(
                        FINGERPRINT,
                        "B".repeat(64),
                        NOW
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void pendingRegistrationCannotBeBound() {

        OtpChallenge challenge = registration();

        assertThatThrownBy(() ->
                challenge.bindRegistrationCompletion(
                        FINGERPRINT,
                        KEY_DIGEST,
                        NOW
                )
        ).isInstanceOf(IllegalStateException.class);

        assertThat(challenge.getIdempotencyKey()).isNull();
    }

    @Test
    void rejectsBindingAtExactExpirationBoundary() {

        OtpChallenge challenge = verifiedRegistration();

        assertThatThrownBy(() ->
                challenge.bindRegistrationCompletion(
                        FINGERPRINT,
                        KEY_DIGEST,
                        DEADLINE
                )
        ).isInstanceOf(IllegalStateException.class);

        assertThat(challenge.getIdempotencyKey()).isNull();
    }

    @Test
    void rejectsBackwardTransitionTimestamp() {

        OtpChallenge challenge = verifiedRegistration();

        assertThatThrownBy(() ->
                challenge.bindRegistrationCompletion(
                        FINGERPRINT,
                        KEY_DIGEST,
                        NOW.minusSeconds(1)
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNonRegistrationPurpose() {

        UserAccount owner = UserAccount.create(
                "test-owner",
                "test-hash",
                UserRole.CUSTOMER,
                NOW
        );

        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                owner,
                OtpPurpose.LOGIN,
                "owner@example.com",
                null,
                "test-code-hash",
                FINGERPRINT,
                null,
                NOW.plusSeconds(300),
                NOW
        );

        challenge.markVerified(NOW, DEADLINE);

        assertThatThrownBy(() ->
                challenge.bindRegistrationCompletion(
                        FINGERPRINT,
                        KEY_DIGEST,
                        NOW
                )
        ).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void consumptionRemovesContextAndPreventsFurtherBinding() {

        OtpChallenge challenge = verifiedRegistration();

        challenge.bindRegistrationCompletion(
                FINGERPRINT,
                KEY_DIGEST,
                NOW
        );

        challenge.markConsumed(NOW.plusSeconds(1));

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.CONSUMED);

        assertThat(challenge.getContextPayload()).isNull();

        assertThat(challenge.getRequestFingerprint())
                .isEqualTo(FINGERPRINT);

        assertThat(challenge.getIdempotencyKey())
                .isEqualTo(KEY_DIGEST);

        assertThatThrownBy(() ->
                challenge.bindRegistrationCompletion(
                        FINGERPRINT,
                        KEY_DIGEST,
                        NOW.plusSeconds(2)
                )
        ).isInstanceOf(IllegalStateException.class);
    }

    private static OtpChallenge verifiedRegistration() {

        OtpChallenge challenge = registration();

        challenge.markVerified(NOW, DEADLINE);

        return challenge;
    }

    private static OtpChallenge registration() {

        return OtpChallenge.create(
                UUID.randomUUID(),
                null,
                OtpPurpose.REGISTER_CUSTOMER,
                "customer@example.com",
                Map.of("version", 1),
                "test-code-hash",
                FINGERPRINT,
                null,
                NOW.plusSeconds(300),
                NOW
        );
    }
}