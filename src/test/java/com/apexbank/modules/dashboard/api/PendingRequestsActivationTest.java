package com.apexbank.modules.dashboard.api;

import com.apexbank.modules.dashboard.application.CustomerDashboard;
import com.apexbank.modules.dashboard.application.PendingRequests;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class PendingRequestsActivationTest {
    private final WebApplicationContextRunner runner =
            new WebApplicationContextRunner()
                    .withUserConfiguration(PendingRequestsController.class, CustomerDashboardController.class)
                    .withBean(PendingRequests.class, () -> mock(PendingRequests.class))
                    .withBean(CustomerDashboard.class, () -> mock(CustomerDashboard.class))
                    .withPropertyValues("apexbank.auth.jwt.enabled=true",
                            "apexbank.customer.profile.http-enabled=true", "apexbank.account.http-enabled=true",
                            "server.forward-headers-strategy=none", "spring.profiles.active=test");

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void registersForDirectLocalAndTest(String profile) {
        runner.withPropertyValues("spring.profiles.active=" + profile)
                .run(context -> assertThat(context).hasSingleBean(PendingRequestsController.class)
                        .hasSingleBean(CustomerDashboardController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"spring.profiles.active=prod", "spring.profiles.active=local,prod",
            "spring.profiles.active=test,prod", "spring.profiles.active=other", "server.forward-headers-strategy=framework",
            "server.forward-headers-strategy=native",
            "apexbank.customer.profile.http-enabled=false", "apexbank.account.http-enabled=false",
            "apexbank.auth.jwt.enabled=false"})
    void blocksUnsupportedActivation(String override) {
        runner.withPropertyValues(override)
                .run(context -> assertThat(context).doesNotHaveBean(PendingRequestsController.class)
                        .doesNotHaveBean(CustomerDashboardController.class));
    }
}
