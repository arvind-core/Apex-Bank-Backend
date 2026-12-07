package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Counter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Scope;
import com.apexbank.shared.exception.ApexBankException;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RegistrationCompletionAbuseProtectionTest {

    private static final String IP = "192.0.2.10";

    private static final UUID REFERENCE =
            UUID.randomUUID();

    private static final OtpRequestContext REQUEST =
            new OtpRequestContext(IP);

    private final OtpRateLimiter limiter =
            mock(OtpRateLimiter.class);

    private final OtpAbuseProtection protection =
            new OtpAbuseProtection(limiter);

    @Test
    void chargesIpBeforeChallengeQuota() {

        protection.admitRegistrationCompletion(
                REFERENCE,
                REQUEST
        );

        var order = inOrder(limiter);

        order.verify(limiter).enforce(
                List.of(ipCounter(IP))
        );

        order.verify(limiter).enforce(
                List.of(challengeCounter(REFERENCE))
        );

        order.verifyNoMoreInteractions();
    }

    @Test
    void nullReferenceStillConsumesIpQuota() {

        protection.admitRegistrationCompletion(
                null,
                REQUEST
        );

        verify(limiter).enforce(
                List.of(ipCounter(IP))
        );

        verifyNoMoreInteractions(limiter);
    }

    @Test
    void challengeQuotaRemainsStableAcrossDifferentIps() {

        protection.admitRegistrationCompletion(
                REFERENCE,
                new OtpRequestContext("192.0.2.20")
        );

        protection.admitRegistrationCompletion(
                REFERENCE,
                new OtpRequestContext("192.0.2.21")
        );

        verify(limiter).enforce(
                List.of(ipCounter("192.0.2.20"))
        );

        verify(limiter).enforce(
                List.of(ipCounter("192.0.2.21"))
        );

        verify(limiter, times(2)).enforce(
                List.of(challengeCounter(REFERENCE))
        );

        verifyNoMoreInteractions(limiter);
    }

    @Test
    void repeatedRequestsConsumeBothQuotas() {

        protection.admitRegistrationCompletion(
                REFERENCE,
                REQUEST
        );

        protection.admitRegistrationCompletion(
                REFERENCE,
                REQUEST
        );

        verify(limiter, times(2)).enforce(
                List.of(ipCounter(IP))
        );

        verify(limiter, times(2)).enforce(
                List.of(challengeCounter(REFERENCE))
        );
    }

    @Test
    void completionAndVerificationUseSeparateIdentifiers() {

        protection.admitVerification(REQUEST);

        protection.admitRegistrationCompletion(
                REFERENCE,
                REQUEST
        );

        verify(limiter).enforce(
                List.of(new Counter(Scope.VERIFY_IP, IP))
        );

        verify(limiter).enforce(
                List.of(ipCounter(IP))
        );

        verify(limiter).enforce(
                List.of(challengeCounter(REFERENCE))
        );
    }

    @Test
    void ipRejectionPreventsChallengeAdmission() {

        ApexBankException rejection = new ApexBankException(
                "RATE_LIMIT_EXCEEDED",
                HttpStatus.TOO_MANY_REQUESTS,
                "Too many requests."
        );

        doThrow(rejection)
                .when(limiter)
                .enforce(List.of(ipCounter(IP)));

        assertThatThrownBy(() ->
                protection.admitRegistrationCompletion(
                        REFERENCE,
                        REQUEST
                )
        ).isSameAs(rejection);

        verify(limiter).enforce(
                List.of(ipCounter(IP))
        );

        verifyNoMoreInteractions(limiter);
    }

    @Test
    void challengeRejectionOccursAfterIpAdmission() {

        ApexBankException rejection = new ApexBankException(
                "RATE_LIMIT_EXCEEDED",
                HttpStatus.TOO_MANY_REQUESTS,
                "Too many requests."
        );

        doThrow(rejection)
                .when(limiter)
                .enforce(
                        List.of(challengeCounter(REFERENCE))
                );

        assertThatThrownBy(() ->
                protection.admitRegistrationCompletion(
                        REFERENCE,
                        REQUEST
                )
        ).isSameAs(rejection);

        var order = inOrder(limiter);

        order.verify(limiter).enforce(
                List.of(ipCounter(IP))
        );

        order.verify(limiter).enforce(
                List.of(challengeCounter(REFERENCE))
        );

        order.verifyNoMoreInteractions();
    }

    @Test
    void failsClosedWhenDistributedLimiterIsUnavailable() {

        ApexBankException unavailable = new ApexBankException(
                "OTP_RATE_LIMIT_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE,
                "OTP functionality is temporarily unavailable."
        );

        doThrow(unavailable)
                .when(limiter)
                .enforce(anyList());

        assertThatThrownBy(() ->
                protection.admitRegistrationCompletion(
                        REFERENCE,
                        REQUEST
                )
        ).isSameAs(unavailable);

        verify(limiter).enforce(
                List.of(ipCounter(IP))
        );

        verifyNoMoreInteractions(limiter);
    }

    @Test
    void missingTrustedContextIsRejectedBeforeRedisAccess() {

        assertThatThrownBy(() ->
                protection.admitRegistrationCompletion(
                        REFERENCE,
                        null
                )
        ).isInstanceOf(NullPointerException.class);

        verifyNoInteractions(limiter);
    }

    private static Counter ipCounter(String ip) {

        return new Counter(
                Scope.VERIFY_IP,
                "registration-completion:" + ip
        );
    }

    private static Counter challengeCounter(UUID reference) {

        return new Counter(
                Scope.VERIFY_CHALLENGE,
                "registration-completion:" + reference
        );
    }
}