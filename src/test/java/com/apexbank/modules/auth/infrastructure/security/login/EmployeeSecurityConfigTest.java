package com.apexbank.modules.auth.infrastructure.security.login;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.core.io.support.ResourcePropertySource;

import static org.assertj.core.api.Assertions.assertThat;

class EmployeeSecurityConfigTest {

    private static final String PREFIX = "apexbank.auth.employee-security.";
    private final WebApplicationContextRunner context = new WebApplicationContextRunner()
            .withUserConfiguration(EmployeeSecurityConfig.class);

    @Test
    void missingOrDisabledPolicyDoesNotActivate() {
        context.run(application -> assertThat(application).doesNotHaveBean(EmployeeSecurityProperties.class));
        configured().withPropertyValues(PREFIX + "enabled=false", PREFIX + "invitation-hmac-key=")
                .run(application -> assertThat(application).doesNotHaveBean(EmployeeSecurityProperties.class));
    }

    @Test
    void validPolicyBindsExplicitApprovedValues() {
        configured().run(application -> {
            assertThat(application).hasSingleBean(EmployeeSecurityProperties.class);
            var policy = application.getBean(EmployeeSecurityProperties.class);
            assertThat(policy.login().failureIdentity().maxAttempts()).isEqualTo(3);
            assertThat(policy.otpVerify().reference().maxRequests()).isEqualTo(3);
            assertThat(policy.invitationValidity()).isEqualTo(java.time.Duration.ofHours(24));
            assertThat(policy.toString()).doesNotContain(policy.invitationHmacKey());
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"invitation-hmac-key=", "invitation-hmac-key=invalid", "invitation-validity=0s",
            "invitation-validity=25h", "login.request-ip.max-attempts=0", "login.block-duration=500ms",
            "otp-verify.reference.window=0s"})
    void enabledPolicyRejectsIncompleteOrInvalidSettings(String property) {
        configured().withPropertyValues(PREFIX + property)
                .run(application -> assertThat(application).hasFailed());
    }

    @Test
    void rejectsReusingTheInvitationKeyForOtherSecurityFunctions() {
        configured().withPropertyValues("apexbank.auth.login.rate-limit.hmac-key=${" + PREFIX + "invitation-hmac-key}")
                .run(application -> assertThat(application).hasFailed());
    }

    @Test
    void requiresProtectedOtpAndApprovedEnvironment() {
        configured().withPropertyValues("apexbank.auth.login.employee-otp.enabled=false")
                .run(application -> assertThat(application).hasFailed());
        configured().withPropertyValues("spring.profiles.active=test,prod")
                .run(application -> assertThat(application).hasFailed());
        context.withPropertyValues(PREFIX + "enabled=true")
                .run(application -> assertThat(application).hasFailed());
    }

    private WebApplicationContextRunner configured() {
        return context.withInitializer(application -> {
            try {
                application.getEnvironment().getPropertySources()
                        .addLast(new ResourcePropertySource("classpath:employee-security-test.properties"));
            } catch (java.io.IOException exception) {
                throw new IllegalStateException(exception);
            }
        }).withPropertyValues("spring.profiles.active=test", "apexbank.auth.login.enabled=true",
                "apexbank.auth.otp.enabled=true");
    }
}
