package com.apexbank.modules.organization.api.configuration;

import com.apexbank.modules.organization.application.configuration.ManageDebitCardConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class BankConfigurationHttpActivationTest {
    private final WebApplicationContextRunner web = new WebApplicationContextRunner()
            .withBean(ManageDebitCardConfiguration.class, () -> mock(ManageDebitCardConfiguration.class))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withUserConfiguration(DebitCardConfigurationController.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true");

    @Test
    void policyRoutesRequireExplicitOrganizationAndJwtActivation() {
        web.withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).doesNotHaveBean(DebitCardConfigurationController.class));
        enabled("test").withPropertyValues("apexbank.auth.jwt.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(DebitCardConfigurationController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void policyRoutesUseTheExistingDirectHttpSetting(String profile) {
        enabled(profile).run(context -> assertThat(context).hasSingleBean(DebitCardConfigurationController.class));
        enabled(profile).withPropertyValues("server.forward-headers-strategy=framework")
                .run(context -> assertThat(context).doesNotHaveBean(DebitCardConfigurationController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod"})
    void policyRoutesStayDisabledInProduction(String profile) {
        enabled(profile).run(context -> assertThat(context).doesNotHaveBean(DebitCardConfigurationController.class));
    }

    private WebApplicationContextRunner enabled(String profile) {
        return web.withPropertyValues("apexbank.organization.http-enabled=true", "spring.profiles.active=" + profile);
    }
}
