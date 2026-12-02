package com.apexbank.modules.auth.domain;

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
                consumption
        );

        assertThat(policy.length()).isEqualTo(length);

        assertThat(policy.validityDuration())
                .isEqualTo(validity);

        assertThat(policy.maxAttempts())
                .isEqualTo(maxAttempts);

        assertThat(policy.consumptionDuration())
                .isEqualTo(consumption);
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
                CONSUMPTION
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
                CONSUMPTION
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
                CONSUMPTION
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
                duration
        )).isInstanceOf(IllegalArgumentException.class);
    }

    private static Duration parseDuration(String value) {
        return value == null
                ? null
                : Duration.parse(value);
    }
}