package com.apexbank.modules.auth.infrastructure.security.login;
import com.apexbank.modules.auth.application.login.LoginAbuseProtection;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class LoginRateLimitConfigTest {

    private static final String PREFIX =
            "apexbank.auth.login.rate-limit.";

    private static final String TEST_KEY =
            createTestKey();

    private final WebApplicationContextRunner webRunner =
            new WebApplicationContextRunner()
                    .withUserConfiguration(
                            LoginRateLimitConfig.class
                    )
                    .withBean(
                            StringRedisTemplate.class,
                            () -> mock(StringRedisTemplate.class)
                    );

    @Test
    void disabledByDefault() {

        webRunner.run(context -> {

            assertThat(context).hasNotFailed();

            assertThat(context)
                    .doesNotHaveBean(
                            LoginRateLimitProperties.class
                    )
                    .doesNotHaveBean(
                            LoginRateLimitKeyFactory.class
                    )
                    .doesNotHaveBean(
                            LettuceClientOptionsBuilderCustomizer.class
                    )
                    .doesNotHaveBean(LoginAbuseProtection.class);
        });
    }

    @Test
    void nonWebBootstrapDoesNotActivateLoginSecurity() {

        new ApplicationContextRunner()
                .withUserConfiguration(
                        LoginRateLimitConfig.class
                )
                .withPropertyValues(
                        "apexbank.auth.login.enabled=true"
                )
                .run(context -> {

                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .doesNotHaveBean(
                                    LoginRateLimitProperties.class
                            )
                            .doesNotHaveBean(
                                    LoginRateLimitKeyFactory.class
                            )
                            .doesNotHaveBean(
                                    LettuceClientOptionsBuilderCustomizer.class
                            )
                            .doesNotHaveBean(LoginAbuseProtection.class);
                });
    }

    @Test
    void enabledLoginRequiresMandatoryConfiguration() {

        webRunner
                .withPropertyValues(
                        "apexbank.auth.login.enabled=true"
                )
                .run(context ->
                        assertThat(context).hasFailed());
    }

    @Test
    void bindsIndependentTestOnlyPolicies() {

        configuredRunner().run(context -> {

            assertThat(context).hasNotFailed();

            assertThat(context)
                    .hasSingleBean(
                            LoginRateLimitProperties.class
                    )
                    .hasSingleBean(
                            LoginRateLimitKeyFactory.class
                    )
                    .hasSingleBean(
                            LettuceClientOptionsBuilderCustomizer.class
                    )
                    .hasSingleBean(LoginAbuseProtection.class);

            LoginRateLimitProperties properties =
                    context.getBean(
                            LoginRateLimitProperties.class
                    );

            assertThat(properties.requestIp())
                    .isEqualTo(
                            new LoginRateLimitProperties.Rule(
                                    30,
                                    Duration.ofMinutes(5)
                            )
                    );

            assertThat(properties.requestIdentity())
                    .isEqualTo(
                            new LoginRateLimitProperties.Rule(
                                    10,
                                    Duration.ofMinutes(4)
                            )
                    );

            assertThat(properties.failureIp())
                    .isEqualTo(
                            new LoginRateLimitProperties.Rule(
                                    15,
                                    Duration.ofMinutes(10)
                            )
                    );

            assertThat(properties.failureIdentity())
                    .isEqualTo(
                            new LoginRateLimitProperties.Rule(
                                    5,
                                    Duration.ofMinutes(8)
                            )
                    );

            assertThat(properties.blockDuration())
                    .isEqualTo(Duration.ofMinutes(20));

            assertThat(properties.toString())
                    .doesNotContain(TEST_KEY);
        });
    }

    @Test
    void activationDoesNotRequireOtpOrJwt() {

        configuredRunner()
                .withPropertyValues(
                        "apexbank.auth.otp.enabled=false",
                        "apexbank.auth.jwt.enabled=false"
                )
                .run(context -> {

                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .hasSingleBean(
                                    LoginRateLimitKeyFactory.class
                            )
                            .hasSingleBean(
                                    LettuceClientOptionsBuilderCustomizer.class
                            )
                            .hasSingleBean(LoginAbuseProtection.class);
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "invalid-base64",
            "AQIDBA==",
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    })
    void rejectsInvalidSecret(String invalidSecret) {

        configuredRunner()
                .withPropertyValues(
                        PREFIX + "hmac-key=" + invalidSecret
                )
                .run(context ->
                        assertThat(context).hasFailed());
    }

    @Test
    void rejectsUnpaddedBase64Secret() {

        String unpadded = TEST_KEY.substring(
                0,
                TEST_KEY.length() - 1
        );

        configuredRunner()
                .withPropertyValues(
                        PREFIX + "hmac-key=" + unpadded
                )
                .run(context ->
                        assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "request-ip.max-attempts=0",
            "request-identity.max-attempts=-1",
            "failure-ip.max-attempts=0",
            "failure-identity.max-attempts=-5",
            "request-ip.window=0s",
            "request-identity.window=25h",
            "failure-ip.window=500ms",
            "failure-identity.window=-1s",
            "block-duration=0s",
            "block-duration=25h"
    })
    void rejectsInvalidPolicyConfiguration(
            String property
    ) {

        configuredRunner()
                .withPropertyValues(PREFIX + property)
                .run(context ->
                        assertThat(context).hasFailed());
    }

    @Test
    void rejectsSubMillisecondDurationPrecision() {

        assertThatThrownBy(() ->
                new LoginRateLimitProperties.Rule(
                        5,
                        Duration.ofSeconds(1)
                                .plusNanos(1)
                ))
                .isInstanceOf(
                        IllegalArgumentException.class
                );
    }

    @Test
    void acceptsTechnicalDurationBoundaries() {

        assertThat(
                new LoginRateLimitProperties.Rule(
                        1,
                        Duration.ofSeconds(1)
                ).window()
        ).isEqualTo(Duration.ofSeconds(1));

        assertThat(
                new LoginRateLimitProperties.Rule(
                        1,
                        Duration.ofDays(1)
                ).window()
        ).isEqualTo(Duration.ofDays(1));
    }

    @Test
    void disabledLoginDoesNotRequireRedisInfrastructure() {

        new WebApplicationContextRunner()
                .withUserConfiguration(
                        LoginRateLimitConfig.class
                )
                .run(context -> {

                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .doesNotHaveBean(
                                    LoginAbuseProtection.class
                            );
                });
    }

    @Test
    void disabledLoginDoesNotRegisterAdapterEvenWithRedis() {

        webRunner
                .withPropertyValues(
                        "apexbank.auth.login.enabled=false"
                )
                .run(context -> {

                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .doesNotHaveBean(
                                    LoginAbuseProtection.class
                            );
                });
    }

    private WebApplicationContextRunner configuredRunner() {

        return webRunner.withPropertyValues(

                "apexbank.auth.login.enabled=true",

                PREFIX + "hmac-key=" + TEST_KEY,

                PREFIX + "request-ip.max-attempts=30",
                PREFIX + "request-ip.window=5m",

                PREFIX + "request-identity.max-attempts=10",
                PREFIX + "request-identity.window=4m",

                PREFIX + "failure-ip.max-attempts=15",
                PREFIX + "failure-ip.window=10m",

                PREFIX + "failure-identity.max-attempts=5",
                PREFIX + "failure-identity.window=8m",

                PREFIX + "block-duration=20m"
        );
    }

    private static String createTestKey() {

        byte[] bytes = new byte[32];

        Arrays.fill(bytes, (byte) 7);

        return Base64.getEncoder()
                .encodeToString(bytes);
    }
}
