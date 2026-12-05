package com.apexbank.modules.auth.domain.otp;

import java.time.Duration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OtpPolicyTest {

    private static final Duration VALIDITY =
            Duration.ofMinutes(5);

    private static final Duration CONSUMPTION =
            Duration.ofMinutes(2);

    private static final Duration COOLDOWN =
            Duration.ofSeconds(10);

    // Valid policy values and boundaries

    @ParameterizedTest
    @CsvSource({
            "4, 1, 30, 30",
            "6, 3, 300, 120",
            "8, 10, 900, 600"
    })
    void acceptsValidPolicyValues(
            int length,
            int maxAttempts,
            long validitySeconds,
            long consumptionSeconds
    ) {
        Duration validity =
                Duration.ofSeconds(validitySeconds);

        Duration consumption =
                Duration.ofSeconds(consumptionSeconds);

        OtpPolicy policy = new OtpPolicy(
                length,
                validity,
                maxAttempts,
                consumption,
                COOLDOWN
        );

        assertThat(policy.length()).isEqualTo(length);

        assertThat(policy.validityDuration())
                .isEqualTo(validity);

        assertThat(policy.maxAttempts())
                .isEqualTo(maxAttempts);

        assertThat(policy.consumptionDuration())
                .isEqualTo(consumption);

        assertThat(policy.resendCooldown())
                .isEqualTo(COOLDOWN);
    }

    // OTP length validation

    @ParameterizedTest
    @ValueSource(ints = {
            -1, 0, 1, 3, 9, Integer.MAX_VALUE
    })
    void rejectsInvalidOtpLength(int length) {
        assertThatThrownBy(() -> new OtpPolicy(
                length,
                VALIDITY,
                3,
                CONSUMPTION,
                COOLDOWN
        )).isInstanceOf(IllegalArgumentException.class);
    }

    // Attempt limit validation

    @ParameterizedTest
    @ValueSource(ints = {
            -1, 0, 11, Integer.MAX_VALUE
    })
    void rejectsInvalidMaximumAttempts(int maxAttempts) {
        assertThatThrownBy(() -> new OtpPolicy(
                6,
                VALIDITY,
                maxAttempts,
                CONSUMPTION,
                COOLDOWN
        )).isInstanceOf(IllegalArgumentException.class);
    }

    // OTP validity duration validation

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "PT0S",
            "PT-1S",
            "PT29.999S",
            "PT15M0.001S"
    })
    void rejectsInvalidValidityDuration(String value) {
        Duration duration = parseDuration(value);

        assertThatThrownBy(() -> new OtpPolicy(
                6,
                duration,
                3,
                CONSUMPTION,
                COOLDOWN
        )).isInstanceOf(IllegalArgumentException.class);
    }

    // Verified consumption duration validation

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "PT0S",
            "PT-1S",
            "PT29.999S",
            "PT10M0.001S"
    })
    void rejectsInvalidConsumptionDuration(String value) {
        Duration duration = parseDuration(value);

        assertThatThrownBy(() -> new OtpPolicy(
                6,
                VALIDITY,
                3,
                duration,
                COOLDOWN
        )).isInstanceOf(IllegalArgumentException.class);
    }

    // Resend cooldown validation

    @ParameterizedTest
    @ValueSource(strings = {
            "PT1S",
            "PT30S",
            "PT1M",
            "PT4M59S"
    })
    void acceptsValidResendCooldown(String value) {
        Duration cooldown = Duration.parse(value);

        OtpPolicy policy = new OtpPolicy(
                6,
                VALIDITY,
                3,
                CONSUMPTION,
                cooldown
        );

        assertThat(policy.resendCooldown())
                .isEqualTo(cooldown);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "PT0S",
            "PT-1S",
            "PT5M",
            "PT5M1S"
    })
    void rejectsInvalidResendCooldown(String value) {
        Duration cooldown = parseDuration(value);

        assertThatThrownBy(() -> new OtpPolicy(
                6,
                VALIDITY,
                3,
                CONSUMPTION,
                cooldown
        )).isInstanceOf(IllegalArgumentException.class);
    }

    private static Duration parseDuration(String value) {
        return value == null
                ? null
                : Duration.parse(value);
    }
}