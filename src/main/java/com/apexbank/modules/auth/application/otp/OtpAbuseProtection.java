package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.registration.context.NormalizedIdentity;
import com.apexbank.modules.auth.application.registration.context.RegistrationContext;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Counter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Scope;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Profile;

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

    private static final String REGISTRATION_COMPLETION_PREFIX =
            "registration-completion:";

    private final OtpRateLimiter limiter;

    OtpAbuseProtection(OtpRateLimiter limiter) {
        this.limiter = limiter;
    }

    void admitCardRevealInitiation(UUID customer, UUID newChallengeReference) {
        limiter.enforceCardRevealInitiation(customer, newChallengeReference);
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

    void admitEmployeeSubmission(UUID actorId, OtpRequestContext context) {
        limiter.enforceEmployee(List.of(
                new Counter(Scope.PROTECTED_SUBMISSION_IP, clientIp(context)),
                new Counter(Scope.PROTECTED_SUBMISSION_IDENTITY, accountIdentity(actorId))));
    }

    void admitEmployeeIssue(OtpRequestContext context) {
        limiter.enforceEmployee(List.of(new Counter(Scope.ISSUE_IP, clientIp(context))));
    }

    void issueEmployee(UUID ownerId, UUID rotationReference, OtpRequestContext context) {
        var counters = new ArrayList<Counter>();
        String identity = accountIdentity(ownerId);
        counters.add(new Counter(Scope.ISSUE_IDENTITY, identity));
        if (rotationReference != null) {
            counters.add(new Counter(Scope.RESEND_IP, clientIp(context)));
            addResendCounters(counters, identity, rotationReference);
        }
        limiter.enforceEmployee(counters);
    }

    void admitEmployeeVerification(UUID reference, OtpRequestContext context) {
        limiter.enforceEmployee(List.of(
                new Counter(Scope.VERIFY_IP, clientIp(context)),
                new Counter(Scope.VERIFY_CHALLENGE, challengeIdentity(reference))));
    }

    void verifyEmployee(UUID ownerId) {
        limiter.enforceEmployee(List.of(new Counter(Scope.VERIFY_IDENTITY, accountIdentity(ownerId))));
    }

    void admitEmployeeResend(UUID reference, OtpRequestContext context) {
        limiter.enforceEmployee(List.of(
                new Counter(Scope.RESEND_IP, clientIp(context)),
                new Counter(Scope.RESEND_CHALLENGE, challengeIdentity(reference))));
    }

    void resendEmployee(UUID ownerId) {
        limiter.enforceEmployee(List.of(new Counter(Scope.RESEND_IDENTITY, accountIdentity(ownerId))));
    }

    void admitEmployeeRecoveryIssue(OtpRecoveryIdentity identity, OtpRequestContext context) {
        limiter.enforce(List.of(new Counter(Scope.PUBLIC_RECOVERY_IP, clientIp(context)),
                new Counter(Scope.PUBLIC_RECOVERY_IDENTITY, recoveryIdentity(identity))));
        limiter.enforceEmployee(List.of(new Counter(Scope.ISSUE_IP, clientIp(context)),
                new Counter(Scope.ISSUE_IDENTITY, recoveryIdentity(identity))));
    }

    void admitEmployeeRecoveryResend(UUID reference, OtpRequestContext context) {
        admitRecoveryIp(context);
        admitEmployeeResend(reference, context);
    }

    void admitEmployeeRecoveryVerification(UUID reference, OtpRequestContext context) {
        admitRecoveryIp(context);
        admitEmployeeVerification(reference, context);
    }

    void admitEmployeeRecoveryReset(UUID reference, OtpRequestContext context) {
        admitPasswordReset(reference, context);
        limiter.enforceEmployee(List.of(new Counter(Scope.PROTECTED_SUBMISSION_IP, clientIp(context))));
    }

    void employeeRecoveryIdentity(Scope scope, OtpRecoveryIdentity identity, UUID ownerId) {
        String submittedIdentity = recoveryIdentity(identity);
        limiter.enforce(List.of(new Counter(Scope.PUBLIC_RECOVERY_IDENTITY, submittedIdentity)));
        var counters = new ArrayList<>(List.of(new Counter(scope, submittedIdentity)));
        if (ownerId != null) {
            counters.add(new Counter(scope, accountIdentity(ownerId)));
        }
        limiter.enforceEmployee(counters);
    }

    void admitRecoveryIp(OtpRequestContext context) {
        admitIp(Scope.PUBLIC_RECOVERY_IP, context);
    }

    void admitPasswordReset(UUID reference, OtpRequestContext context) {
        // Completion has its own budget, including unknown and already-used references.
        limiter.enforce(List.of(
                new Counter(Scope.PUBLIC_RECOVERY_IP, "reset:" + clientIp(context)),
                new Counter(Scope.VERIFY_CHALLENGE, "reset:" + challengeIdentity(reference))
        ));
    }

    void admitPasswordChange(UUID ownerId, UUID reference, OtpRequestContext context) {
        String prefix = "password-change:";
        List<Counter> counters = new ArrayList<>(List.of(
                new Counter(Scope.VERIFY_IP, prefix + clientIp(context)),
                new Counter(Scope.VERIFY_IDENTITY, prefix + accountIdentity(ownerId))));
        if (reference != null) {
            counters.add(new Counter(Scope.VERIFY_CHALLENGE, prefix + challengeIdentity(reference)));
        }
        limiter.enforce(counters);
    }

    void admitEmailChangeCompletion(UUID ownerId, UUID reference, OtpRequestContext context) {
        admitIdentityChangeCompletion("email-change-completion:", ownerId, reference, context);
    }

    void admitPhoneChangeCompletion(UUID ownerId, UUID reference, OtpRequestContext context) {
        admitIdentityChangeCompletion("phone-change-completion:", ownerId, reference, context);
    }

    void admitTelegramCompletion(UUID ownerId, UUID reference, OtpRequestContext context) {
        admitIdentityChangeCompletion("telegram-completion:", ownerId, reference, context);
    }

    private void admitIdentityChangeCompletion(String prefix, UUID ownerId, UUID reference, OtpRequestContext context) {
        limiter.enforce(List.of(
                new Counter(Scope.VERIFY_IP, prefix + clientIp(context)),
                new Counter(Scope.VERIFY_IDENTITY, prefix + accountIdentity(ownerId)),
                new Counter(Scope.VERIFY_CHALLENGE, prefix + challengeIdentity(reference))
        ));
    }

    void admitVerification(OtpRequestContext context) {
        admitIp(Scope.VERIFY_IP, context);
    }

    void admitRegistrationCompletion(
            UUID reference,
            OtpRequestContext context
    ) {

        String trustedIp = clientIp(context);

        // Charge every completion request by trusted IP,
        // including invalid references and successful replays.
        limiter.enforce(List.of(
                new Counter(
                        Scope.VERIFY_IP,
                        REGISTRATION_COMPLETION_PREFIX + trustedIp
                )
        ));

        if (reference != null) {

            // All completion attempts against the same challenge
            // share a quota regardless of IP or idempotency key.
            limiter.enforce(List.of(
                    new Counter(
                            Scope.VERIFY_CHALLENGE,
                            REGISTRATION_COMPLETION_PREFIX
                                    + challengeIdentity(reference)
                    )
            ));
        }
    }

    private void admitIp(Scope scope, OtpRequestContext context) {
        limiter.enforce(List.of(new Counter(scope, clientIp(context))));
    }

    // Issuance

    void issueRegistration(
            NormalizedIdentity identity,
            OtpRequestContext context
    ) {

        clientIp(context);

        Objects.requireNonNull(
                identity,
                "Registration identity is required"
        );

        limiter.enforce(
                registrationCounters(
                        Scope.ISSUE_IDENTITY,
                        identity.loginId(),
                        identity.profile()
                )
        );
    }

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

    void resendRegistration(
            RegistrationContext registration,
            UUID reference,
            OtpRequestContext context
    ) {

        clientIp(context);

        Objects.requireNonNull(
                registration,
                "Registration context is required"
        );

        List<Counter> counters = new ArrayList<>();

        counters.add(new Counter(
                Scope.RESEND_CHALLENGE,
                challengeIdentity(reference)
        ));

        counters.addAll(
                registrationCounters(
                        Scope.RESEND_IDENTITY,
                        registration.loginId(),
                        registration.profile()
                )
        );

        limiter.enforce(counters);
    }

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

    void throttleInvalidResend(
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

    private static List<Counter> registrationCounters(
            Scope scope,
            String loginId,
            Profile profile
    ) {

        Objects.requireNonNull(
                loginId,
                "Registration login ID is required"
        );

        Objects.requireNonNull(
                profile,
                "Registration profile is required"
        );

        String email = Objects.requireNonNull(
                profile.email(),
                "Registration email is required"
        );

        String phoneNumber = Objects.requireNonNull(
                profile.phoneNumber(),
                "Registration mobile number is required"
        );

        return List.of(
                new Counter(
                        scope,
                        "registration:login:"
                                + loginId.toLowerCase(Locale.ROOT)
                ),
                new Counter(
                        scope,
                        "registration:email:"
                                + email
                ),
                new Counter(
                        scope,
                        "registration:phone:"
                                + phoneNumber
                )
        );
    }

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
