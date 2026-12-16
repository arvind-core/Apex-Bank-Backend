package com.apexbank.modules.loan.application;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class LocalLoanApplicationExpirySchedulingTest {
    private final WebApplicationContextRunner context = new WebApplicationContextRunner()
            .withUserConfiguration(LocalLoanApplicationExpiryScheduling.class)
            .withBean(LoanApplicationExpiry.class, () -> mock(LoanApplicationExpiry.class))
            .withPropertyValues("apexbank.account.http-enabled=true");

    @ParameterizedTest
    @ValueSource(strings = {"prod", "test", "local,test", "local,prod"})
    void runsOnlyInTheLocalProfile(String profile) {
        context.withPropertyValues("spring.profiles.active=" + profile)
                .run(result -> assertThat(result).doesNotHaveBean(LocalLoanApplicationExpiryScheduling.class));
    }

    @Test
    void schedulerCallsBoundedWorkerWithLocalAccountHttpActivation() {
        var environment = new MockEnvironment().withProperty("apexbank.account.http-enabled", "true")
                .withProperty("server.forward-headers-strategy", "none");
        environment.setActiveProfiles("local");
        var expiry = mock(LoanApplicationExpiry.class);
        var scheduling = new LocalLoanApplicationExpiryScheduling(expiry, environment);
        scheduling.process();
        verifyNoInteractions(expiry);
        environment.setProperty("apexbank.auth.jwt.enabled", "true");
        scheduling.process();
        verify(expiry).removeExpiredBatch();
    }
}
