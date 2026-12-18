package com.apexbank.modules.loan.api;

import com.apexbank.modules.loan.application.LoanProducts;
import com.apexbank.modules.loan.application.LoanApplications;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class LoanProductHttpActivationTest {
    private final WebApplicationContextRunner context = new WebApplicationContextRunner()
            .withBean(LoanProducts.class, () -> mock(LoanProducts.class))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withUserConfiguration(LoanProductsController.Admin.class, LoanProductsController.Customer.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true");

    @Test
    void onlyEnablesEachCatalogWithItsExistingHttpSetting() {
        var local = context.withPropertyValues("spring.profiles.active=local");
        local.run(result -> assertThat(result).doesNotHaveBean(LoanProductsController.Admin.class)
                .doesNotHaveBean(LoanProductsController.Customer.class));
        local.withPropertyValues("apexbank.organization.http-enabled=true")
                .run(result -> assertThat(result).hasSingleBean(LoanProductsController.Admin.class)
                        .doesNotHaveBean(LoanProductsController.Customer.class));
        local.withPropertyValues("apexbank.account.http-enabled=true")
                .run(result -> assertThat(result).hasSingleBean(LoanProductsController.Customer.class)
                        .doesNotHaveBean(LoanProductsController.Admin.class));
    }

    @Test
    void applicationsWithoutDestinationRemainAvailableWhenOtpIsDisabled() {
        var applications = new WebApplicationContextRunner()
                .withBean(LoanApplications.class, () -> mock(LoanApplications.class))
                .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
                .withUserConfiguration(LoanApplicationsController.class, LoanApplicationsController.Proof.class)
                .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true",
                        "apexbank.account.http-enabled=true");
        applications.withPropertyValues("spring.profiles.active=test")
                .run(result -> assertThat(result).hasSingleBean(LoanApplicationsController.class)
                        .doesNotHaveBean(LoanApplicationsController.Proof.class));
        applications.withPropertyValues("spring.profiles.active=local", "apexbank.auth.otp.enabled=true")
                .run(result -> assertThat(result).hasSingleBean(LoanApplicationsController.Proof.class));
        applications.withPropertyValues("spring.profiles.active=local,prod", "apexbank.auth.otp.enabled=true")
                .run(result -> assertThat(result).doesNotHaveBean(LoanApplicationsController.class)
                        .doesNotHaveBean(LoanApplicationsController.Proof.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod"})
    void productionDisablesBothCatalogs(String profiles) {
        context.withPropertyValues("spring.profiles.active=" + profiles, "apexbank.organization.http-enabled=true",
                        "apexbank.account.http-enabled=true")
                .run(result -> assertThat(result).doesNotHaveBean(LoanProductsController.Admin.class)
                        .doesNotHaveBean(LoanProductsController.Customer.class));
    }
}
