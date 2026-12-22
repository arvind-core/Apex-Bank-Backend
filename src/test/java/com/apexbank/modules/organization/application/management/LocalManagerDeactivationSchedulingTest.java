package com.apexbank.modules.organization.application.management;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class LocalManagerDeactivationSchedulingTest {
    private static final String FLAG = "apexbank.organization.manager-deactivation-local-enabled";
    private static final String ORGANIZATION = "apexbank.organization.http-enabled";
    private static final String JWT = "apexbank.auth.jwt.enabled";
    private static final String DIRECT = "server.forward-headers-strategy";
    private final ManagerDeactivationReconciliation reconciliation = mock(ManagerDeactivationReconciliation.class);
    private final WebApplicationContextRunner servlet = new WebApplicationContextRunner()
            .withUserConfiguration(LocalManagerDeactivationScheduling.class)
            .withBean(ManagerDeactivationReconciliation.class, () -> reconciliation)
            .withPropertyValues(ORGANIZATION + "=true", JWT + "=true", DIRECT + "=none");

    @ParameterizedTest
    @ValueSource(strings = {"", "staging", "test", "prod", "test,prod", "local,test", "local,prod", "local,test,prod"})
    void requiresAnExplicitLocalProfileWithoutTestOrProduction(String profiles) {
        servlet.withPropertyValues(FLAG + "=true", "spring.profiles.active=" + profiles, "spring.profiles.default=local")
                .run(context -> assertThat(context).doesNotHaveBean(LocalManagerDeactivationScheduling.class));
        verifyNoInteractions(reconciliation);
    }

    @Test
    void requiresServletOrganizationActivationAndOptIn() {
        var local = servlet.withPropertyValues("spring.profiles.active=local");
        local.run(context -> assertThat(context).doesNotHaveBean(LocalManagerDeactivationScheduling.class));
        var enabled = local.withPropertyValues(FLAG + "=true");
        for (String disabled : new String[]{ORGANIZATION + "=false", JWT + "=false", DIRECT + "=framework"}) {
            enabled.withPropertyValues(disabled)
                    .run(context -> assertThat(context).doesNotHaveBean(LocalManagerDeactivationScheduling.class));
        }
        new ApplicationContextRunner().withUserConfiguration(LocalManagerDeactivationScheduling.class)
                .withBean(ManagerDeactivationReconciliation.class, () -> reconciliation)
                .withPropertyValues(FLAG + "=true", "spring.profiles.active=local",
                        ORGANIZATION + "=true", JWT + "=true", DIRECT + "=none")
                .run(context -> assertThat(context).doesNotHaveBean(LocalManagerDeactivationScheduling.class));
        verifyNoInteractions(reconciliation);

        enabled.run(context -> {
            assertThat(context).hasSingleBean(LocalManagerDeactivationScheduling.class);
            context.getBean(LocalManagerDeactivationScheduling.class).tick();
        });
        verify(reconciliation).runDueBatch();
    }
}
