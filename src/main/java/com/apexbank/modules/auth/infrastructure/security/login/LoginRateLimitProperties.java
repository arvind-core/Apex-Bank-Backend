package com.apexbank.modules.auth.infrastructure.security.login;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.stream.Stream;

@ConfigurationProperties(
        prefix = "apexbank.auth.login.rate-limit"
)
record LoginRateLimitProperties(
        String hmacKey,
        Rule requestIp,
        Rule requestIdentity,
        Rule failureIp,
        Rule failureIdentity,
        Duration blockDuration
) {

    private static final int KEY_LENGTH_BYTES = 32;

    private static final int ENCODED_KEY_LENGTH = 44;

    private static final Duration MIN_DURATION =
            Duration.ofSeconds(1);

    private static final Duration MAX_DURATION =
            Duration.ofDays(1);

    LoginRateLimitProperties {
        validateRules(requestIp, requestIdentity, failureIp, failureIdentity, blockDuration);
    }

    static void validateRules(Rule requestIp, Rule requestIdentity, Rule failureIp, Rule failureIdentity,
                              Duration blockDuration) {
        if (Stream.of(
                requestIp,
                requestIdentity,
                failureIp,
                failureIdentity
        ).anyMatch(Objects::isNull)) {

            throw new IllegalArgumentException(
                    "All login rate-limit rules are required"
            );
        }

        requireValidDuration(blockDuration);
    }

    record Rule(
            int maxAttempts,
            Duration window
    ) {

        Rule {

            if (maxAttempts <= 0) {

                throw new IllegalArgumentException(
                        "Login attempt threshold must be positive"
                );
            }

            requireValidDuration(window);
        }
    }

    byte[] decodeHmacKey() {

        if (hmacKey == null
                || hmacKey.length() != ENCODED_KEY_LENGTH) {

            throw invalidKey();
        }

        byte[] decoded;

        try {

            decoded = Base64.getDecoder()
                    .decode(hmacKey);

        } catch (IllegalArgumentException exception) {

            throw invalidKey();
        }

        if (decoded.length != KEY_LENGTH_BYTES
                || !Base64.getEncoder()
                .encodeToString(decoded)
                .equals(hmacKey)
                || Arrays.equals(
                decoded,
                new byte[KEY_LENGTH_BYTES]
        )) {

            Arrays.fill(decoded, (byte) 0);

            throw invalidKey();
        }

        return decoded;
    }

    private static void requireValidDuration(
            Duration duration
    ) {

        if (duration == null
                || duration.compareTo(MIN_DURATION) < 0
                || duration.compareTo(MAX_DURATION) > 0
                || !Duration.ofMillis(duration.toMillis())
                .equals(duration)) {

            throw new IllegalArgumentException(
                    "Invalid login security duration"
            );
        }
    }

    private static IllegalArgumentException invalidKey() {

        return new IllegalArgumentException(
                "Invalid login rate-limit HMAC secret key"
        );
    }

    @Override
    public String toString() {

        return "LoginRateLimitProperties[REDACTED]";
    }
}
