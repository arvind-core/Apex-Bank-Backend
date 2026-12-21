package com.apexbank.modules.auth.api.telegram;

import com.apexbank.modules.auth.application.otp.CustomerTelegramLink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class TelegramHttpActivationTest {
    private final WebApplicationContextRunner web = new WebApplicationContextRunner()
            .withBean(CustomerTelegramLink.class, () -> mock(CustomerTelegramLink.class))
            .withUserConfiguration(CustomerTelegramController.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true",
                    "apexbank.auth.otp.enabled=true", "apexbank.customer.profile.http-enabled=true",
                    "apexbank.auth.telegram.http-enabled=true");

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "default"})
    void blocksIneligibleProfilesEvenWhenExplicitlyEnabled(String profile) {
        web.withPropertyValues("spring.profiles.active=" + profile)
                .run(context -> assertThat(context).doesNotHaveBean(CustomerTelegramController.class));
    }

    @Test
    void requiresEveryPublicActivationGate() {
        var local = web.withPropertyValues("spring.profiles.active=local");
        local.run(context -> assertThat(context).hasSingleBean(CustomerTelegramController.class));
        for (String property : new String[]{"apexbank.auth.jwt.enabled", "apexbank.auth.otp.enabled",
                "apexbank.customer.profile.http-enabled", "apexbank.auth.telegram.http-enabled"}) {
            local.withPropertyValues(property + "=false")
                    .run(context -> assertThat(context).doesNotHaveBean(CustomerTelegramController.class));
        }
        local.withPropertyValues("server.forward-headers-strategy=framework")
                .run(context -> assertThat(context).doesNotHaveBean(CustomerTelegramController.class));
    }
}
