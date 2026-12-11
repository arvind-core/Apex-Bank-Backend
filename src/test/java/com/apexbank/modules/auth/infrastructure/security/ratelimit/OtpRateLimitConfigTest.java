package com.apexbank.modules.auth.infrastructure.security.ratelimit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class OtpRateLimitConfigTest {

    private final WebApplicationContextRunner webRunner =
            new WebApplicationContextRunner()
                    .withUserConfiguration(OtpRateLimitConfig.class);

    @Test
    void rateLimiterIsDisabledByDefault() {

        webRunner.run(context -> {
            assertThat(context).hasNotFailed();

            assertThat(context)
                    .doesNotHaveBean(OtpRateLimiter.class)
                    .doesNotHaveBean(OtpRateLimitKeyFactory.class);
        });
    }

    @Test
    void nonWebBootstrapDoesNotActivateRateLimiter() {

        new ApplicationContextRunner()
                .withUserConfiguration(OtpRateLimitConfig.class)
                .withPropertyValues(
                        "apexbank.auth.otp.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .doesNotHaveBean(OtpRateLimiter.class);
                });
    }

    @Test
    void enabledRateLimiterRequiresConfiguration() {

        webRunner
                .withBean(
                        StringRedisTemplate.class,
                        () -> mock(StringRedisTemplate.class))
                .withPropertyValues(
                        "apexbank.auth.otp.enabled=true")
                .run(context ->
                        assertThat(context).hasFailed());
    }

    @Test
    void bindsApprovedThresholdsFromTestConfiguration() {

        configuredRunner().run(context -> {

            assertThat(context).hasNotFailed();

            assertThat(context)
                    .hasSingleBean(OtpRateLimiter.class)
                    .hasSingleBean(OtpRateLimitKeyFactory.class);

            OtpRateLimitProperties properties =
                    context.getBean(OtpRateLimitProperties.class);

            int[] expectedLimits = {
                    5, 30, 10, 20, 120, 3, 5, 30, 5, 20
            };

            OtpRateLimiter.Scope[] scopes =
                    java.util.Arrays.stream(OtpRateLimiter.Scope.values())
                            .filter(scope -> !scope.employeeOnly())
                            .toArray(OtpRateLimiter.Scope[]::new);

            for (int i = 0; i < scopes.length; i++) {
                assertThat(properties.rule(scopes[i])
                        .maxRequests())
                        .isEqualTo(expectedLimits[i]);

                assertThat(properties.rule(scopes[i])
                        .window())
                        .isEqualTo(Duration.ofMinutes(15));
            }

            assertThat(properties.toString())
                    .doesNotContain(properties.hmacKey());
        });
    }

    @Test
    void rejectsMissingSecret() {

        configuredRunner()
                .withPropertyValues(
                        "apexbank.auth.otp.rate-limit.hmac-key=")
                .run(context ->
                        assertThat(context).hasFailed());
    }

    @Test
    void rejectsInvalidThresholdAndWindow() {

        assertThatThrownBy(() ->
                new OtpRateLimitProperties.Rule(
                        0, Duration.ofMinutes(15)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() ->
                new OtpRateLimitProperties.Rule(
                        5, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() ->
                new OtpRateLimitProperties.Rule(
                        5, Duration.ofDays(2)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void keysAreDeterministicPrivateAndScopeSeparated() {

        byte[] secret = new byte[32];
        Arrays.fill(secret, (byte) 7);

        OtpRateLimitKeyFactory factory =
                new OtpRateLimitKeyFactory(secret);

        String identifier = "customer@example.com";

        String first = factory.key(
                OtpRateLimiter.Scope.ISSUE_IDENTITY,
                identifier
        );

        assertThat(first)
                .startsWith(
                        "apexbank:auth:otp:rl:v1:{otp-rl}:"
                                + "issue:identity:")
                .doesNotContain(identifier)
                .endsWith(first.substring(first.length() - 64));

        assertThat(first.substring(first.length() - 64))
                .matches("[0-9a-f]{64}");

        assertThat(factory.key(
                OtpRateLimiter.Scope.ISSUE_IDENTITY,
                identifier
        )).isEqualTo(first);

        assertThat(factory.key(
                OtpRateLimiter.Scope.VERIFY_IDENTITY,
                identifier
        )).isNotEqualTo(first);

        assertThat(factory.key(
                OtpRateLimiter.Scope.ISSUE_IDENTITY,
                "another@example.com"
        )).isNotEqualTo(first);
    }

    @Test
    void rejectsInvalidKeyMaterialAndIdentifiers() {

        assertThatThrownBy(() ->
                new OtpRateLimitKeyFactory(new byte[32]))
                .isInstanceOf(IllegalArgumentException.class);

        byte[] secret = new byte[32];
        Arrays.fill(secret, (byte) 7);

        OtpRateLimitKeyFactory factory =
                new OtpRateLimitKeyFactory(secret);

        assertThatThrownBy(() -> factory.key(
                OtpRateLimiter.Scope.ISSUE_IDENTITY, ""))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> factory.key(
                OtpRateLimiter.Scope.ISSUE_IDENTITY, "a\0b"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void recoveryBindingUsesSeparateHmacNamespace() {

        byte[] secret = new byte[32];
        Arrays.fill(secret, (byte) 7);

        var factory =
                new OtpRateLimitKeyFactory(secret);

        String canonical =
                "email:customer@example.com";

        String binding =
                factory.recoveryIdentityDigest(canonical);

        assertThat(binding)
                .matches("[0-9a-f]{64}")
                .doesNotContain(canonical);

        assertThat(factory.recoveryIdentityDigest(
                canonical
        )).isEqualTo(binding);

        assertThat(factory.key(
                OtpRateLimiter.Scope.PUBLIC_RECOVERY_IDENTITY,
                canonical
        )).doesNotEndWith(binding);

        assertThat(factory.recoveryIdentityDigest(
                "email:another@example.com"
        )).isNotEqualTo(binding);

        assertThat(factory.recoveryIdentityDigest(
                "login:customer@example.com"
        )).isNotEqualTo(binding);
    }

    private WebApplicationContextRunner configuredRunner() {

        return webRunner
                .withInitializer(
                        new ConfigDataApplicationContextInitializer())
                .withBean(
                        StringRedisTemplate.class,
                        () -> mock(StringRedisTemplate.class))
                .withPropertyValues(
                        "spring.profiles.active=test",
                        "apexbank.auth.otp.enabled=true"
                );
    }
}
