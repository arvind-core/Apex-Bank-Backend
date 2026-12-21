package com.apexbank.modules.auth.application.cleanup;

import com.apexbank.modules.auth.infrastructure.persistence.cleanup.AuthenticationCleanupScheduleStore;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.shared.scheduling.AuthenticationCleanupRequested;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class ScheduledAuthenticationCleanupProfileTest {
    @ParameterizedTest
    @CsvSource({"'',true,60000", "prod,true,60000", "local+prod,true,60000", "test+prod,true,60000",
            "local,false,60000", "test,false,60000", "local,true,14999", "test,true,0"})
    void vetoesBeforeTransactionOrPersistenceAccess(String profiles, boolean enabled, int budget) {
        var environment = new MockEnvironment().withProperty("apexbank.auth.cleanup-enabled", Boolean.toString(enabled));
        environment.setDefaultProfiles("local");
        if (!profiles.isEmpty()) {
            environment.setActiveProfiles(profiles.split("\\+"));
        }
        var configuration = mock(BankConfigurationService.class);
        var cleanup = mock(AuthenticationDataCleanup.class);
        var schedule = mock(AuthenticationCleanupScheduleStore.class);
        var jdbc = mock(JdbcClient.class);
        var transactions = mock(PlatformTransactionManager.class);
        var worker = new ScheduledAuthenticationCleanup(Clock.systemUTC(), environment, configuration, cleanup,
                schedule, jdbc, transactions);
        worker.process(new AuthenticationCleanupRequested(() -> budget));
        verifyNoInteractions(configuration, cleanup, schedule, jdbc, transactions);
    }

    @Test
    void nonWebContextNeverRegistersTheTrigger() {
        new ApplicationContextRunner().withUserConfiguration(LocalAuthenticationCleanupScheduling.class)
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("local"))
                .withPropertyValues("apexbank.auth.cleanup-enabled=true")
                .run(context -> assertThat(context).doesNotHaveBean(LocalAuthenticationCleanupScheduling.class));
    }

    @ParameterizedTest
    @CsvSource({"local,true,true", "local,false,false", "test,true,false",
            "local+test,true,false", "local+prod,true,false", "'',true,false"})
    void servletTriggerRequiresAnExplicitLocalOptIn(String profiles, boolean enabled, boolean active) {
        var cleanup = mock(ScheduledAuthenticationCleanup.class);
        new WebApplicationContextRunner().withUserConfiguration(LocalAuthenticationCleanupScheduling.class)
                .withBean(ScheduledAuthenticationCleanup.class, () -> cleanup)
                .withInitializer(context -> {
                    context.getEnvironment().setDefaultProfiles("local");
                    if (!profiles.isEmpty()) {
                        context.getEnvironment().setActiveProfiles(profiles.split("\\+"));
                    }
                })
                .withPropertyValues("apexbank.auth.cleanup-enabled=" + enabled)
                .run(context -> {
                    if (active) {
                        assertThat(context).hasSingleBean(LocalAuthenticationCleanupScheduling.class);
                        context.getBean(LocalAuthenticationCleanupScheduling.class).tick();
                        verify(cleanup).process(any(AuthenticationCleanupRequested.class));
                    } else {
                        assertThat(context).doesNotHaveBean(LocalAuthenticationCleanupScheduling.class);
                        verifyNoInteractions(cleanup);
                    }
                });
    }
}
