package com.apexbank.modules.auth.infrastructure.security.login;

import com.apexbank.modules.auth.infrastructure.security.login.LoginRateLimitKeyFactory.Scope;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoginRateLimitKeyFactoryTest {

    private static final String PREFIX =
            "apexbank:auth:login:rl:v1:{login-rl}:";

    private final LoginRateLimitKeyFactory factory =
            new LoginRateLimitKeyFactory(
                    secret((byte) 7)
            );

    @ParameterizedTest
    @EnumSource(Scope.class)
    void keysAreDeterministicAndPrivate(Scope scope) {

        String identifier = "Customer-123";

        String first = factory.key(
                scope,
                identifier
        );

        String second = factory.key(
                scope,
                identifier
        );

        assertThat(first)
                .isEqualTo(second)
                .startsWith(PREFIX)
                .doesNotContain(identifier);

        assertThat(digest(first))
                .matches("[0-9a-f]{64}");
    }

    @Test
    void allScopesProduceIndependentKeysAndDigests() {

        Set<String> keys = new HashSet<>();

        Set<String> digests = new HashSet<>();

        for (Scope scope : Scope.values()) {

            String key = factory.key(
                    scope,
                    "192.0.2.10"
            );

            keys.add(key);

            digests.add(digest(key));
        }

        assertThat(keys)
                .hasSize(Scope.values().length);

        assertThat(digests)
                .hasSize(Scope.values().length);
    }

    @Test
    void ipAddressesAreNotExposedInKeys() {

        String ip = "192.0.2.10";

        String key = factory.key(
                Scope.REQUEST_IP,
                ip
        );

        assertThat(key)
                .startsWith(PREFIX + "request:ip:")
                .doesNotContain(ip);
    }

    @Test
    void preservesCaseSensitiveIdentitySemantics() {

        String first = factory.key(
                Scope.REQUEST_IDENTITY,
                "Customer123"
        );

        String second = factory.key(
                Scope.REQUEST_IDENTITY,
                "customer123"
        );

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void differentIdentifiersProduceDifferentKeys() {

        assertThat(
                factory.key(
                        Scope.FAILURE_IDENTITY,
                        "customer1"
                )
        ).isNotEqualTo(
                factory.key(
                        Scope.FAILURE_IDENTITY,
                        "customer2"
                )
        );
    }

    @Test
    void differentSecretsProduceDifferentKeys() {

        LoginRateLimitKeyFactory other =
                new LoginRateLimitKeyFactory(
                        secret((byte) 8)
                );

        assertThat(
                factory.key(
                        Scope.BLOCK_IDENTITY,
                        "customer1"
                )
        ).isNotEqualTo(
                other.key(
                        Scope.BLOCK_IDENTITY,
                        "customer1"
                )
        );
    }

    @Test
    void supportsValidUnicodeIdentifiers() {

        String identifier = "ग्राहक-😀";

        String key = factory.key(
                Scope.REQUEST_IDENTITY,
                identifier
        );

        assertThat(key)
                .startsWith(
                        PREFIX + "request:identity:"
                )
                .doesNotContain(identifier);

        assertThat(digest(key))
                .matches("[0-9a-f]{64}");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            " ",
            "\t",
            "invalid\nidentifier",
            "invalid\u0000identifier",
            "\uD800",
            "\uDC00"
    })
    void rejectsInvalidIdentifiers(String identifier) {

        assertThatThrownBy(() ->
                factory.key(
                        Scope.REQUEST_IDENTITY,
                        identifier
                ))
                .isInstanceOf(
                        IllegalArgumentException.class
                );
    }

    @Test
    void rejectsExcessivelyLongIdentifier() {

        assertThatThrownBy(() ->
                factory.key(
                        Scope.REQUEST_IDENTITY,
                        "a".repeat(65)
                ))
                .isInstanceOf(
                        IllegalArgumentException.class
                );
    }

    @Test
    void rejectsMissingScope() {

        assertThatThrownBy(() ->
                factory.key(
                        null,
                        "customer1"
                ))
                .isInstanceOf(
                        IllegalArgumentException.class
                );
    }

    @Test
    void rejectsInvalidSecretMaterial() {

        assertThatThrownBy(() ->
                new LoginRateLimitKeyFactory(null))
                .isInstanceOf(
                        IllegalArgumentException.class
                );

        assertThatThrownBy(() ->
                new LoginRateLimitKeyFactory(
                        new byte[31]
                ))
                .isInstanceOf(
                        IllegalArgumentException.class
                );

        assertThatThrownBy(() ->
                new LoginRateLimitKeyFactory(
                        new byte[33]
                ))
                .isInstanceOf(
                        IllegalArgumentException.class
                );

        assertThatThrownBy(() ->
                new LoginRateLimitKeyFactory(
                        new byte[32]
                ))
                .isInstanceOf(
                        IllegalArgumentException.class
                );
    }

    @Test
    void retainsIndependentSecretCopy() {

        byte[] suppliedSecret = secret((byte) 7);

        LoginRateLimitKeyFactory localFactory =
                new LoginRateLimitKeyFactory(
                        suppliedSecret
                );

        String before = localFactory.key(
                Scope.REQUEST_IDENTITY,
                "customer1"
        );

        Arrays.fill(suppliedSecret, (byte) 0);

        String after = localFactory.key(
                Scope.REQUEST_IDENTITY,
                "customer1"
        );

        assertThat(after).isEqualTo(before);
    }

    @Test
    void stringRepresentationIsRedacted() {

        assertThat(factory.toString())
                .isEqualTo(
                        "LoginRateLimitKeyFactory[REDACTED]"
                );
    }

    private static byte[] secret(byte value) {

        byte[] bytes = new byte[32];

        Arrays.fill(bytes, value);

        return bytes;
    }

    private static String digest(String key) {

        return key.substring(
                key.lastIndexOf(':') + 1
        );
    }
}
