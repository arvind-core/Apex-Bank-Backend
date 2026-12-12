package com.apexbank.modules.auth.infrastructure.security.login;

import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimitProperties.Rule;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.stream.Stream;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "apexbank.auth.employee-security")
record EmployeeSecurityProperties(
        boolean enabled,
        Duration invitationValidity,
        String invitationHmacKey,
        LoginRules login,
        ActionLimits otpIssue,
        ActionLimits otpVerify,
        ActionLimits otpResend,
        ActionLimits invitationAcceptance,
        ActionLimits protectedSubmission
) {

    EmployeeSecurityProperties {
        if (enabled) {
            if (invitationValidity == null || invitationValidity.isNegative() || invitationValidity.isZero()
                    || invitationValidity.compareTo(Duration.ofDays(1)) > 0
                    || invitationValidity.getNano() != 0
                    || Stream.of(login, otpIssue, otpVerify, otpResend, invitationAcceptance, protectedSubmission)
                            .anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("Employee security settings are incomplete or invalid");
            }

            if (otpIssue.reference() != null || otpVerify.identity() == null || otpVerify.reference() == null
                    || otpResend.identity() == null || otpResend.reference() == null
                    || invitationAcceptance.identity() != null || invitationAcceptance.reference() == null
                    || protectedSubmission.reference() != null) {
                throw new IllegalArgumentException("Invalid employee security rate-limit scopes");
            }
            validateInvitationKey(invitationHmacKey);
        }
    }

    record LoginRules(
            LoginRateLimitProperties.Rule requestIp,
            LoginRateLimitProperties.Rule requestIdentity,
            LoginRateLimitProperties.Rule failureIp,
            LoginRateLimitProperties.Rule failureIdentity,
            Duration blockDuration
    ) {
        LoginRules {
            LoginRateLimitProperties.validateRules(requestIp, requestIdentity, failureIp, failureIdentity, blockDuration);
        }

        LoginRateLimitProperties rateLimits() {
            return new LoginRateLimitProperties(null, requestIp, requestIdentity, failureIp, failureIdentity, blockDuration);
        }
    }

    record ActionLimits(Rule ip, Rule identity, Rule reference) {
        ActionLimits {
            if (ip == null || (identity == null && reference == null)) {
                throw new IllegalArgumentException("Employee action rate-limit rules are incomplete");
            }
        }
    }

    private static void validateInvitationKey(String encoded) {
        if (encoded == null || encoded.length() != 44) {
            throw invalidKey();
        }
        byte[] key;
        try {
            key = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException exception) {
            throw invalidKey();
        }
        try {
            if (key.length != 32 || Arrays.equals(key, new byte[32])
                    || !Base64.getEncoder().encodeToString(key).equals(encoded)) {
                throw invalidKey();
            }
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private static IllegalArgumentException invalidKey() {
        return new IllegalArgumentException("Invalid employee invitation HMAC key");
    }

    @Override
    public String toString() {
        return "EmployeeSecurityProperties[REDACTED]";
    }
}
