package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Counter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Scope;
import com.apexbank.shared.exception.ApexBankException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OtpAbuseProtectionTest {

    private static final UUID OWNER =
            UUID.randomUUID();

    private static final UUID REFERENCE =
            UUID.randomUUID();

    private static final String IP =
            "192.0.2.10";

    private static final OtpRequestContext CONTEXT =
            new OtpRequestContext(IP);

    private static final OtpRecoveryIdentity RECOVERY =
            new OtpRecoveryIdentity("a".repeat(64), "b".repeat(64));

    private static final String ACCOUNT_IDENTITY =
            "account:" + OWNER;

    private static final String RECOVERY_IDENTITY =
            "recovery:" + RECOVERY.rateLimitDigest();

    private final OtpRateLimiter limiter =
            mock(OtpRateLimiter.class);

    private final OtpAbuseProtection protection =
            new OtpAbuseProtection(limiter);

    @Test
    void bindsCanonicalRecoveryIdentifier() {

        when(limiter.recoveryIdentityDigest(
                "email:customer@example.com"
        )).thenReturn(RECOVERY.digest());
        when(limiter.recoveryIdentityDigest("rate:email:customer@example.com"))
                .thenReturn(RECOVERY.rateLimitDigest());

        assertThat(protection.bindRecovery(
                OtpPurpose.FORGOT_USER_ID,
                " Customer@Example.com "
        )).isEqualTo(RECOVERY);
    }

    @Test
    void ownedIssuanceEnforcesIdentityAndIp() {
        protection.admitIssue(false, CONTEXT);

        protection.issueOwned(
                OWNER, null, CONTEXT);

        var order = org.mockito.Mockito.inOrder(limiter);
        order.verify(limiter).enforce(List.of(new Counter(Scope.ISSUE_IP, IP)));
        order.verify(limiter).enforce(List.of(
                new Counter(
                        Scope.ISSUE_IDENTITY,
                        ACCOUNT_IDENTITY)
        ));
        order.verifyNoMoreInteractions();
    }

    @Test
    void implicitOwnedRotationAlsoEnforcesResendLimits() {
        protection.admitIssue(false, CONTEXT);

        protection.issueOwned(
                OWNER, REFERENCE, CONTEXT);

        var order = org.mockito.Mockito.inOrder(limiter);
        order.verify(limiter).enforce(List.of(new Counter(Scope.ISSUE_IP, IP)));
        order.verify(limiter).enforce(List.of(new Counter(Scope.RESEND_IP, IP)));
        order.verify(limiter).enforce(List.of(
                new Counter(
                        Scope.ISSUE_IDENTITY,
                        ACCOUNT_IDENTITY),
                new Counter(
                        Scope.RESEND_CHALLENGE,
                        REFERENCE.toString()),
                new Counter(
                        Scope.RESEND_IDENTITY,
                        ACCOUNT_IDENTITY)
        ));
        order.verifyNoMoreInteractions();
    }

    @Test
    void recoveryIssuanceEnforcesAdditionalRecoveryLimits() {
        protection.admitIssue(true, CONTEXT);

        protection.issueRecovery(
                RECOVERY, null, CONTEXT);

        var order = org.mockito.Mockito.inOrder(limiter);
        order.verify(limiter).enforce(List.of(new Counter(Scope.ISSUE_IP, IP)));
        order.verify(limiter).enforce(List.of(new Counter(Scope.PUBLIC_RECOVERY_IP, IP)));
        order.verify(limiter).enforce(List.of(
                new Counter(
                        Scope.ISSUE_IDENTITY,
                        RECOVERY_IDENTITY),
                new Counter(
                        Scope.PUBLIC_RECOVERY_IDENTITY,
                        RECOVERY_IDENTITY)
        ));
        order.verifyNoMoreInteractions();
    }

    @Test
    void implicitRecoveryRotationEnforcesAllSevenCounters() {
        protection.admitIssue(true, CONTEXT);

        protection.issueRecovery(
                RECOVERY, REFERENCE, CONTEXT);

        var order = org.mockito.Mockito.inOrder(limiter);
        order.verify(limiter).enforce(List.of(new Counter(Scope.ISSUE_IP, IP)));
        order.verify(limiter).enforce(List.of(new Counter(Scope.PUBLIC_RECOVERY_IP, IP)));
        order.verify(limiter).enforce(List.of(new Counter(Scope.RESEND_IP, IP)));
        order.verify(limiter).enforce(List.of(
                new Counter(
                        Scope.ISSUE_IDENTITY,
                        RECOVERY_IDENTITY),
                new Counter(
                        Scope.RESEND_CHALLENGE,
                        REFERENCE.toString()),
                new Counter(
                        Scope.RESEND_IDENTITY,
                        RECOVERY_IDENTITY),
                new Counter(
                        Scope.PUBLIC_RECOVERY_IDENTITY,
                        RECOVERY_IDENTITY)
        ));
        order.verifyNoMoreInteractions();
    }

    @Test
    void ownedResendEnforcesAllResendScopes() {
        protection.admitResend(false, CONTEXT);

        protection.resendOwned(
                OWNER, REFERENCE, CONTEXT);

        var order = org.mockito.Mockito.inOrder(limiter);
        order.verify(limiter).enforce(List.of(new Counter(Scope.RESEND_IP, IP)));
        order.verify(limiter).enforce(List.of(
                new Counter(
                        Scope.RESEND_CHALLENGE,
                        REFERENCE.toString()),
                new Counter(
                        Scope.RESEND_IDENTITY,
                        ACCOUNT_IDENTITY)
        ));
        order.verifyNoMoreInteractions();
    }

    @Test
    void recoveryResendEnforcesResendAndRecoveryScopes() {
        protection.admitResend(true, CONTEXT);

        protection.resendRecovery(
                RECOVERY, REFERENCE, CONTEXT);

        var order = org.mockito.Mockito.inOrder(limiter);
        order.verify(limiter).enforce(List.of(new Counter(Scope.RESEND_IP, IP)));
        order.verify(limiter).enforce(List.of(new Counter(Scope.PUBLIC_RECOVERY_IP, IP)));
        order.verify(limiter).enforce(List.of(
                new Counter(
                        Scope.RESEND_CHALLENGE,
                        REFERENCE.toString()),
                new Counter(
                        Scope.RESEND_IDENTITY,
                        RECOVERY_IDENTITY),
                new Counter(
                        Scope.PUBLIC_RECOVERY_IDENTITY,
                        RECOVERY_IDENTITY)
        ));
        order.verifyNoMoreInteractions();
    }

    @Test
    void ownedVerificationEnforcesAllVerificationScopes() {
        protection.admitVerification(CONTEXT);

        protection.verifyOwned(
                OWNER, REFERENCE, CONTEXT);

        var order = org.mockito.Mockito.inOrder(limiter);
        order.verify(limiter).enforce(List.of(new Counter(Scope.VERIFY_IP, IP)));
        order.verify(limiter).enforce(List.of(
                new Counter(
                        Scope.VERIFY_CHALLENGE,
                        REFERENCE.toString()),
                new Counter(
                        Scope.VERIFY_IDENTITY,
                        ACCOUNT_IDENTITY)
        ));
        order.verifyNoMoreInteractions();
    }

    @Test
    void recoveryVerificationUsesStableDigestIdentity() {
        protection.admitVerification(CONTEXT);

        protection.verifyRecovery(
                RECOVERY, REFERENCE, CONTEXT);

        var order = org.mockito.Mockito.inOrder(limiter);
        order.verify(limiter).enforce(List.of(new Counter(Scope.VERIFY_IP, IP)));
        order.verify(limiter).enforce(List.of(
                new Counter(
                        Scope.VERIFY_CHALLENGE,
                        REFERENCE.toString()),
                new Counter(
                        Scope.VERIFY_IDENTITY,
                        RECOVERY_IDENTITY)
        ));
        order.verifyNoMoreInteractions();
    }

    @Test
    void registrationVerificationUsesNormalizedEmail() {
        protection.admitVerification(CONTEXT);

        protection.verifyRegistration(
                " Customer@Example.com ",
                REFERENCE,
                CONTEXT
        );

        var order = org.mockito.Mockito.inOrder(limiter);
        order.verify(limiter).enforce(List.of(new Counter(Scope.VERIFY_IP, IP)));
        order.verify(limiter).enforce(List.of(
                new Counter(
                        Scope.VERIFY_CHALLENGE,
                        REFERENCE.toString()),
                new Counter(
                        Scope.VERIFY_IDENTITY,
                        "registration:customer@example.com")
        ));
        order.verifyNoMoreInteractions();
    }

    @Test
    void invalidVerificationStillConsumesApplicableQuota() {
        protection.admitVerification(CONTEXT);

        protection.throttleInvalidVerification(
                REFERENCE, CONTEXT);

        var order = org.mockito.Mockito.inOrder(limiter);
        order.verify(limiter).enforce(List.of(new Counter(Scope.VERIFY_IP, IP)));
        order.verify(limiter).enforce(List.of(
                new Counter(
                        Scope.VERIFY_CHALLENGE,
                        REFERENCE.toString())
        ));
        order.verifyNoMoreInteractions();
    }

    @Test
    void invalidRecoveryResendStillConsumesApplicableQuota() {
        protection.admitResend(true, CONTEXT);

        protection.throttleInvalidRecoveryResend(
                REFERENCE, CONTEXT);

        var order = org.mockito.Mockito.inOrder(limiter);
        order.verify(limiter).enforce(List.of(new Counter(Scope.RESEND_IP, IP)));
        order.verify(limiter).enforce(List.of(new Counter(Scope.PUBLIC_RECOVERY_IP, IP)));
        order.verify(limiter).enforce(List.of(
                new Counter(
                        Scope.RESEND_CHALLENGE,
                        REFERENCE.toString())
        ));
        order.verifyNoMoreInteractions();
    }

    @Test
    void missingRequestContextCannotBypassProtection() {

        assertThatThrownBy(() ->
                protection.admitIssue(false, null))
                .isInstanceOf(
                        NullPointerException.class);

        verifyNoInteractions(limiter);
    }

    @Test
    void propagatesRateLimiterFailureWithoutFallback() {

        var unavailable = new ApexBankException(
                "OTP_RATE_LIMIT_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE,
                "OTP functionality is temporarily unavailable."
        );

        doThrow(unavailable)
                .when(limiter)
                .enforce(anyList());

        assertThatThrownBy(() ->
                protection.verifyOwned(
                        OWNER, REFERENCE, CONTEXT))
                .isSameAs(unavailable);
    }
}
