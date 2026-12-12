package com.apexbank.modules.auth.infrastructure.security.login;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;

final class LoginRateLimitKeyFactory {

    private static final String ALGORITHM =
            "HmacSHA256";

    private static final String PREFIX =
            "apexbank:auth:login:rl:v1:{login-rl}:";

    private static final String EMPLOYEE_PREFIX = "apexbank:auth:login:rl:v1:{login-rl}:employee:";

    private static final int KEY_LENGTH_BYTES = 32;

    private static final int MAX_IDENTIFIER_LENGTH = 64;

    private final SecretKeySpec secretKey;

    enum Scope {

        REQUEST_IP,
        REQUEST_IDENTITY,

        FAILURE_IP,
        FAILURE_IDENTITY,

        BLOCK_IP,
        BLOCK_IDENTITY,

        RESERVATION
    }

    LoginRateLimitKeyFactory(byte[] key) {

        if (key == null
                || key.length != KEY_LENGTH_BYTES
                || Arrays.equals(
                key,
                new byte[KEY_LENGTH_BYTES]
        )) {

            throw new IllegalArgumentException(
                    "Invalid login rate-limit HMAC secret key"
            );
        }

        this.secretKey = new SecretKeySpec(
                key,
                ALGORITHM
        );
    }

    String key(
            Scope scope,
            String canonicalIdentifier
    ) {
        return key(scope, canonicalIdentifier, false);
    }

    String key(Scope scope, String canonicalIdentifier, boolean employee) {

        if (scope == null
                || canonicalIdentifier == null
                || canonicalIdentifier.isBlank()
                || canonicalIdentifier.length()
                > MAX_IDENTIFIER_LENGTH
                || canonicalIdentifier.codePoints()
                .anyMatch(Character::isISOControl)
                || !StandardCharsets.UTF_8
                .newEncoder()
                .canEncode(canonicalIdentifier)) {

            throw invalidInput();
        }

        String scopeName = scope.name()
                .toLowerCase(Locale.ROOT)
                .replace('_', ':');

        String prefix = employee ? EMPLOYEE_PREFIX : PREFIX;
        String message = prefix
                + scopeName
                + "\0"
                + canonicalIdentifier;

        try {

            Mac mac = Mac.getInstance(ALGORITHM);

            mac.init(secretKey);

            byte[] digest = mac.doFinal(
                    message.getBytes(
                            StandardCharsets.UTF_8
                    )
            );

            return prefix
                    + scopeName
                    + ":"
                    + HexFormat.of().formatHex(digest);

        } catch (GeneralSecurityException exception) {

            throw new IllegalStateException(
                    "Login rate-limit cryptographic operation failed"
            );
        }
    }

    private static IllegalArgumentException invalidInput() {

        return new IllegalArgumentException(
                "Invalid login rate-limit key input"
        );
    }

    @Override
    public String toString() {

        return "LoginRateLimitKeyFactory[REDACTED]";
    }
}
