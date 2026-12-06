package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Counter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Scope;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

@Service
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
@ConditionalOnProperty(
        prefix = "apexbank.auth.otp",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false
)
class OtpAbuseProtection {

    private final OtpRateLimiter limiter;

    OtpAbuseProtection(OtpRateLimiter limiter) {
        this.limiter = limiter;
    }

    OtpRecoveryIdentity bindRecovery(
            OtpPurpose purpose,
            String submittedIdentifier
    ) {

        String binding = OtpRecoveryIdentity.bindingIdentifier(
                purpose, submittedIdentifier);
        String quota = OtpRecoveryIdentity.canonicalIdentifier(
                purpose, submittedIdentifier);

        return new OtpRecoveryIdentity(
                limiter.recoveryIdentityDigest(binding),
                limiter.recoveryIdentityDigest("rate:" + quota)
        );
    }

    // Charge request IP before any policy or challenge database lookup.

    void admitIssue(boolean publicRecovery, OtpRequestContext context) {
        admitIp(Scope.ISSUE_IP, context);
        if (publicRecovery) {
            admitIp(Scope.PUBLIC_RECOVERY_IP, context);
        }
    }

    void admitResend(boolean publicRecovery, OtpRequestContext context) {
        admitIp(Scope.RESEND_IP, context);
        if (publicRecovery) {
            admitIp(Scope.PUBLIC_RECOVERY_IP, context);
        }
    }

    void admitVerification(OtpRequestContext context) {
        admitIp(Scope.VERIFY_IP, context);
    }

    private void admitIp(Scope scope, OtpRequestContext context) {
        limiter.enforce(List.of(new Counter(scope, clientIp(context))));
    }

    // Issuance

    void issueOwned(
            UUID ownerId,
            UUID rotationReference,
            OtpRequestContext context
    ) {

        enforceIssue(
                accountIdentity(ownerId),
                rotationReference,
                false,
                context
        );
    }

    void issueRecovery(
            OtpRecoveryIdentity identity,
            UUID rotationReference,
            OtpRequestContext context
    ) {

        enforceIssue(
                recoveryIdentity(identity),
                rotationReference,
                true,
                context
        );
    }

    private void enforceIssue(
            String identity,
            UUID rotationReference,
            boolean publicRecovery,
            OtpRequestContext context
    ) {

        clientIp(context);

        List<Counter> counters = new ArrayList<>();

        counters.add(new Counter(
                Scope.ISSUE_IDENTITY, identity));

        if (rotationReference != null) {
            admitIp(Scope.RESEND_IP, context);
            addResendCounters(counters, identity, rotationReference);
        }

        if (publicRecovery) {
            addRecoveryCounters(counters, identity);
        }

        limiter.enforce(counters);
    }

    // Explicit resend

    void resendOwned(
            UUID ownerId,
            UUID reference,
            OtpRequestContext context
    ) {

        enforceResend(
                accountIdentity(ownerId),
                reference,
                false,
                context
        );
    }

    void resendRecovery(
            OtpRecoveryIdentity identity,
            UUID reference,
            OtpRequestContext context
    ) {

        enforceResend(
                recoveryIdentity(identity),
                reference,
                true,
                context
        );
    }

    private void enforceResend(
            String identity,
            UUID reference,
            boolean publicRecovery,
            OtpRequestContext context
    ) {

        clientIp(context);

        List<Counter> counters = new ArrayList<>();

        addResendCounters(counters, identity, reference);

        if (publicRecovery) {
            addRecoveryCounters(counters, identity);
        }

        limiter.enforce(counters);
    }

    // Verification

    void verifyOwned(
            UUID ownerId,
            UUID reference,
            OtpRequestContext context
    ) {

        enforceVerification(
                accountIdentity(ownerId),
                reference,
                context
        );
    }

    void verifyRecovery(
            OtpRecoveryIdentity identity,
            UUID reference,
            OtpRequestContext context
    ) {

        enforceVerification(
                recoveryIdentity(identity),
                reference,
                context
        );
    }

    void verifyRegistration(
            String email,
            UUID reference,
            OtpRequestContext context
    ) {

        enforceVerification(
                registrationIdentity(email),
                reference,
                context
        );
    }

    private void enforceVerification(
            String identity,
            UUID reference,
            OtpRequestContext context
    ) {

        clientIp(context);
        limiter.enforce(List.of(
                new Counter(
                        Scope.VERIFY_CHALLENGE,
                        challengeIdentity(reference)),
                new Counter(
                        Scope.VERIFY_IDENTITY,
                        identity)
        ));
    }

    // Rejected requests without a recoverable identity.
    // These methods must never authorize OTP processing.

    void throttleInvalidVerification(
            UUID reference,
            OtpRequestContext context
    ) {
        clientIp(context);
        if (reference != null) {
            limiter.enforce(List.of(new Counter(
                    Scope.VERIFY_CHALLENGE, challengeIdentity(reference))));
        }
    }

    void throttleInvalidRecoveryResend(
            UUID reference,
            OtpRequestContext context
    ) {
        clientIp(context);
        if (reference != null) {
            limiter.enforce(List.of(new Counter(
                    Scope.RESEND_CHALLENGE, challengeIdentity(reference))));
        }
    }

    // Counter construction

    private static void addResendCounters(
            List<Counter> counters,
            String identity,
            UUID reference
    ) {

        counters.add(new Counter(
                Scope.RESEND_CHALLENGE,
                challengeIdentity(reference)));

        counters.add(new Counter(
                Scope.RESEND_IDENTITY,
                identity));
    }

    private static void addRecoveryCounters(
            List<Counter> counters,
            String identity
    ) {

        counters.add(new Counter(
                Scope.PUBLIC_RECOVERY_IDENTITY,
                identity));
    }

    // Canonical scope identifiers

    private static String accountIdentity(UUID ownerId) {

        return "account:" + Objects.requireNonNull(
                ownerId,
                "OTP owner is required"
        );
    }

    private static String recoveryIdentity(
            OtpRecoveryIdentity identity
    ) {

        return "recovery:" + Objects.requireNonNull(
                identity,
                "OTP recovery identity is required"
        ).rateLimitDigest();
    }

    private static String registrationIdentity(String email) {

        if (email == null
                || email.chars()
                .anyMatch(Character::isISOControl)) {

            throw invalidRegistrationIdentity();
        }

        String normalized = email.strip()
                .toLowerCase(Locale.ROOT);

        if (normalized.isBlank()
                || normalized.length() > 254) {

            throw invalidRegistrationIdentity();
        }

        return "registration:" + normalized;
    }

    private static IllegalArgumentException
    invalidRegistrationIdentity() {

        return new IllegalArgumentException(
                "Invalid OTP registration identity"
        );
    }

    private static String challengeIdentity(UUID reference) {

        return Objects.requireNonNull(
                reference,
                "OTP challenge reference is required"
        ).toString();
    }

    private static String clientIp(OtpRequestContext context) {

        return Objects.requireNonNull(
                context,
                "Trusted OTP request context is required"
        ).clientIp();
    }
}
