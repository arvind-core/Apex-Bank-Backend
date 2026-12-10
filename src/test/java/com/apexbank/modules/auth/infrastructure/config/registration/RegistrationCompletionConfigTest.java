package com.apexbank.modules.auth.infrastructure.config.registration;

import com.apexbank.shared.exception.ApexBankException;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistrationCompletionConfigTest {

    private static final String OTP_ENABLED =
            "apexbank.auth.otp.enabled";

    private static final String MARKETING_EMAIL =
            "apexbank.auth.registration"
                    + ".initial-marketing-email-enabled";

    private static final String NON_CRITICAL_TELEGRAM =
            "apexbank.auth.registration"
                    + ".initial-non-critical-telegram-enabled";

    private static final String RETENTION =
            "apexbank.auth.registration"
                    + ".idempotency-retention";

    private final WebApplicationContextRunner webRunner =
            new WebApplicationContextRunner()
                    .withUserConfiguration(
                            RegistrationCompletionConfig.class
                    );

    // Configuration activation

    @Test
    void registrationConfigurationIsDisabledByDefault() {

        webRunner.run(context -> {

            assertThat(context).hasNotFailed();

            assertThat(context)
                    .doesNotHaveBean(
                            RegistrationCompletionProperties.class
                    );
        });
    }

    @Test
    void explicitlyDisabledOtpDoesNotActivateRegistration() {

        webRunner
                .withPropertyValues(
                        OTP_ENABLED + "=false"
                )
                .run(context -> {

                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .doesNotHaveBean(
                                    RegistrationCompletionProperties.class
                            );
                });
    }

    @Test
    void nonWebBootstrapDoesNotActivateRegistration() {

        new ApplicationContextRunner()
                .withUserConfiguration(
                        RegistrationCompletionConfig.class
                )
                .withPropertyValues(
                        OTP_ENABLED + "=true"
                )
                .run(context -> {

                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .doesNotHaveBean(
                                    RegistrationCompletionProperties.class
                            );
                });
    }

    // Explicit configuration binding

    @ParameterizedTest
    @CsvSource({
            "true, true",
            "true, false",
            "false, true",
            "false, false"
    })
    void bindsExplicitPreferenceCombinations(
            boolean marketingEmail,
            boolean nonCriticalTelegram
    ) {

        enabledRunner()
                .withPropertyValues(
                        MARKETING_EMAIL + "=" + marketingEmail,
                        NON_CRITICAL_TELEGRAM + "="
                                + nonCriticalTelegram,
                        RETENTION + "=10m"
                )
                .run(context -> {

                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .hasSingleBean(
                                    RegistrationCompletionProperties.class
                            );

                    RegistrationCompletionProperties properties =
                            context.getBean(
                                    RegistrationCompletionProperties.class
                            );

                    var preferences =
                            properties.requireInitialPreferences();

                    assertThat(
                            preferences.marketingEmailEnabled()
                    ).isEqualTo(marketingEmail);

                    assertThat(
                            preferences.nonCriticalTelegramEnabled()
                    ).isEqualTo(nonCriticalTelegram);

                    assertThat(
                            properties.usableIdempotencyRetention()
                    ).contains(Duration.ofMinutes(10));
                });
    }

    // Missing configuration

    @Test
    void missingSettingsDoNotPreventApplicationContextStartup() {

        enabledRunner().run(context -> {

            assertThat(context).hasNotFailed();

            assertThat(context)
                    .hasSingleBean(
                            RegistrationCompletionProperties.class
                    );

            RegistrationCompletionProperties properties =
                    context.getBean(
                            RegistrationCompletionProperties.class
                    );

            assertThat(
                    properties.initialMarketingEmailEnabled()
            ).isNull();

            assertThat(
                    properties.initialNonCriticalTelegramEnabled()
            ).isNull();

            assertThat(
                    properties.idempotencyRetention()
            ).isNull();

            assertThat(
                    properties.usableIdempotencyRetention()
            ).isEmpty();

            assertPreferencesUnavailable(properties);
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void missingMarketingEmailPreferenceIsNotDefaulted(
            boolean telegramPreference
    ) {

        enabledRunner()
                .withPropertyValues(
                        NON_CRITICAL_TELEGRAM + "="
                                + telegramPreference,
                        RETENTION + "=10m"
                )
                .run(context -> {

                    assertThat(context).hasNotFailed();

                    RegistrationCompletionProperties properties =
                            context.getBean(
                                    RegistrationCompletionProperties.class
                            );

                    assertThat(
                            properties.initialMarketingEmailEnabled()
                    ).isNull();

                    assertPreferencesUnavailable(properties);
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void missingTelegramPreferenceIsNotDefaulted(
            boolean marketingEmailPreference
    ) {

        enabledRunner()
                .withPropertyValues(
                        MARKETING_EMAIL + "="
                                + marketingEmailPreference,
                        RETENTION + "=10m"
                )
                .run(context -> {

                    assertThat(context).hasNotFailed();

                    RegistrationCompletionProperties properties =
                            context.getBean(
                                    RegistrationCompletionProperties.class
                            );

                    assertThat(
                            properties.initialNonCriticalTelegramEnabled()
                    ).isNull();

                    assertPreferencesUnavailable(properties);
                });
    }

    @Test
    void missingRetentionDoesNotInventDefaultDuration() {

        enabledRunner()
                .withPropertyValues(
                        MARKETING_EMAIL + "=false",
                        NON_CRITICAL_TELEGRAM + "=true"
                )
                .run(context -> {

                    assertThat(context).hasNotFailed();

                    RegistrationCompletionProperties properties =
                            context.getBean(
                                    RegistrationCompletionProperties.class
                            );

                    assertThat(
                            properties.usableIdempotencyRetention()
                    ).isEmpty();

                    var preferences =
                            properties.requireInitialPreferences();

                    assertThat(
                            preferences.marketingEmailEnabled()
                    ).isFalse();

                    assertThat(
                            preferences.nonCriticalTelegramEnabled()
                    ).isTrue();
                });
    }

    // Retention validation

    @ParameterizedTest
    @ValueSource(longs = {
            -1L,
            0L,
            1L,
            999L
    })
    void rejectsRetentionBelowPersistencePrecision(
            long nanoseconds
    ) {

        RegistrationCompletionProperties properties =
                new RegistrationCompletionProperties(
                        false,
                        true,
                        Duration.ofNanos(nanoseconds)
                );

        assertThat(
                properties.usableIdempotencyRetention()
        ).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(longs = {
            1000L,
            1001L,
            1000000L
    })
    void acceptsRetentionAtOrAbovePersistencePrecision(
            long nanoseconds
    ) {

        Duration retention =
                Duration.ofNanos(nanoseconds);

        RegistrationCompletionProperties properties =
                new RegistrationCompletionProperties(
                        false,
                        true,
                        retention
                );

        assertThat(
                properties.usableIdempotencyRetention()
        ).contains(retention);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "0s",
            "-1s"
    })
    void invalidRetentionCanBindWithoutPreventingStartup(
            String retention
    ) {

        enabledRunner()
                .withPropertyValues(
                        MARKETING_EMAIL + "=false",
                        NON_CRITICAL_TELEGRAM + "=true",
                        RETENTION + "=" + retention
                )
                .run(context -> {

                    assertThat(context).hasNotFailed();

                    RegistrationCompletionProperties properties =
                            context.getBean(
                                    RegistrationCompletionProperties.class
                            );

                    assertThat(
                            properties.usableIdempotencyRetention()
                    ).isEmpty();
                });
    }

    // Safe operational error contract

    @Test
    void configurationUnavailableErrorIsStableAndSafe() {

        ApexBankException exception =
                RegistrationCompletionProperties.unavailable();

        assertThat(exception.getErrorCode())
                .isEqualTo(
                        "REGISTRATION_CONFIGURATION_UNAVAILABLE"
                );

        assertThat(exception.getStatus())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        assertThat(exception.getMessage())
                .isEqualTo(
                        "Registration is temporarily unavailable."
                );

        assertThat(exception.getDetails()).isNull();
    }

    // Test helpers

    private WebApplicationContextRunner enabledRunner() {

        return webRunner.withPropertyValues(
                OTP_ENABLED + "=true"
        );
    }

    private static void assertPreferencesUnavailable(
            RegistrationCompletionProperties properties
    ) {

        assertThatThrownBy(
                properties::requireInitialPreferences
        )
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {

                            assertThat(exception.getErrorCode())
                                    .isEqualTo(
                                            "REGISTRATION_CONFIGURATION_UNAVAILABLE"
                                    );

                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            HttpStatus.SERVICE_UNAVAILABLE
                                    );

                            assertThat(exception.getMessage())
                                    .isEqualTo(
                                            "Registration is temporarily unavailable."
                                    );

                            assertThat(exception.getDetails())
                                    .isNull();
                        }
                );
    }
}