package com.apexbank.modules.auth.api.email;

import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService;
import com.apexbank.shared.security.AuthHttpActivation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CustomerEmailChangeHttpActivationTest {
    private final WebApplicationContextRunner direct = new WebApplicationContextRunner()
            .withBean(OtpChallengeApplicationService.class, () -> mock(OtpChallengeApplicationService.class))
            .withBean(OtpClientIpResolver.class, () -> mock(OtpClientIpResolver.class))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withUserConfiguration(CustomerEmailChangeController.class)
            .withPropertyValues("server.forward-headers-strategy=none",
                    "apexbank.auth.jwt.enabled=true", "apexbank.auth.otp.enabled=true");

    @Test
    void defaultsToDisabled() {
        direct.withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).doesNotHaveBean(CustomerEmailChangeController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void permitsExplicitDirectLocalAndTestActivation(String profile) {
        enabled(profile).run(context -> {
            assertThat(context).hasSingleBean(CustomerEmailChangeController.class);
            assertThat(AuthHttpActivation.customerEmailChange(context.getEnvironment())).isTrue();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "staging"})
    void blocksOtherProfilesEvenWhenExplicitlyEnabled(String profile) {
        enabled(profile).run(context -> assertThat(context).doesNotHaveBean(CustomerEmailChangeController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"server.forward-headers-strategy=native", "server.forward-headers-strategy=framework",
            "apexbank.auth.jwt.enabled=false", "apexbank.auth.otp.enabled=false"})
    void requiresDirectConnectionsAndBothSecurityFoundations(String property) {
        enabled("test").withPropertyValues(property)
                .run(context -> assertThat(context).doesNotHaveBean(CustomerEmailChangeController.class));
    }

    private WebApplicationContextRunner enabled(String profile) {
        return direct.withPropertyValues("apexbank.auth.email-change.http-enabled=true", "spring.profiles.active=" + profile);
    }
}
