package com.apexbank.modules.auth.infrastructure.security.jwt;

import com.apexbank.modules.auth.application.token.TokenOperations;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Clock;
import java.util.Base64;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;

import static com.apexbank.modules.auth.infrastructure.security.jwt.JwtTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class JwtCryptoConfigTest {

    private static final String ENABLED =
            "apexbank.auth.jwt.enabled";

    private static final String ACCESS =
            "apexbank.auth.jwt.access-signing-key";

    private static final String REFRESH =
            "apexbank.auth.jwt.refresh-signing-key";

    private final WebApplicationContextRunner webRunner =
            new WebApplicationContextRunner()
                    .withUserConfiguration(JwtCryptoConfig.class)
                    .withBean(Clock.class, () -> clock(NOW));

    private final ApplicationContextRunner nonWebRunner =
            new ApplicationContextRunner()
                    .withUserConfiguration(JwtCryptoConfig.class)
                    .withBean(Clock.class, () -> clock(NOW));

    @Test
    void jwtIsDisabledByDefault() {

        webRunner.run(context -> {

            assertThat(context)
                    .hasNotFailed()
                    .doesNotHaveBean(JwtSigningKeys.class)
                    .doesNotHaveBean(JwtCryptoProperties.class)
                    .doesNotHaveBean(JwtDecoder.class)
                    .doesNotHaveBean(TokenOperations.class)
                    .doesNotHaveBean(JwtAuthenticationConverter.class);
        });
    }

    @Test
    void disabledJwtDoesNotRequireValidKeys() {

        webRunner.withPropertyValues(
                ENABLED + "=false",
                ACCESS + "=invalid-access-secret",
                REFRESH + "=invalid-refresh-secret"
        ).run(context -> {

            assertThat(context)
                    .hasNotFailed()
                    .doesNotHaveBean(JwtSigningKeys.class)
                    .doesNotHaveBean(JwtDecoder.class)
                    .doesNotHaveBean(TokenOperations.class)
                    .doesNotHaveBean(JwtAuthenticationConverter.class);
        });
    }

    @Test
    void nonWebContextDoesNotRequireSigningKeys() {

        nonWebRunner.withPropertyValues(
                ENABLED + "=true"
        ).run(context -> {

            assertThat(context)
                    .hasNotFailed()
                    .doesNotHaveBean(JwtSigningKeys.class)
                    .doesNotHaveBean(JwtCryptoProperties.class)
                    .doesNotHaveBean(JwtDecoder.class)
                    .doesNotHaveBean(TokenOperations.class)
                    .doesNotHaveBean(JwtAuthenticationConverter.class);
        });
    }

    @Test
    void nonWebContextIgnoresInvalidSigningKeys() {

        nonWebRunner.withPropertyValues(
                ENABLED + "=true",
                ACCESS + "=invalid-access-secret",
                REFRESH + "=invalid-refresh-secret"
        ).run(context -> {

            assertThat(context)
                    .hasNotFailed()
                    .doesNotHaveBean(JwtSigningKeys.class)
                    .doesNotHaveBean(TokenOperations.class);
        });
    }

    @Test
    void validIndependentKeysActivateJwtBeans() {

        webRunner.withPropertyValues(
                ENABLED + "=true",
                ACCESS + "=" + ACCESS_KEY,
                REFRESH + "=" + REFRESH_KEY
        ).run(context -> {

            assertThat(context)
                    .hasNotFailed()
                    .hasSingleBean(JwtCryptoProperties.class)
                    .hasSingleBean(JwtSigningKeys.class)
                    .hasSingleBean(JwtDecoder.class)
                    .hasSingleBean(TokenOperations.class)
                    .hasSingleBean(JwtAuthenticationConverter.class);

            JwtSigningKeys keys =
                    context.getBean(JwtSigningKeys.class);

            assertThat(keys.accessKey().getAlgorithm())
                    .isEqualTo("HmacSHA256");

            assertThat(keys.refreshKey().getAlgorithm())
                    .isEqualTo("HmacSHA256");

            assertThat(keys.accessKey().getEncoded())
                    .containsExactly(
                            Base64.getDecoder().decode(ACCESS_KEY)
                    );

            assertThat(keys.refreshKey().getEncoded())
                    .containsExactly(
                            Base64.getDecoder().decode(REFRESH_KEY)
                    );

            assertThat(keys.accessKey().getEncoded())
                    .isNotEqualTo(keys.refreshKey().getEncoded());
        });
    }

    @Test
    void rejectsMissingAccessKey() {

        webRunner.withPropertyValues(
                ENABLED + "=true",
                REFRESH + "=" + REFRESH_KEY
        ).run(context -> {

            assertThat(context).hasFailed();

            assertThat(context.getStartupFailure())
                    .hasRootCauseInstanceOf(
                            IllegalArgumentException.class
                    )
                    .hasStackTraceContaining(
                            "Access JWT signing key must contain exactly"
                    );
        });
    }

    @Test
    void rejectsMissingRefreshKey() {

        webRunner.withPropertyValues(
                ENABLED + "=true",
                ACCESS + "=" + ACCESS_KEY
        ).run(context -> {

            assertThat(context).hasFailed();

            assertThat(context.getStartupFailure())
                    .hasRootCauseInstanceOf(
                            IllegalArgumentException.class
                    )
                    .hasStackTraceContaining(
                            "Refresh JWT signing key must contain exactly"
                    );
        });
    }

    @ParameterizedTest
    @MethodSource("invalidKeys")
    void rejectsInvalidAccessKey(
            String key,
            CapturedOutput output
    ) {

        webRunner.withPropertyValues(
                ENABLED + "=true",
                ACCESS + "=" + key,
                REFRESH + "=" + REFRESH_KEY
        ).run(context -> {

            assertThat(context).hasFailed();

            assertThat(context.getStartupFailure())
                    .hasRootCauseInstanceOf(
                            IllegalArgumentException.class
                    )
                    .hasStackTraceContaining(
                            "Access JWT signing key must contain exactly"
                    );

            assertNoSecretLeak(
                    context.getStartupFailure(),
                    output,
                    key,
                    REFRESH_KEY
            );
        });
    }

    @ParameterizedTest
    @MethodSource("invalidKeys")
    void rejectsInvalidRefreshKey(
            String key,
            CapturedOutput output
    ) {

        webRunner.withPropertyValues(
                ENABLED + "=true",
                ACCESS + "=" + ACCESS_KEY,
                REFRESH + "=" + key
        ).run(context -> {

            assertThat(context).hasFailed();

            assertThat(context.getStartupFailure())
                    .hasRootCauseInstanceOf(
                            IllegalArgumentException.class
                    )
                    .hasStackTraceContaining(
                            "Refresh JWT signing key must contain exactly"
                    );

            assertNoSecretLeak(
                    context.getStartupFailure(),
                    output,
                    key,
                    ACCESS_KEY
            );
        });
    }

    @Test
    void rejectsReusedSigningKey(CapturedOutput output) {

        webRunner.withPropertyValues(
                ENABLED + "=true",
                ACCESS + "=" + ACCESS_KEY,
                REFRESH + "=" + ACCESS_KEY
        ).run(context -> {

            assertThat(context).hasFailed();

            assertThat(context.getStartupFailure())
                    .hasRootCauseInstanceOf(
                            IllegalArgumentException.class
                    )
                    .hasStackTraceContaining(
                            "JWT signing keys must be different"
                    );

            assertNoSecretLeak(
                    context.getStartupFailure(),
                    output,
                    ACCESS_KEY
            );
        });
    }

    @Test
    void configurationRepresentationsRedactKeys() {

        JwtCryptoProperties properties =
                new JwtCryptoProperties(
                        true,
                        ACCESS_KEY,
                        REFRESH_KEY
                );

        assertThat(properties.toString())
                .contains("REDACTED")
                .doesNotContain(ACCESS_KEY, REFRESH_KEY);

        assertThat(signingKeys().toString())
                .contains("REDACTED")
                .doesNotContain(ACCESS_KEY, REFRESH_KEY);
    }

    @Test
    void loadsJwtEnvironmentPropertiesThroughApplicationYaml() {

        webRunner.withInitializer(
                new ConfigDataApplicationContextInitializer()
        ).withPropertyValues(
                "JWT_ENABLED=true",
                "JWT_ACCESS_SIGNING_KEY=" + ACCESS_KEY,
                "JWT_REFRESH_SIGNING_KEY=" + REFRESH_KEY
        ).run(context -> {

            assertThat(context)
                    .hasNotFailed()
                    .hasSingleBean(JwtDecoder.class)
                    .hasSingleBean(TokenOperations.class);

            JwtCryptoProperties properties =
                    context.getBean(JwtCryptoProperties.class);

            assertThat(properties.enabled()).isTrue();

            assertThat(properties.accessSigningKey())
                    .isEqualTo(ACCESS_KEY);

            assertThat(properties.refreshSigningKey())
                    .isEqualTo(REFRESH_KEY);
        });
    }

    private static Stream<String> invalidKeys() {

        return Stream.of(
                "",
                "   ",
                "invalid-base64-secret!",
                encodedKey(16, 1),
                encodedKey(31, 1),
                encodedKey(33, 1),
                encodedKey(64, 1),
                ACCESS_KEY.replace("=", "")
        );
    }

    private static void assertNoSecretLeak(
            Throwable failure,
            CapturedOutput output,
            String... secrets
    ) {

        StringWriter writer = new StringWriter();

        failure.printStackTrace(
                new PrintWriter(writer)
        );

        for (String secret : secrets) {

            if (secret != null && !secret.isBlank()) {

                assertThat(writer.toString())
                        .doesNotContain(secret);

                assertThat(output.getAll())
                        .doesNotContain(secret);
            }
        }
    }
}
