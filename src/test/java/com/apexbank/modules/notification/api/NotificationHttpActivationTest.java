package com.apexbank.modules.notification.api;

import com.apexbank.modules.notification.application.NotificationInbox;
import com.apexbank.shared.exception.GlobalExceptionHandler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class NotificationHttpActivationTest {
    private final WebApplicationContextRunner web = new WebApplicationContextRunner()
            .withBean(NotificationInbox.class, () -> mock(NotificationInbox.class))
            .withUserConfiguration(NotificationsController.class, GlobalExceptionHandler.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true");

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void explicitOptInRequiresJwtAndDirectAccess(String profile) {
        var active = web.withPropertyValues("spring.profiles.active=" + profile);
        active.run(context -> assertThat(context).doesNotHaveBean(NotificationsController.class));
        active = active.withPropertyValues("apexbank.notification.http-enabled=true");
        active.run(context -> assertThat(context).hasSingleBean(NotificationsController.class));
        active.withPropertyValues("server.forward-headers-strategy=framework")
                .run(context -> assertThat(context).doesNotHaveBean(NotificationsController.class));
        active.withPropertyValues("apexbank.auth.jwt.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(NotificationsController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "default"})
    void optInCannotEnableRouteOutsideLocalAndTest(String profile) {
        web.withPropertyValues("spring.profiles.active=" + profile, "apexbank.notification.http-enabled=true")
                .run(context -> assertThat(context).doesNotHaveBean(NotificationsController.class));
    }
}
