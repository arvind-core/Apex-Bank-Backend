package com.apexbank.modules.account.api.opening;

import com.apexbank.modules.account.application.opening.OpenCustomerAccount;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AccountOpeningHttpActivationTest {
    private final WebApplicationContextRunner direct = new WebApplicationContextRunner()
            .withBean(OpenCustomerAccount.class, () -> mock(OpenCustomerAccount.class))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withUserConfiguration(AccountOpeningController.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true");

    @Test
    void requiresExplicitOptIn() {
        direct.withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).doesNotHaveBean(AccountOpeningController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"test", "local"})
    void permitsApprovedDirectProfiles(String profile) {
        enabled(profile).run(context -> assertThat(context).hasSingleBean(AccountOpeningController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "test,prod", "local,prod", "staging"})
    void blocksProductionAndOtherUnsupportedProfilesEvenWithOptIn(String profile) {
        enabled(profile).run(context -> assertThat(context).doesNotHaveBean(AccountOpeningController.class));
    }

    @Test
    void requiresJwtAndDirectConnections() {
        enabled("test").withPropertyValues("apexbank.auth.jwt.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(AccountOpeningController.class));
        enabled("test").withPropertyValues("server.forward-headers-strategy=framework")
                .run(context -> assertThat(context).doesNotHaveBean(AccountOpeningController.class));
    }

    private WebApplicationContextRunner enabled(String profile) {
        return direct.withPropertyValues("apexbank.account.http-enabled=true", "spring.profiles.active=" + profile);
    }
}
