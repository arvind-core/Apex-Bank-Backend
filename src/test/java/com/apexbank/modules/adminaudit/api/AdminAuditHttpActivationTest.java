package com.apexbank.modules.adminaudit.api;

import com.apexbank.modules.adminaudit.application.AuditExports;
import com.apexbank.modules.adminaudit.application.ReadAuditLogs;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AdminAuditHttpActivationTest {
    private final WebApplicationContextRunner web = new WebApplicationContextRunner()
            .withBean(ReadAuditLogs.class, () -> mock(ReadAuditLogs.class))
            .withBean(AuditExports.class, () -> mock(AuditExports.class))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withUserConfiguration(AdminAuditController.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true",
                    "apexbank.organization.http-enabled=true");

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void requiresAnExplicitDirectLocalOrTestProfile(String profile) {
        var active = web.withPropertyValues("spring.profiles.active=" + profile);
        active.run(context -> assertThat(context).hasSingleBean(AdminAuditController.class));
        active.withPropertyValues("server.forward-headers-strategy=framework")
                .run(context -> assertThat(context).doesNotHaveBean(AdminAuditController.class));
        active.withPropertyValues("apexbank.organization.http-enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(AdminAuditController.class));
        active.withPropertyValues("apexbank.auth.jwt.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(AdminAuditController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "default"})
    void disabledOutsideDirectLocalAndTest(String profile) {
        web.withPropertyValues("spring.profiles.active=" + profile)
                .run(context -> assertThat(context).doesNotHaveBean(AdminAuditController.class));
    }
}
