package com.apexbank.modules.account.api.query;

import com.apexbank.modules.account.application.query.ReadCustomerAccounts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AccountReadHttpActivationTest {
    private final WebApplicationContextRunner direct = new WebApplicationContextRunner()
            .withBean(ReadCustomerAccounts.class, () -> mock(ReadCustomerAccounts.class))
            .withUserConfiguration(AccountReadController.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true");

    @Test
    void requiresExplicitOptIn() {
        direct.withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).doesNotHaveBean(AccountReadController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"test", "local"})
    void permitsApprovedDirectProfiles(String profile) {
        enabled(profile).run(context -> assertThat(context).hasSingleBean(AccountReadController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "staging"})
    void blocksUnsupportedProfilesEvenWithOptIn(String profile) {
        enabled(profile).run(context -> assertThat(context).doesNotHaveBean(AccountReadController.class));
    }

    @Test
    void requiresJwtAndDirectConnections() {
        enabled("test").withPropertyValues("apexbank.auth.jwt.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(AccountReadController.class));
        enabled("test").withPropertyValues("server.forward-headers-strategy=framework")
                .run(context -> assertThat(context).doesNotHaveBean(AccountReadController.class));
    }

    private WebApplicationContextRunner enabled(String profile) {
        return direct.withPropertyValues("apexbank.account.http-enabled=true", "spring.profiles.active=" + profile);
    }
}
