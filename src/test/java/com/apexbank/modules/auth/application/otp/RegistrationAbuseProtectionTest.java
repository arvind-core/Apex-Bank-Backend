package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.registration.context.NormalizedIdentity;
import com.apexbank.modules.auth.application.registration.context.RegistrationContext;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Counter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Scope;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Address;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Profile;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.PasswordEncoderConfig;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class RegistrationAbuseProtectionTest {

    private static final String IP =
            "192.0.2.10";

    private static final OtpRequestContext REQUEST =
            new OtpRequestContext(IP);

    private static final UUID REFERENCE =
            UUID.randomUUID();

    private static final String EMAIL =
            "customer@example.com";

    private static final String PHONE =
            "9876543210";

    private static final Profile PROFILE =
            new Profile(
                    "Example Customer",
                    LocalDate.of(2000, 1, 15),
                    EMAIL,
                    PHONE,
                    new Address(
                            "Example Road",
                            null,
                            "Bengaluru",
                            "Karnataka",
                            "560001",
                            "IN"
                    ),
                    null
            );

    private final OtpRateLimiter limiter =
            mock(OtpRateLimiter.class);

    private final OtpAbuseProtection protection =
            new OtpAbuseProtection(limiter);

    @Test
    void registrationIssuanceEnforcesIpThenAllIdentityQuotas() {

        protection.admitIssue(false, REQUEST);

        protection.issueRegistration(
                identity("ExampleCustomer"),
                REQUEST
        );

        var order = inOrder(limiter);

        order.verify(limiter).enforce(
                List.of(new Counter(Scope.ISSUE_IP, IP))
        );

        order.verify(limiter).enforce(
                identityCounters(Scope.ISSUE_IDENTITY)
        );

        order.verifyNoMoreInteractions();
    }

    @Test
    void capitalizationCannotBypassLoginIdQuota() {

        protection.issueRegistration(
                identity("ExampleCustomer"),
                REQUEST
        );

        protection.issueRegistration(
                identity("EXAMPLECUSTOMER"),
                REQUEST
        );

        protection.issueRegistration(
                identity("examplecustomer"),
                REQUEST
        );

        verify(limiter, times(3)).enforce(
                identityCounters(Scope.ISSUE_IDENTITY)
        );

        verifyNoMoreInteractions(limiter);
    }

    @Test
    void differentIpAddressesUseSameStableIdentityQuotas() {

        protection.issueRegistration(
                identity("ExampleCustomer"),
                new OtpRequestContext("192.0.2.20")
        );

        protection.issueRegistration(
                identity("ExampleCustomer"),
                new OtpRequestContext("192.0.2.21")
        );

        verify(limiter, times(2)).enforce(
                identityCounters(Scope.ISSUE_IDENTITY)
        );

        verifyNoMoreInteractions(limiter);
    }

    @Test
    void registrationResendEnforcesIpChallengeAndIdentityQuotas() {

        RegistrationContext registration =
                registrationContext();

        protection.admitResend(false, REQUEST);

        protection.resendRegistration(
                registration,
                REFERENCE,
                REQUEST
        );

        var order = inOrder(limiter);

        order.verify(limiter).enforce(
                List.of(
                        new Counter(Scope.RESEND_IP, IP)
                )
        );

        order.verify(limiter).enforce(List.of(
                new Counter(
                        Scope.RESEND_CHALLENGE,
                        REFERENCE.toString()
                ),
                new Counter(
                        Scope.RESEND_IDENTITY,
                        "registration:login:examplecustomer"
                ),
                new Counter(
                        Scope.RESEND_IDENTITY,
                        "registration:email:" + EMAIL
                ),
                new Counter(
                        Scope.RESEND_IDENTITY,
                        "registration:phone:" + PHONE
                )
        ));

        order.verifyNoMoreInteractions();
    }

    @Test
    void rejectsMissingTrustedRequestContext() {

        assertThatThrownBy(() ->
                protection.issueRegistration(
                        identity("ExampleCustomer"),
                        null
                )
        ).isInstanceOf(NullPointerException.class);

        verifyNoInteractions(limiter);
    }

    @Test
    void propagatesRateLimitRejection() {

        ApexBankException rejected =
                new ApexBankException(
                        "RATE_LIMIT_EXCEEDED",
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Too many requests."
                );

        doThrow(rejected)
                .when(limiter)
                .enforce(anyList());

        assertThatThrownBy(() ->
                protection.issueRegistration(
                        identity("ExampleCustomer"),
                        REQUEST
                )
        ).isSameAs(rejected);

        verify(limiter).enforce(
                identityCounters(Scope.ISSUE_IDENTITY)
        );

        verifyNoMoreInteractions(limiter);
    }

    @Test
    void failsClosedWhenRateLimiterUnavailable() {

        ApexBankException unavailable =
                new ApexBankException(
                        "OTP_RATE_LIMIT_UNAVAILABLE",
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "OTP functionality is temporarily unavailable."
                );

        doThrow(unavailable)
                .when(limiter)
                .enforce(anyList());

        assertThatThrownBy(() ->
                protection.resendRegistration(
                        registrationContext(),
                        REFERENCE,
                        REQUEST
                )
        ).isSameAs(unavailable);
    }

    private static List<Counter> identityCounters(
            Scope scope
    ) {
        return List.of(
                new Counter(
                        scope,
                        "registration:login:examplecustomer"
                ),
                new Counter(
                        scope,
                        "registration:email:" + EMAIL
                ),
                new Counter(
                        scope,
                        "registration:phone:" + PHONE
                )
        );
    }

    private static
    NormalizedIdentity identity(
            String loginId
    ) {
        return new NormalizedIdentity(
                loginId,
                PROFILE
        );
    }

    private static RegistrationContext registrationContext() {

        CustomerIdentityService customers =
                mock(CustomerIdentityService.class);

        when(customers.normalizeProfile(PROFILE))
                .thenReturn(PROFILE);

        String passwordHash =
                new PasswordEncoderConfig()
                        .passwordEncoder()
                        .encode("test registration password");

        return RegistrationContext.create(
                identity("ExampleCustomer"),
                passwordHash,
                customers
        );
    }
}