package com.apexbank.modules.account.api.moneyrequest;

import com.apexbank.modules.account.application.moneyrequest.MoneyRequests;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer;
import com.apexbank.modules.upi.application.UpiRecipients;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class MoneyRequestsHttpActivationTest {
    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withBean(MoneyRequests.class, () -> mock(MoneyRequests.class))
            .withBean(ExecuteAccountTransfer.class, () -> mock(ExecuteAccountTransfer.class))
            .withBean(UpiRecipients.class, () -> mock(UpiRecipients.class))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withUserConfiguration(MoneyRequestsController.class)
            .withPropertyValues("apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none");

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void registersForOptedInDirectProfiles(String profile) {
        enabled(profile).run(context -> assertThat(context).hasSingleBean(MoneyRequestsController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "staging"})
    void keepsRoutesDisabledInOtherProfiles(String profile) {
        enabled(profile).run(context -> assertThat(context).doesNotHaveBean(MoneyRequestsController.class));
    }

    @Test
    void requiresAccountOptInJwtAndDirectConnections() {
        runner.withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).doesNotHaveBean(MoneyRequestsController.class));
        enabled("test").withPropertyValues("apexbank.auth.jwt.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(MoneyRequestsController.class));
        enabled("test").withPropertyValues("server.forward-headers-strategy=framework")
                .run(context -> assertThat(context).doesNotHaveBean(MoneyRequestsController.class));
    }

    private WebApplicationContextRunner enabled(String profile) {
        return runner.withPropertyValues("apexbank.account.http-enabled=true", "spring.profiles.active=" + profile);
    }
}
