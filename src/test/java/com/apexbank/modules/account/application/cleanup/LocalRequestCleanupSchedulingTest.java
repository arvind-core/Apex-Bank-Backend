package com.apexbank.modules.account.application.cleanup;

import com.apexbank.shared.scheduling.RequestCleanupRequested;
import java.time.Clock;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(OutputCaptureExtension.class)
class LocalRequestCleanupSchedulingTest {
    private static final String OPT_IN = "apexbank.account.request-cleanup-enabled";
    private final ScheduledRequestCleanup cleanup = mock(ScheduledRequestCleanup.class);
    private final WebApplicationContextRunner web = new WebApplicationContextRunner()
            .withBean(ScheduledRequestCleanup.class, () -> cleanup)
            .withUserConfiguration(LocalRequestCleanupScheduling.class);

    @ParameterizedTest
    @ValueSource(strings = {"", "test", "prod", "local,prod", "local,test", "local,test,prod"})
    void noAutomaticTickOutsideExplicitLocalServletMode(String profiles) {
        web.withPropertyValues(OPT_IN + "=true", "spring.profiles.active=" + profiles, "spring.profiles.default=local")
                .run(context -> assertThat(context).doesNotHaveBean(LocalRequestCleanupScheduling.class));
    }

    @Test
    void webWorkerRequiresOptInAndNonWebHasNoAutomaticWorker() {
        web.withPropertyValues("spring.profiles.active=local")
                .run(context -> assertThat(context).doesNotHaveBean(LocalRequestCleanupScheduling.class));
        new ApplicationContextRunner().withBean(ScheduledRequestCleanup.class, () -> cleanup)
                .withUserConfiguration(LocalRequestCleanupScheduling.class)
                .withPropertyValues(OPT_IN + "=true", "spring.profiles.active=local")
                .run(context -> assertThat(context).doesNotHaveBean(LocalRequestCleanupScheduling.class));
        verifyNoInteractions(cleanup);
    }

    @Test
    void localServletWorkerNeedsNoRoutesAndRetriesAfterSanitizedFailure(CapturedOutput output) {
        doAnswer(call -> {
            IntSupplier budget = call.getArgument(0);
            assertThat(budget.getAsInt()).isBetween(20_000, 55_000);
            throw new TransientDataAccessResourceException("private fixture database details");
        }).doAnswer(call -> java.util.Optional.empty()).when(cleanup).runDueBatch(any());
        web.withPropertyValues(OPT_IN + "=true", "spring.profiles.active=local",
                        "apexbank.account.http-enabled=false", "apexbank.customer.profile.http-enabled=false")
                .run(context -> {
                    var scheduler = context.getBean(LocalRequestCleanupScheduling.class);
                    scheduler.tick();
                    scheduler.tick();
                });
        verify(cleanup, org.mockito.Mockito.times(2)).runDueBatch(any());
        assertThat(output).contains("Scheduled request cleanup failed. The batch remains eligible for retry.")
                .doesNotContain("private fixture database details");
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test", "local,prod", "test,prod", "local,test,prod", ""})
    void disabledOrVetoedEventDoesNotAcquireAWorkerConnection(String profiles) {
        var environment = new MockEnvironment().withProperty(OPT_IN, Boolean.toString(profiles.contains("prod")));
        if (!profiles.isEmpty()) {
            environment.setActiveProfiles(profiles.split(","));
        }
        environment.setDefaultProfiles("local");
        var transactions = mock(PlatformTransactionManager.class);
        var jdbc = mock(JdbcClient.class);
        var worker = new ScheduledRequestCleanup(Clock.systemUTC(), null, environment, null, null, null,
                null, null, null, null, jdbc, transactions);
        worker.process(new RequestCleanupRequested(() -> { throw new AssertionError("Inactive worker read the budget"); }));
        verifyNoInteractions(transactions, jdbc);
    }
}
