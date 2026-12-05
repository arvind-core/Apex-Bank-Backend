
package com.apexbank.modules.auth.infrastructure.security.otp;

import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Base64;
import java.util.UUID;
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

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class OtpCryptoConfigTest {

    private static final String ENABLED_PROPERTY =
            "apexbank.auth.otp.enabled";

    private static final String KEY_PROPERTY =
            "apexbank.auth.otp.hmac-key";

    private static final String VALID_KEY =
            Base64.getEncoder().encodeToString(testKey());

    private static final UUID REFERENCE = UUID.fromString(
            "123e4567-e89b-12d3-a456-426614174000"
    );

    private static final String CODE = "004729";

    private static final String EXPECTED_HASH =
            "5cd124ea377ccda3d98ebf21e25429dbe"
                    + "92c9f21b0729b1f7a401d5891caf0b2";

    private final WebApplicationContextRunner webContextRunner =
            new WebApplicationContextRunner()
                    .withUserConfiguration(OtpCryptoConfig.class);

    private final ApplicationContextRunner nonWebContextRunner =
            new ApplicationContextRunner()
                    .withUserConfiguration(OtpCryptoConfig.class);

    // Activation and isolation

    @Test
    void doesNotActivateCryptographyByDefault() {
        webContextRunner.run(context -> {
            assertThat(context).hasNotFailed();

            assertThat(context)
                    .doesNotHaveBean(SecureRandomOtpGenerator.class)
                    .doesNotHaveBean(HmacOtpCodeHasher.class);
        });
    }

    @Test
    void disabledCryptographyDoesNotRequireValidKey() {
        webContextRunner
                .withPropertyValues(
                        ENABLED_PROPERTY + "=false",
                        KEY_PROPERTY + "=invalid-secret"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .doesNotHaveBean(SecureRandomOtpGenerator.class)
                            .doesNotHaveBean(HmacOtpCodeHasher.class);
                });
    }

    @Test
    void nonWebContextDoesNotRequireOtpKey() {
        nonWebContextRunner
                .withPropertyValues(
                        ENABLED_PROPERTY + "=true"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .doesNotHaveBean(SecureRandomOtpGenerator.class)
                            .doesNotHaveBean(HmacOtpCodeHasher.class);
                });
    }

    @Test
    void nonWebContextIgnoresInvalidOtpKey() {
        nonWebContextRunner
                .withPropertyValues(
                        ENABLED_PROPERTY + "=true",
                        KEY_PROPERTY + "=invalid-secret"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .doesNotHaveBean(SecureRandomOtpGenerator.class)
                            .doesNotHaveBean(HmacOtpCodeHasher.class);
                });
    }

    // Valid configuration

    @Test
    void registersCryptographicBeansWhenEnabledWithValidKey() {
        webContextRunner
                .withPropertyValues(
                        ENABLED_PROPERTY + "=true",
                        KEY_PROPERTY + "=" + VALID_KEY
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .hasSingleBean(SecureRandomOtpGenerator.class)
                            .hasSingleBean(HmacOtpCodeHasher.class)
                            .hasSingleBean(OtpCryptoProperties.class);

                    SecureRandomOtpGenerator generator =
                            context.getBean(
                                    SecureRandomOtpGenerator.class
                            );

                    HmacOtpCodeHasher hasher =
                            context.getBean(
                                    HmacOtpCodeHasher.class
                            );

                    assertThat(generator.generate(6))
                            .matches("[0-9]{6}");

                    assertThat(hasher.hash(
                            REFERENCE,
                            OtpPurpose.LOGIN,
                            CODE
                    )).isEqualTo(EXPECTED_HASH);

                    assertThat(hasher.matches(
                            REFERENCE,
                            OtpPurpose.LOGIN,
                            CODE,
                            EXPECTED_HASH
                    )).isTrue();
                });
    }

    // Mandatory secret validation

    @Test
    void rejectsMissingKeyWhenEnabled() {
        webContextRunner
                .withPropertyValues(
                        ENABLED_PROPERTY + "=true"
                )
                .run(context -> {
                    assertThat(context).hasFailed();

                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(
                                    IllegalArgumentException.class
                            )
                            .hasStackTraceContaining(
                                    "Invalid OTP HMAC secret key"
                            );
                });
    }

    @ParameterizedTest
    @MethodSource("invalidKeys")
    void rejectsInvalidKeyWithoutExposingSecret(
            String key,
            CapturedOutput output
    ) {
        webContextRunner
                .withPropertyValues(
                        ENABLED_PROPERTY + "=true",
                        KEY_PROPERTY + "=" + key
                )
                .run(context -> {
                    assertThat(context).hasFailed();

                    Throwable failure =
                            context.getStartupFailure();

                    assertThat(failure)
                            .hasRootCauseInstanceOf(
                                    IllegalArgumentException.class
                            )
                            .hasStackTraceContaining(
                                    "Invalid OTP HMAC secret key"
                            );

                    if (!key.isBlank()) {
                        StringWriter stackTrace =
                                new StringWriter();

                        failure.printStackTrace(
                                new PrintWriter(stackTrace)
                        );

                        assertThat(stackTrace.toString())
                                .doesNotContain(key);

                        assertThat(output.getAll())
                                .doesNotContain(key);
                    }
                });
    }

    // Sensitive-data protection

    @Test
    void configurationStringRepresentationRedactsSecret() {
        webContextRunner
                .withPropertyValues(
                        ENABLED_PROPERTY + "=true",
                        KEY_PROPERTY + "=" + VALID_KEY
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    OtpCryptoProperties properties =
                            context.getBean(
                                    OtpCryptoProperties.class
                            );

                    assertThat(properties.toString())
                            .doesNotContain(VALID_KEY);
                });
    }

    // Actual application YAML property mapping

    @Test
    void loadsExternalOtpConfigurationThroughApplicationYaml() {
        webContextRunner
                .withInitializer(
                        new ConfigDataApplicationContextInitializer()
                )
                .withPropertyValues(
                        "OTP_CRYPTO_ENABLED=true",
                        "OTP_HMAC_KEY=" + VALID_KEY
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .hasSingleBean(SecureRandomOtpGenerator.class)
                            .hasSingleBean(HmacOtpCodeHasher.class);

                    HmacOtpCodeHasher hasher =
                            context.getBean(
                                    HmacOtpCodeHasher.class
                            );

                    assertThat(hasher.hash(
                            REFERENCE,
                            OtpPurpose.LOGIN,
                            CODE
                    )).isEqualTo(EXPECTED_HASH);
                });
    }

    // Test helpers

    private static Stream<String> invalidKeys() {
        return Stream.of(
                "",
                "   ",
                "invalid-base64-secret!",
                encodedKeyOfLength(31),
                encodedKeyOfLength(33),
                Base64.getEncoder()
                        .encodeToString(new byte[32])
        );
    }

    private static String encodedKeyOfLength(int length) {
        byte[] key = new byte[length];

        for (int i = 0; i < length; i++) {
            key[i] = (byte) (i + 1);
        }

        return Base64.getEncoder().encodeToString(key);
    }

    private static byte[] testKey() {
        byte[] key = new byte[32];

        for (int i = 0; i < key.length; i++) {
            key[i] = (byte) i;
        }

        return key;
    }
}
