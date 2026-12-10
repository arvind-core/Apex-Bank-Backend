package com.apexbank.modules.organization.api.management;

import com.apexbank.modules.organization.application.management.ManagerDeactivation;
import com.apexbank.modules.organization.application.management.ReplaceBranchManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AdminManagerManagementActivationTest {
    private final WebApplicationContextRunner local = new WebApplicationContextRunner()
            .withBean(ReplaceBranchManager.class, () -> mock(ReplaceBranchManager.class))
            .withBean(ManagerDeactivation.class, () -> mock(ManagerDeactivation.class))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withUserConfiguration(AdminManagerManagementController.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true");

    @Test
    void requiresExplicitActivationAndJwt() {
        local.withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).doesNotHaveBean(AdminManagerManagementController.class));
        enabled("test").withPropertyValues("apexbank.auth.jwt.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(AdminManagerManagementController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void enablesDirectLocalOrTestOnly(String profile) {
        enabled(profile).run(context -> assertThat(context).hasSingleBean(AdminManagerManagementController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "staging"})
    void blocksProductionAndUnsupportedProfiles(String profile) {
        enabled(profile).run(context -> assertThat(context).doesNotHaveBean(AdminManagerManagementController.class));
    }

    @Test
    void blocksForwardedHeaderHandling() {
        enabled("test").withPropertyValues("server.forward-headers-strategy=framework")
                .run(context -> assertThat(context).doesNotHaveBean(AdminManagerManagementController.class));
    }

    private WebApplicationContextRunner enabled(String profile) {
        return local.withPropertyValues("apexbank.organization.http-enabled=true", "spring.profiles.active=" + profile);
    }
}
