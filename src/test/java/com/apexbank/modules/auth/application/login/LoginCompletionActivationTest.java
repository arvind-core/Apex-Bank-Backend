package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.LoginOtpOperations;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.infrastructure.persistence.identity.ManagerReactivationStore;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class LoginCompletionActivationTest {
    private static final String PREFIX = "apexbank.auth.";
    private final WebApplicationContextRunner web = new WebApplicationContextRunner()
            .withUserConfiguration(LoginCompletionService.class);

    @ParameterizedTest
    @ValueSource(strings = {"login", "otp", "jwt"})
    void eachFeatureFlagIsMandatory(String disabled) {
        String[] properties = java.util.stream.Stream.of("login", "otp", "jwt")
                .map(name -> PREFIX + name + ".enabled=" + !name.equals(disabled))
                .toArray(String[]::new);
        web.withPropertyValues(properties).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(LoginCompletionService.class);
        });
    }

    @Test
    void defaultsAndNonWebBootstrapDoNotActivateCompletion() {
        web.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(LoginCompletionService.class);
        });
        new ApplicationContextRunner().withUserConfiguration(LoginCompletionService.class)
                .withPropertyValues(PREFIX + "login.enabled=true", PREFIX + "otp.enabled=true", PREFIX + "jwt.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(LoginCompletionService.class);
                });
    }

    @Test
    void enabledServletCompletionRequiresActualTokenBoundary() {
        var configured = web.withPropertyValues(PREFIX + "login.enabled=true", PREFIX + "otp.enabled=true",
                        PREFIX + "jwt.enabled=true")
                .withBean(LoginOtpOperations.class, () -> mock(LoginOtpOperations.class))
                .withBean(UserAccountRepository.class, () -> mock(UserAccountRepository.class))
                .withBean(ManagerReactivationStore.class, () -> mock(ManagerReactivationStore.class))
                .withBean(AuditRecorder.class, () -> mock(AuditRecorder.class))
                .withBean(Clock.class, Clock::systemUTC);
        configured.run(context -> assertThat(context).hasFailed());
        configured.withBean(TokenOperations.class, () -> mock(TokenOperations.class)).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(LoginCompletionService.class);
        });
    }
}
