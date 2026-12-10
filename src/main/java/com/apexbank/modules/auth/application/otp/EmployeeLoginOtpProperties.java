package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Explicit deployment-owned values. Disabled unless deliberately enabled. */
@ConfigurationProperties(prefix = "apexbank.auth.login.employee-otp")
record EmployeeLoginOtpProperties(boolean enabled, Integer length,
                                  Duration validityDuration, Integer maxAttempts,
                                  Duration consumptionDuration, Duration resendCooldown) {
    EmployeeLoginOtpProperties {
        if (enabled) {
            if (length == null || maxAttempts == null) {
                throw new IllegalArgumentException("Employee OTP policy is incomplete");
            }
            new OtpPolicy(length, validityDuration, maxAttempts, consumptionDuration, resendCooldown);
            if (consumptionDuration.compareTo(validityDuration) > 0) {
                throw new IllegalArgumentException("Employee OTP consumption window exceeds validity");
            }
        }
    }

    OtpPolicy policy() {
        if (!enabled) {
            throw new IllegalStateException("Employee OTP policy is disabled");
        }
        return new OtpPolicy(length, validityDuration, maxAttempts, consumptionDuration, resendCooldown);
    }
}
