package com.apexbank.modules.account.api.branchtransfer;

import com.apexbank.modules.account.application.branchtransfer.BranchTransfers;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class BranchTransferHttpActivationTest {
    private final WebApplicationContextRunner context = new WebApplicationContextRunner()
            .withBean(BranchTransfers.class, () -> mock(BranchTransfers.class))
            .withBean(JsonMapper.class, JsonMapper::new)
            .withUserConfiguration(BranchTransferController.class)
            .withPropertyValues("apexbank.auth.jwt.enabled=true", "apexbank.account.http-enabled=true",
                    "server.forward-headers-strategy=none");

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void registersOnlyForDirectLocalOrTestHttp(String profiles) {
        context.withPropertyValues("spring.profiles.active=" + profiles)
                .run(app -> assertThat(app).hasSingleBean(BranchTransferController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "staging", "test,prod"})
    void staysDisabledOutsideSupportedProfiles(String profiles) {
        context.withPropertyValues("spring.profiles.active=" + profiles)
                .run(app -> assertThat(app).doesNotHaveBean(BranchTransferController.class));
    }
}
