package com.apexbank.modules.organization.api.query;

import com.apexbank.modules.organization.application.branch.UpdateBranchDetails;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.modules.organization.application.query.ReadOrganization;
import com.apexbank.modules.organization.application.query.ReadManagerDashboard;
import com.apexbank.modules.organization.application.query.ReadManagerCustomers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class OrganizationReadActivationTest {
    private final WebApplicationContextRunner direct = new WebApplicationContextRunner()
            .withBean(ReadManagerDashboard.class, () -> mock(ReadManagerDashboard.class))
            .withBean(ReadManagerCustomers.class, () -> mock(ReadManagerCustomers.class))
            .withBean(ReadOrganization.class, () -> mock(ReadOrganization.class))
            .withBean(UpdateBranchDetails.class, () -> mock(UpdateBranchDetails.class))
            .withBean(ManagerBranchAccess.class, () -> mock(ManagerBranchAccess.class))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withUserConfiguration(AdminOrganizationQueryController.class, ManagerAssignedBranchesController.class,
                    ManagerCustomersController.class, ManagerDashboardController.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true");

    @Test
    void readsRequireExplicitActivationAndJwt() {
        direct.withPropertyValues("spring.profiles.active=test").run(context -> {
            assertThat(context).doesNotHaveBean(AdminOrganizationQueryController.class);
            assertThat(context).doesNotHaveBean(ManagerAssignedBranchesController.class);
            assertThat(context).doesNotHaveBean(ManagerCustomersController.class);
            assertThat(context).doesNotHaveBean(ManagerDashboardController.class);
        });
        enabled("test").withPropertyValues("apexbank.auth.jwt.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(AdminOrganizationQueryController.class);
            assertThat(context).doesNotHaveBean(ManagerAssignedBranchesController.class);
            assertThat(context).doesNotHaveBean(ManagerCustomersController.class);
            assertThat(context).doesNotHaveBean(ManagerDashboardController.class);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void directLocalAndTestProfilesCanEnableTheControllers(String profile) {
        enabled(profile).run(context -> {
            assertThat(context).hasSingleBean(AdminOrganizationQueryController.class);
            assertThat(context).hasSingleBean(ManagerAssignedBranchesController.class);
            assertThat(context).hasSingleBean(ManagerCustomersController.class);
            assertThat(context).hasSingleBean(ManagerDashboardController.class);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "test,prod", "local,prod", "staging"})
    void productionAndUnsupportedProfilesCannotEnableTheControllers(String profile) {
        enabled(profile).run(context -> {
            assertThat(context).doesNotHaveBean(AdminOrganizationQueryController.class);
            assertThat(context).doesNotHaveBean(ManagerAssignedBranchesController.class);
            assertThat(context).doesNotHaveBean(ManagerCustomersController.class);
            assertThat(context).doesNotHaveBean(ManagerDashboardController.class);
        });
    }

    @Test
    void forwardedHeaderHandlingDisablesTheControllers() {
        enabled("test").withPropertyValues("server.forward-headers-strategy=framework").run(context -> {
            assertThat(context).doesNotHaveBean(AdminOrganizationQueryController.class);
            assertThat(context).doesNotHaveBean(ManagerAssignedBranchesController.class);
            assertThat(context).doesNotHaveBean(ManagerCustomersController.class);
            assertThat(context).doesNotHaveBean(ManagerDashboardController.class);
        });
    }

    private WebApplicationContextRunner enabled(String profile) {
        return direct.withPropertyValues("spring.profiles.active=" + profile, "apexbank.organization.http-enabled=true");
    }
}
