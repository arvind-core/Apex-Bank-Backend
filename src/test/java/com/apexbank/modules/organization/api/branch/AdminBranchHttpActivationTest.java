package com.apexbank.modules.organization.api.branch;

import com.apexbank.modules.organization.application.branch.CreateBranch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AdminBranchHttpActivationTest {
    private final WebApplicationContextRunner direct = new WebApplicationContextRunner()
            .withBean(CreateBranch.class, () -> mock(CreateBranch.class))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withUserConfiguration(AdminBranchController.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true");

    @Test
    void defaultsToDisabledAndRequiresJwt() {
        direct.withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).doesNotHaveBean(AdminBranchController.class));
        enabled("test").withPropertyValues("apexbank.auth.jwt.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(AdminBranchController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void enablesExplicitDirectLocalAndTest(String profile) {
        enabled(profile).run(context -> assertThat(context).hasSingleBean(AdminBranchController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "staging"})
    void blocksUnsupportedProfiles(String profile) {
        enabled(profile).run(context -> assertThat(context).doesNotHaveBean(AdminBranchController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"native", "framework"})
    void blocksForwardedHeaders(String headers) {
        enabled("test").withPropertyValues("server.forward-headers-strategy=" + headers)
                .run(context -> assertThat(context).doesNotHaveBean(AdminBranchController.class));
    }

    private WebApplicationContextRunner enabled(String profile) {
        return direct.withPropertyValues("apexbank.organization.http-enabled=true", "spring.profiles.active=" + profile);
    }
}
