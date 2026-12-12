package com.apexbank.modules.auth.infrastructure.security.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Base64;
import java.util.Objects;
import java.util.stream.Stream;

@ConfigurationProperties(prefix = "apexbank.auth.otp.rate-limit")
public record OtpRateLimitProperties(
        String hmacKey,
        Rule issueIdentity,
        Rule issueIp,
        Rule verifyChallenge,
        Rule verifyIdentity,
        Rule verifyIp,
        Rule resendChallenge,
        Rule resendIdentity,
        Rule resendIp,
        Rule publicRecoveryIdentity,
        Rule publicRecoveryIp
) {

    public OtpRateLimitProperties {
        if (Stream.of(
                issueIdentity,
                issueIp,
                verifyChallenge,
                verifyIdentity,
                verifyIp,
                resendChallenge,
                resendIdentity,
                resendIp,
                publicRecoveryIdentity,
                publicRecoveryIp
        ).anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException(
                    "All OTP rate-limit rules are required"
            );
        }
    }

    public record Rule(
            int maxRequests,
            Duration window
    ) {
        public Rule {
            if (maxRequests <= 0) {
                throw new IllegalArgumentException(
                        "OTP rate-limit threshold must be positive"
                );
            }

            if (window == null
                    || window.compareTo(Duration.ofSeconds(1)) < 0
                    || window.compareTo(Duration.ofDays(1)) > 0
                    || !Duration.ofMillis(window.toMillis())
                    .equals(window)) {
                throw new IllegalArgumentException(
                        "Invalid OTP rate-limit window"
                );
            }
        }
    }

    Rule rule(OtpRateLimiter.Scope scope) {
        return switch (scope) {
            case ISSUE_IDENTITY -> issueIdentity;
            case ISSUE_IP -> issueIp;
            case VERIFY_CHALLENGE -> verifyChallenge;
            case VERIFY_IDENTITY -> verifyIdentity;
            case VERIFY_IP -> verifyIp;
            case RESEND_CHALLENGE -> resendChallenge;
            case RESEND_IDENTITY -> resendIdentity;
            case RESEND_IP -> resendIp;
            case PUBLIC_RECOVERY_IDENTITY ->
                    publicRecoveryIdentity;
            case PUBLIC_RECOVERY_IP ->
                    publicRecoveryIp;
            case PROTECTED_SUBMISSION_IP, PROTECTED_SUBMISSION_IDENTITY,
                    INVITATION_ACCEPT_IP, INVITATION_ACCEPT_REFERENCE ->
                    throw new IllegalArgumentException("No global rule for a protected submission");
        };
    }

    byte[] decodeHmacKey() {
        if (hmacKey == null || hmacKey.isBlank()) {
            throw invalidKey();
        }

        try {
            return Base64.getDecoder().decode(hmacKey);
        } catch (IllegalArgumentException exception) {
            throw invalidKey();
        }
    }

    private static IllegalArgumentException invalidKey() {
        return new IllegalArgumentException(
                "Invalid OTP rate-limit HMAC secret key"
        );
    }

    @Override
    public String toString() {
        return "OtpRateLimitProperties[REDACTED]";
    }
}
