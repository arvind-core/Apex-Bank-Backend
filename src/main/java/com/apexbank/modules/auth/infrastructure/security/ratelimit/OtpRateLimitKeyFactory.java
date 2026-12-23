package com.apexbank.modules.auth.infrastructure.security.ratelimit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

final class OtpRateLimitKeyFactory {

    private static final String ALGORITHM =
            "HmacSHA256";

    private static final String PREFIX =
            "apexbank:auth:otp:rl:v1:{otp-rl}:";

    private static final int KEY_LENGTH_BYTES = 32;

    private final SecretKeySpec secretKey;

    OtpRateLimitKeyFactory(byte[] key) {

        if (key == null
                || key.length != KEY_LENGTH_BYTES
                || Arrays.equals(
                key, new byte[KEY_LENGTH_BYTES])) {

            throw new IllegalArgumentException(
                    "Invalid OTP rate-limit HMAC secret key"
            );
        }

        this.secretKey =
                new SecretKeySpec(key, ALGORITHM);
    }

    String key(
            OtpRateLimiter.Scope scope,
            String canonicalIdentifier
    ) {
        return key(scope, canonicalIdentifier, false);
    }

    String key(OtpRateLimiter.Scope scope, String canonicalIdentifier, boolean employee) {
        if (scope == null) {
            throw invalidInput();
        }

        String scopeName = scope.name()
                .toLowerCase(Locale.ROOT)
                .replace('_', ':');

        String namespace = employee ? "employee:" + scopeName : scopeName;
        return scopedKey(namespace, canonicalIdentifier);
    }

    String upiPinKey(UUID owner) {
        return scopedKey("upi:pin:failures", owner.toString());
    }

    String cardRevealKey(UUID customer) {
        return scopedKey("card:reveal:initiation", customer.toString());
    }

    private String scopedKey(String namespace, String canonicalIdentifier) {
        return PREFIX + namespace + ":" + digest(namespace, canonicalIdentifier);
    }

    String recoveryIdentityDigest(
            String canonicalIdentifier
    ) {

        return digest(
                "recovery:binding",
                canonicalIdentifier
        );
    }

    private String digest(
            String namespace,
            String canonicalIdentifier
    ) {

        if (canonicalIdentifier == null
                || canonicalIdentifier.isBlank()
                || canonicalIdentifier.length() > 512
                || canonicalIdentifier.chars()
                .anyMatch(Character::isISOControl)) {

            throw invalidInput();
        }

        String message = PREFIX
                + namespace
                + "\0"
                + canonicalIdentifier;

        try {

            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(secretKey);

            byte[] digest = mac.doFinal(
                    message.getBytes(
                            StandardCharsets.UTF_8)
            );

            return HexFormat.of().formatHex(digest);

        } catch (GeneralSecurityException exception) {

            throw new IllegalStateException(
                    "OTP rate-limit cryptographic operation failed"
            );
        }
    }

    private static IllegalArgumentException invalidInput() {
        return new IllegalArgumentException(
                "Invalid OTP rate-limit key input"
        );
    }

    @Override
    public String toString() {
        return "OtpRateLimitKeyFactory[REDACTED]";
    }
}
