package com.apexbank.modules.organization.api.branch;

import com.apexbank.modules.organization.application.decommission.BranchDecommissioning;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class BranchDecommissionHttpActivationTest {
    private final WebApplicationContextRunner context = new WebApplicationContextRunner()
            .withBean(BranchDecommissioning.class, () -> mock(BranchDecommissioning.class))
            .withBean(JsonMapper.class, JsonMapper::new).withUserConfiguration(BranchDecommissionController.class)
            .withPropertyValues("apexbank.auth.jwt.enabled=true", "apexbank.organization.http-enabled=true",
                    "server.forward-headers-strategy=none");

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void registersForDirectLocalAndTestHttp(String profiles) {
        context.withPropertyValues("spring.profiles.active=" + profiles)
                .run(app -> assertThat(app).hasSingleBean(BranchDecommissionController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "staging"})
    void neverRegistersOutsideDirectLocalAndTestHttp(String profiles) {
        context.withPropertyValues("spring.profiles.active=" + profiles)
                .run(app -> assertThat(app).doesNotHaveBean(BranchDecommissionController.class));
    }
}
