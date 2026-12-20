package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpPurpose;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

record OtpRecoveryIdentity(String digest, String rateLimitDigest) {

    private static final String CONTEXT_KEY =
            "recoveryIdentityDigest";

    private static final String RATE_LIMIT_CONTEXT_KEY =
            "recoveryRateLimitDigest";

    private static final Pattern DIGEST_PATTERN =
            Pattern.compile("[0-9a-f]{64}");

    OtpRecoveryIdentity {

        if (digest == null
                || !DIGEST_PATTERN.matcher(digest).matches()
                || rateLimitDigest == null
                || !DIGEST_PATTERN.matcher(rateLimitDigest).matches()) {

            throw new IllegalArgumentException(
                    "Invalid OTP recovery identity binding"
            );
        }
    }

    static String bindingIdentifier(
            OtpPurpose purpose,
            String submittedIdentifier
    ) {

        if (purpose != OtpPurpose.FORGOT_USER_ID && purpose != OtpPurpose.FORGOT_PASSWORD
                && !purpose.isEmployeeRecovery()) {

            throw new IllegalArgumentException(
                    "Unsupported OTP recovery purpose"
            );
        }

        if (submittedIdentifier == null
                || submittedIdentifier.chars()
                .anyMatch(Character::isISOControl)) {

            throw invalidIdentifier();
        }

        boolean email = purpose == OtpPurpose.FORGOT_USER_ID || purpose == OtpPurpose.EMPLOYEE_FORGOT_USER_ID;
        String normalized = submittedIdentifier.trim();
        if (email) {
            normalized = normalized.toLowerCase(Locale.ROOT);
        }

        int maximumLength = email ? 254 : 64;

        if (normalized.isBlank()
                || normalized.length() > maximumLength) {

            throw invalidIdentifier();
        }

        String namespace = email ? "email:" : "login:";
        if (purpose.isEmployeeRecovery()) {
            namespace = "employee:" + namespace;
        }

        return namespace + normalized;
    }

    static String canonicalIdentifier(
            OtpPurpose purpose,
            String submittedIdentifier
    ) {
        return bindingIdentifier(purpose, submittedIdentifier)
                .toLowerCase(Locale.ROOT);
    }

    long lockKey() {
        return Long.parseUnsignedLong(digest.substring(0, 16), 16);
    }

    Map<String, Object> toContextPayload() {
        return Map.of(CONTEXT_KEY, digest,
                RATE_LIMIT_CONTEXT_KEY, rateLimitDigest);
    }

    static Optional<OtpRecoveryIdentity> fromContextPayload(
            Map<String, Object> context
    ) {

        if (context == null) {
            return Optional.empty();
        }

        Object value = context.get(CONTEXT_KEY);
        Object rateLimitValue = context.get(RATE_LIMIT_CONTEXT_KEY);

        if (!(value instanceof String storedDigest)
                || !DIGEST_PATTERN
                .matcher(storedDigest).matches()
                || !(rateLimitValue instanceof String storedRateLimitDigest)
                || !DIGEST_PATTERN.matcher(storedRateLimitDigest).matches()) {

            return Optional.empty();
        }

        return Optional.of(
                new OtpRecoveryIdentity(storedDigest, storedRateLimitDigest)
        );
    }

    private static IllegalArgumentException invalidIdentifier() {
        return new IllegalArgumentException(
                "Invalid OTP recovery identifier"
        );
    }

    @Override
    public String toString() {
        return "OtpRecoveryIdentity[REDACTED]";
    }
}
