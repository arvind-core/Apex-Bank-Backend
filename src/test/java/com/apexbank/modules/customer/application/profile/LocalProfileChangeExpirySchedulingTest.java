package com.apexbank.modules.customer.application.profile;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class LocalProfileChangeExpirySchedulingTest {
    @Test
    void usesTheLocalFallbackUntilScheduledCleanupIsEnabled() {
        var expiry = mock(ProfileChangeExpiry.class);
        var environment = new MockEnvironment().withProperty("apexbank.customer.profile.http-enabled", "true")
                .withProperty("apexbank.auth.jwt.enabled", "true")
                .withProperty("server.forward-headers-strategy", "none")
                .withProperty("apexbank.account.request-cleanup-enabled", "true");
        environment.setActiveProfiles("local");
        var scheduler = new LocalProfileChangeExpiryScheduling(expiry, environment);

        scheduler.process();
        verifyNoInteractions(expiry);

        environment.setProperty("apexbank.account.request-cleanup-enabled", "false");
        scheduler.process();
        verify(expiry).removeExpiredBatch();
    }
}
