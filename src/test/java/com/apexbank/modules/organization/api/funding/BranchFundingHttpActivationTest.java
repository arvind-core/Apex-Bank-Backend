package com.apexbank.modules.organization.api.funding;

import com.apexbank.modules.organization.application.funding.BranchFundingRequests;
import com.apexbank.modules.organization.application.funding.DecideBranchFunding;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class BranchFundingHttpActivationTest {
    private final WebApplicationContextRunner context = new WebApplicationContextRunner()
            .withBean(BranchFundingRequests.class, () -> mock(BranchFundingRequests.class))
            .withBean(DecideBranchFunding.class, () -> mock(DecideBranchFunding.class))
            .withBean(JsonMapper.class, JsonMapper::new).withUserConfiguration(BranchFundingController.class)
            .withPropertyValues("apexbank.auth.jwt.enabled=true", "apexbank.organization.http-enabled=true",
                    "server.forward-headers-strategy=none");

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void registersForDirectLocalAndTestHttp(String profiles) {
        context.withPropertyValues("spring.profiles.active=" + profiles)
                .run(app -> assertThat(app).hasSingleBean(BranchFundingController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "staging"})
    void neverRegistersOutsideDirectLocalAndTestHttp(String profiles) {
        context.withPropertyValues("spring.profiles.active=" + profiles)
                .run(app -> assertThat(app).doesNotHaveBean(BranchFundingController.class));
    }
}
