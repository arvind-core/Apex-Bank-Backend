package com.apexbank.modules.auth.domain.otp;

import java.time.Duration;

public record OtpPolicy(
        int length,
        Duration validityDuration,
        int maxAttempts,
        Duration consumptionDuration,
        Duration resendCooldown
) {

    public static final int MIN_LENGTH = 4;
    public static final int MAX_LENGTH = 8;

    public static final int MIN_ATTEMPTS = 1;
    public static final int MAX_ATTEMPTS = 10;

    public static final Duration MIN_VALIDITY_DURATION =
            Duration.ofSeconds(30);

    public static final Duration MAX_VALIDITY_DURATION =
            Duration.ofMinutes(15);

    public static final Duration MIN_CONSUMPTION_DURATION =
            Duration.ofSeconds(30);

    public static final Duration MAX_CONSUMPTION_DURATION =
            Duration.ofMinutes(10);

    public OtpPolicy {
        if (!OtpCodeLength.isSupported(length)
                || length < MIN_LENGTH
                || length > MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "OTP policy length is outside the permitted range"
            );
        }

        if (maxAttempts < MIN_ATTEMPTS
                || maxAttempts > MAX_ATTEMPTS) {
            throw new IllegalArgumentException(
                    "OTP attempt limit is outside the permitted range"
            );
        }

        validateDuration(
                validityDuration,
                MIN_VALIDITY_DURATION,
                MAX_VALIDITY_DURATION,
                "OTP validity duration"
        );

        validateDuration(
                consumptionDuration,
                MIN_CONSUMPTION_DURATION,
                MAX_CONSUMPTION_DURATION,
                "OTP consumption duration"
        );

        if (resendCooldown == null
                || resendCooldown.isNegative()
                || resendCooldown.isZero()
                || resendCooldown.compareTo(validityDuration) >= 0) {
            throw new IllegalArgumentException(
                    "OTP resend cooldown must be positive and shorter than OTP validity duration"
            );
        }
    }

    private static void validateDuration(
            Duration duration,
            Duration minimum,
            Duration maximum,
            String fieldName
    ) {
        if (duration == null
                || duration.compareTo(minimum) < 0
                || duration.compareTo(maximum) > 0) {
            throw new IllegalArgumentException(
                    fieldName + " is outside the permitted range"
            );
        }
    }
}