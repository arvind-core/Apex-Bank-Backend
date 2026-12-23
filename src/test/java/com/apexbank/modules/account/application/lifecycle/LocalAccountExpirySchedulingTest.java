package com.apexbank.modules.account.application.lifecycle;

import com.apexbank.modules.account.application.branchtransfer.BranchTransferExpiry;
import com.apexbank.modules.account.application.closure.AccountClosures;
import com.apexbank.modules.account.application.moneyrequest.MoneyRequests;
import com.apexbank.modules.account.application.quotation.PaymentQuotes;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LocalAccountExpirySchedulingTest {
    private final WebApplicationContextRunner context = new WebApplicationContextRunner()
            .withBean(AccountExpiry.class, () -> mock(AccountExpiry.class))
            .withBean(AccountClosures.class, () -> mock(AccountClosures.class))
            .withBean(BranchTransferExpiry.class, () -> mock(BranchTransferExpiry.class))
            .withBean(MoneyRequests.class, () -> mock(MoneyRequests.class))
            .withBean(PaymentQuotes.class, () -> mock(PaymentQuotes.class))
            .withUserConfiguration(LocalAccountExpiryScheduling.class);

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test", "local,test"})
    void neverRegistersAWorkerInProductionOrTestProfiles(String profiles) {
        context.withPropertyValues("spring.profiles.active=" + profiles, "apexbank.account.http-enabled=true")
                .run(app -> assertThat(app).doesNotHaveBean(LocalAccountExpiryScheduling.class));
    }

    @Test
    void registersTheLocalWorkerOnlyWithAccountHttpEnabled() {
        context.withPropertyValues("spring.profiles.active=local")
                .run(app -> assertThat(app).doesNotHaveBean(LocalAccountExpiryScheduling.class));
        context.withPropertyValues("spring.profiles.active=local", "apexbank.account.http-enabled=true")
                .run(app -> assertThat(app).hasSingleBean(LocalAccountExpiryScheduling.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void usesTheExistingLocalBoundaryAndDefersOnlyRequestCleanupWhenEnabled(boolean scheduledCleanup) {
        var expiry = mock(AccountExpiry.class);
        var closures = mock(AccountClosures.class);
        var branchTransfers = mock(BranchTransferExpiry.class);
        var requests = mock(MoneyRequests.class);
        var quotes = mock(PaymentQuotes.class);
        var now = Instant.EPOCH;
        when(expiry.now()).thenReturn(now);
        var environment = new MockEnvironment().withProperty("apexbank.account.http-enabled", "true")
                .withProperty("apexbank.auth.jwt.enabled", "true")
                .withProperty("apexbank.account.request-cleanup-enabled", Boolean.toString(scheduledCleanup))
                .withProperty("server.forward-headers-strategy", "framework");
        environment.setActiveProfiles("local");
        var scheduler = new LocalAccountExpiryScheduling(expiry, closures, branchTransfers, requests, quotes, environment);
        scheduler.process();
        verifyNoInteractions(expiry, closures, branchTransfers, requests, quotes);

        environment.setProperty("server.forward-headers-strategy", "none");
        scheduler.process();
        verify(expiry).expireBatch();
        if (scheduledCleanup) {
            verifyNoInteractions(closures, branchTransfers, requests, quotes);
        } else {
            verify(closures).removeExpiredBatch();
            verify(branchTransfers).removeExpiredBatch();
            verify(requests).removeExpiredBatch(MoneyRequests.MAX_EXPIRY_BATCH_SIZE);
            verify(quotes).removeExpiredBatch(now, 100);
        }
    }
}
