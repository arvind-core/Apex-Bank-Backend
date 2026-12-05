package com.apexbank.modules.auth.infrastructure.security.otp;

import java.security.SecureRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SecureRandomOtpGeneratorTest {

    @ParameterizedTest
    @ValueSource(ints = {1, 4, 6, 8, 12})
    void generatesNumericCodeOfRequestedLength(int length) {
        SecureRandom secureRandom = new SecureRandom();

        SecureRandomOtpGenerator generator =
                new SecureRandomOtpGenerator(secureRandom);

        String code = generator.generate(length);

        assertThat(code)
                .hasSize(length)
                .matches("[0-9]+");
    }

    @Test
    void preservesLeadingZeros() {
        SecureRandom secureRandom = mock(SecureRandom.class);

        when(secureRandom.nextInt(10))
                .thenReturn(0, 0, 4, 7, 2, 9);

        SecureRandomOtpGenerator generator =
                new SecureRandomOtpGenerator(secureRandom);

        assertThat(generator.generate(6))
                .isEqualTo("004729");

        verify(secureRandom, times(6)).nextInt(10);
    }

    @Test
    void preservesAllZeroCode() {
        SecureRandom secureRandom = mock(SecureRandom.class);

        when(secureRandom.nextInt(10)).thenReturn(0);

        SecureRandomOtpGenerator generator =
                new SecureRandomOtpGenerator(secureRandom);

        assertThat(generator.generate(6))
                .isEqualTo("000000");

        verify(secureRandom, times(6)).nextInt(10);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, -10, Integer.MIN_VALUE})
    void rejectsInvalidLength(int length) {
        SecureRandom secureRandom = mock(SecureRandom.class);

        SecureRandomOtpGenerator generator =
                new SecureRandomOtpGenerator(secureRandom);

        assertThatThrownBy(() -> generator.generate(length))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(secureRandom);
    }

    @ParameterizedTest
    @ValueSource(ints = {13, 64, 1024})
    void rejectsExcessiveLengthBeforeUsingSecureRandom(int length) {
        SecureRandom secureRandom = mock(SecureRandom.class);

        SecureRandomOtpGenerator generator =
                new SecureRandomOtpGenerator(secureRandom);

        assertThatThrownBy(() -> generator.generate(length))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(secureRandom);
    }

    @Test
    void rejectsMissingSecureRandom() {
        assertThatThrownBy(() ->
                new SecureRandomOtpGenerator(null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
