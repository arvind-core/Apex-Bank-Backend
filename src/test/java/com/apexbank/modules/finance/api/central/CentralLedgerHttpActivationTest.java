package com.apexbank.modules.finance.api.central;

import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.finance.application.central.ReadCentralLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CentralLedgerHttpActivationTest {
    private final WebApplicationContextRunner direct = new WebApplicationContextRunner()
            .withBean(InjectCentralFunds.class, () -> mock(InjectCentralFunds.class))
            .withBean(ReadCentralLedger.class, () -> mock(ReadCentralLedger.class))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withUserConfiguration(CentralLedgerController.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true");

    @Test
    void defaultsToDisabledAndRequiresJwt() {
        direct.withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).doesNotHaveBean(CentralLedgerController.class));
        enabled("test").withPropertyValues("apexbank.auth.jwt.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(CentralLedgerController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void enablesExplicitDirectLocalAndTest(String profile) {
        enabled(profile).run(context -> assertThat(context).hasSingleBean(CentralLedgerController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "staging"})
    void blocksUnsupportedProfiles(String profile) {
        enabled(profile).run(context -> assertThat(context).doesNotHaveBean(CentralLedgerController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"native", "framework"})
    void blocksForwardedHeaders(String headers) {
        enabled("test").withPropertyValues("server.forward-headers-strategy=" + headers)
                .run(context -> assertThat(context).doesNotHaveBean(CentralLedgerController.class));
    }

    private WebApplicationContextRunner enabled(String profile) {
        return direct.withPropertyValues("apexbank.finance.central-ledger.http-enabled=true",
                "spring.profiles.active=" + profile);
    }
}
