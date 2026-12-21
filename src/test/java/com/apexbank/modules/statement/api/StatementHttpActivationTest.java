package com.apexbank.modules.statement.api;

import com.apexbank.modules.statement.application.StatementFileAccess;
import com.apexbank.modules.statement.application.Statements;
import com.apexbank.shared.exception.GlobalExceptionHandler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class StatementHttpActivationTest {
    private final WebApplicationContextRunner web = new WebApplicationContextRunner()
            .withBean(Statements.class, () -> mock(Statements.class))
            .withBean(StatementFileAccess.class, () -> mock(StatementFileAccess.class))
            .withUserConfiguration(StatementsController.class, GlobalExceptionHandler.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true", "apexbank.account.http-enabled=true")
            .withBean(tools.jackson.databind.json.JsonMapper.class, tools.jackson.databind.json.JsonMapper::new);

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void explicitOptInRequiresJwtAndDirectAccess(String profile) {
        var active = web.withPropertyValues("spring.profiles.active=" + profile);
        active.run(context -> assertThat(context).doesNotHaveBean(StatementsController.class));
        active = active.withPropertyValues("apexbank.statement.http-enabled=true");
        active.run(context -> assertThat(context).hasSingleBean(StatementsController.class));
        active.withPropertyValues("apexbank.account.http-enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(StatementsController.class));
        active.withPropertyValues("server.forward-headers-strategy=framework")
                .run(context -> assertThat(context).doesNotHaveBean(StatementsController.class));
        active.withPropertyValues("apexbank.auth.jwt.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(StatementsController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "default"})
    void optInCannotEnableRouteOutsideLocalAndTest(String profile) {
        web.withPropertyValues("spring.profiles.active=" + profile, "apexbank.statement.http-enabled=true")
                .run(context -> assertThat(context).doesNotHaveBean(StatementsController.class));
    }
}
