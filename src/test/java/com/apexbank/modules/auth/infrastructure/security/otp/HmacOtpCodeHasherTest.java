package com.apexbank.modules.auth.infrastructure.security.otp;

import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class HmacOtpCodeHasherTest {

    private static final UUID REFERENCE = UUID.fromString(
            "123e4567-e89b-12d3-a456-426614174000"
    );

    private static final UUID OTHER_REFERENCE = UUID.fromString(
            "123e4567-e89b-12d3-a456-426614174001"
    );

    private static final String CODE = "004729";

    private static final String EXPECTED_HASH =
            "5cd124ea377ccda3d98ebf21e25429dbe"
                    + "92c9f21b0729b1f7a401d5891caf0b2";

    private final HmacOtpCodeHasher hasher =
            new HmacOtpCodeHasher(
                    testKey(),
                    new SecureRandom()
            );

    // Deterministic cryptographic vectors

    @ParameterizedTest
    @CsvSource({
            "LOGIN, 004729, "
                    + "5cd124ea377ccda3d98ebf21e25429dbe"
                    + "92c9f21b0729b1f7a401d5891caf0b2",

            "FORGOT_PASSWORD, 000000, "
                    + "a6800c95a27b52f5298f8b231ed4b0c8"
                    + "b2c67c38bcfe657be190e66268ed653e"
    })
    void producesExpectedHmacSha256Verifier(
            OtpPurpose purpose,
            String code,
            String expectedHash
    ) {
        assertThat(hasher.hash(REFERENCE, purpose, code))
                .isEqualTo(expectedHash)
                .hasSize(64)
                .matches("[0-9a-f]{64}");
    }

    @Test
    void producesDeterministicVerifierForSameInput() {
        String first = hasher.hash(
                REFERENCE, OtpPurpose.LOGIN, CODE
        );

        String second = hasher.hash(
                REFERENCE, OtpPurpose.LOGIN, CODE
        );

        assertThat(first).isEqualTo(second);
    }

    // Code matching

    @Test
    void matchesCorrectCode() {
        assertThat(hasher.matches(
                REFERENCE,
                OtpPurpose.LOGIN,
                CODE,
                EXPECTED_HASH
        )).isTrue();
    }

    @Test
    void rejectsIncorrectCode() {
        assertThat(hasher.matches(
                REFERENCE,
                OtpPurpose.LOGIN,
                "004728",
                EXPECTED_HASH
        )).isFalse();
    }

    @Test
    void doesNotNormalizeAwayLeadingZeros() {
        assertThat(hasher.matches(
                REFERENCE,
                OtpPurpose.LOGIN,
                "4729",
                EXPECTED_HASH
        )).isFalse();
    }

    // Challenge and purpose binding

    @Test
    void bindsVerifierToChallengeReference() {
        String otherHash = hasher.hash(
                OTHER_REFERENCE,
                OtpPurpose.LOGIN,
                CODE
        );

        assertThat(otherHash).isNotEqualTo(EXPECTED_HASH);

        assertThat(hasher.matches(
                OTHER_REFERENCE,
                OtpPurpose.LOGIN,
                CODE,
                EXPECTED_HASH
        )).isFalse();
    }

    @Test
    void bindsVerifierToPurpose() {
        String otherHash = hasher.hash(
                REFERENCE,
                OtpPurpose.CHANGE_PASSWORD,
                CODE
        );

        assertThat(otherHash).isNotEqualTo(EXPECTED_HASH);

        assertThat(hasher.matches(
                REFERENCE,
                OtpPurpose.CHANGE_PASSWORD,
                CODE,
                EXPECTED_HASH
        )).isFalse();
    }

    @Test
    void differentSecretKeysProduceDifferentVerifiers() {
        byte[] otherKey = testKey();
        otherKey[0] = 42;

        HmacOtpCodeHasher otherHasher =
                new HmacOtpCodeHasher(
                        otherKey,
                        new SecureRandom()
                );

        assertThat(otherHasher.hash(
                REFERENCE,
                OtpPurpose.LOGIN,
                CODE
        )).isNotEqualTo(EXPECTED_HASH);

        assertThat(otherHasher.matches(
                REFERENCE,
                OtpPurpose.LOGIN,
                CODE,
                EXPECTED_HASH
        )).isFalse();
    }

    // Input validation

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            " ",
            "12a456",
            "123 456",
            "+123456",
            "１２３４５６"
    })
    void rejectsInvalidCodes(String code) {
        assertThatThrownBy(() -> hasher.hash(
                REFERENCE,
                OtpPurpose.LOGIN,
                code
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(hasher.matches(
                REFERENCE,
                OtpPurpose.LOGIN,
                code,
                EXPECTED_HASH
        )).isFalse();
    }

    @Test
    void rejectsMissingChallengeReference() {
        assertThatThrownBy(() -> hasher.hash(
                null,
                OtpPurpose.LOGIN,
                CODE
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(hasher.matches(
                null,
                OtpPurpose.LOGIN,
                CODE,
                EXPECTED_HASH
        )).isFalse();
    }

    @Test
    void rejectsMissingPurpose() {
        assertThatThrownBy(() -> hasher.hash(
                REFERENCE,
                null,
                CODE
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(hasher.matches(
                REFERENCE,
                null,
                CODE,
                EXPECTED_HASH
        )).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
            "13, d81e5d8a9cb4191a0b1f2c359611d7d353cb05b694ab60ad7a016503c4976a68",
            "64, f54300df950e9ff999cfce24c15ef4e4df90f9de733e71d991e7eb6df69f3235",
            "1024, e4974c60800b26302298c234955776224c5d51899651731d4c523eee03579ebd"
    })
    void rejectsExcessivelyLongCodeWhenMatching(
            int length,
            String matchingVerifier
    ) {
        String code = "7".repeat(length);

        assertThat(hasher.matches(
                REFERENCE,
                OtpPurpose.LOGIN,
                code,
                matchingVerifier
        )).isFalse();
    }

    @ParameterizedTest
    @ValueSource(ints = {13, 64, 1024})
    void rejectsExcessivelyLongCodeWhenHashing(int length) {
        String code = "7".repeat(length);

        assertThatThrownBy(() -> hasher.hash(
                REFERENCE,
                OtpPurpose.LOGIN,
                code
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(code);
    }

    @Test
    void supportsMaximumPermittedCodeLength() {
        String code = "012345678901";

        String verifier = hasher.hash(
                REFERENCE,
                OtpPurpose.LOGIN,
                code
        );

        assertThat(verifier)
                .matches("[0-9a-f]{64}");

        assertThat(hasher.matches(
                REFERENCE,
                OtpPurpose.LOGIN,
                code,
                verifier
        )).isTrue();
    }

    // Stored verifier validation

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            " ",
            "abcd",
            "not-a-verifier"
    })
    void rejectsMalformedVerifiers(String verifier) {
        assertThat(hasher.matches(
                REFERENCE,
                OtpPurpose.LOGIN,
                CODE,
                verifier
        )).isFalse();
    }

    @Test
    void rejectsInvalidHexadecimalVerifierOfCorrectLength() {
        assertThat(hasher.matches(
                REFERENCE,
                OtpPurpose.LOGIN,
                CODE,
                "g".repeat(64)
        )).isFalse();
    }

    @Test
    void rejectsNonCanonicalUppercaseVerifier() {
        assertThat(hasher.matches(
                REFERENCE,
                OtpPurpose.LOGIN,
                CODE,
                EXPECTED_HASH.toUpperCase(Locale.ROOT)
        )).isFalse();
    }

    @Test
    void rejectsWellFormedButIncorrectVerifier() {
        assertThat(hasher.matches(
                REFERENCE,
                OtpPurpose.LOGIN,
                CODE,
                "0".repeat(64)
        )).isFalse();
    }

    // Cryptographic key validation

    @ParameterizedTest
    @ValueSource(ints = {0, 16, 31, 33, 64})
    void rejectsIncorrectSecretKeyLength(int length) {
        byte[] invalidKey = new byte[length];

        Arrays.fill(invalidKey, (byte) 42);

        assertThatThrownBy(() ->
                new HmacOtpCodeHasher(
                        invalidKey,
                        new SecureRandom()
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMissingSecretKey() {
        assertThatThrownBy(() ->
                new HmacOtpCodeHasher(
                        null,
                        new SecureRandom()
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsAllZeroSecretKey() {
        assertThatThrownBy(() ->
                new HmacOtpCodeHasher(
                        new byte[32],
                        new SecureRandom()
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMissingSecureRandom() {
        assertThatThrownBy(() ->
                new HmacOtpCodeHasher(testKey(), null)
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void defensivelyCopiesSecretKey() {
        byte[] key = testKey();

        HmacOtpCodeHasher localHasher =
                new HmacOtpCodeHasher(
                        key,
                        new SecureRandom()
                );

        Arrays.fill(key, (byte) 42);

        assertThat(localHasher.hash(
                REFERENCE,
                OtpPurpose.LOGIN,
                CODE
        )).isEqualTo(EXPECTED_HASH);
    }

    // Synthetic challenge verifiers

    @Test
    void generatesSyntheticVerifierUsingSecureRandom() {
        SecureRandom secureRandom = mock(SecureRandom.class);

        doAnswer(invocation -> {
            byte[] bytes = invocation.getArgument(0);

            assertThat(bytes).hasSize(32);

            Arrays.fill(bytes, (byte) 0xab);

            return null;
        }).when(secureRandom).nextBytes(any(byte[].class));

        HmacOtpCodeHasher localHasher =
                new HmacOtpCodeHasher(
                        testKey(),
                        secureRandom
                );

        assertThat(localHasher.generateSyntheticVerifier())
                .isEqualTo("ab".repeat(32))
                .hasSize(64)
                .matches("[0-9a-f]{64}");

        verify(secureRandom).nextBytes(any(byte[].class));
    }

    @Test
    void syntheticVerifierDoesNotMatchKnownCode() {
        SecureRandom secureRandom = mock(SecureRandom.class);

        doAnswer(invocation -> {
            byte[] bytes = invocation.getArgument(0);

            Arrays.fill(bytes, (byte) 0xab);

            return null;
        }).when(secureRandom).nextBytes(any(byte[].class));

        HmacOtpCodeHasher localHasher =
                new HmacOtpCodeHasher(
                        testKey(),
                        secureRandom
                );

        String syntheticVerifier =
                localHasher.generateSyntheticVerifier();

        assertThat(localHasher.matches(
                REFERENCE,
                OtpPurpose.FORGOT_PASSWORD,
                CODE,
                syntheticVerifier
        )).isFalse();
    }

    // Sensitive-data protection

    @Test
    void invalidCodeExceptionDoesNotExposeSubmittedValue() {
        String invalidCode = "sensitive-otp-input";

        assertThatThrownBy(() -> hasher.hash(
                REFERENCE,
                OtpPurpose.LOGIN,
                invalidCode
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(invalidCode);
    }

    @Test
    void stringRepresentationDoesNotExposeSensitiveValues() {
        hasher.hash(
                REFERENCE,
                OtpPurpose.LOGIN,
                CODE
        );

        assertThat(hasher.toString())
                .doesNotContain(
                        HexFormat.of().formatHex(testKey()),
                        Arrays.toString(testKey()),
                        CODE,
                        EXPECTED_HASH
                );
    }

    private static byte[] testKey() {
        byte[] key = new byte[32];

        for (int i = 0; i < key.length; i++) {
            key[i] = (byte) i;
        }

        return key;
    }
}
