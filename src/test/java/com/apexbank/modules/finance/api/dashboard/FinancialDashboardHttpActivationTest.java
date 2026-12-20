package com.apexbank.modules.finance.api.dashboard;

import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialActivity;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class FinancialDashboardHttpActivationTest {
    @ParameterizedTest
    @CsvSource({
            "local,none,true,true,true,true", "test,none,true,true,true,true",
            "test,none,false,true,true,false", "test,none,true,false,true,false", "test,none,false,false,true,false",
            "test,none,true,true,false,false", "test,framework,true,true,true,false",
            "test,native,true,true,true,false", "'local,prod',none,true,true,true,false",
            "'test,prod',none,true,true,true,false", "prod,none,true,true,true,false",
            "staging,none,true,true,true,false"
    })
    void requiresBothOptInsAndDirectLocalOrTest(String profiles, String forwarded, boolean organization,
            boolean central, boolean jwt, boolean enabled) {
        new WebApplicationContextRunner()
                .withBean(ReadFinancialDashboard.class, () -> mock(ReadFinancialDashboard.class))
                .withBean(ReadFinancialActivity.class, () -> mock(ReadFinancialActivity.class))
                .withUserConfiguration(FinancialDashboardController.class)
                .withPropertyValues("spring.profiles.active=" + profiles, "server.forward-headers-strategy=" + forwarded,
                        "apexbank.organization.http-enabled=" + organization,
                        "apexbank.finance.central-ledger.http-enabled=" + central, "apexbank.auth.jwt.enabled=" + jwt)
                .run(context -> assertThat(context.getBeansOfType(FinancialDashboardController.class))
                        .hasSize(enabled ? 1 : 0));
    }
}
