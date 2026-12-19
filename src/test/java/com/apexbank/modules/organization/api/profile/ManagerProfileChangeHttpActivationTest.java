package com.apexbank.modules.organization.api.profile;

import com.apexbank.modules.organization.application.management.ManagerProfileChangeReviews;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ManagerProfileChangeHttpActivationTest {
    private final WebApplicationContextRunner context = new WebApplicationContextRunner()
            .withBean(ManagerProfileChangeReviews.class, () -> mock(ManagerProfileChangeReviews.class))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withUserConfiguration(ManagerProfileChangeController.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true");

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void activatesOnlyForExplicitDirectOrganizationHttp(String profile) {
        context.withPropertyValues("spring.profiles.active=" + profile, "apexbank.organization.http-enabled=true")
                .run(app -> assertThat(app).hasSingleBean(ManagerProfileChangeController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "staging"})
    void blocksOtherProfiles(String profile) {
        context.withPropertyValues("spring.profiles.active=" + profile, "apexbank.organization.http-enabled=true")
                .run(app -> assertThat(app).doesNotHaveBean(ManagerProfileChangeController.class));
    }

    @Test
    void defaultsToDisabledAndRejectsForwardedRequests() {
        context.withPropertyValues("spring.profiles.active=test")
                .run(app -> assertThat(app).doesNotHaveBean(ManagerProfileChangeController.class));
        context.withPropertyValues("spring.profiles.active=test", "apexbank.organization.http-enabled=true",
                        "server.forward-headers-strategy=framework")
                .run(app -> assertThat(app).doesNotHaveBean(ManagerProfileChangeController.class));
    }
}
