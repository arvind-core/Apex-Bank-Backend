package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.apexbank.modules.auth.application.identity.VerifiedLoginState;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Instant;
import java.util.UUID;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import com.apexbank.modules.auth.domain.identity.UserRole;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** Internal login-only OTP boundary. Owner, role and destination are derived from durable state. */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "apexbank.auth.otp", name = "enabled", havingValue = "true")
public class LoginOtpOperations {
    private final OtpChallengeIssuer issuer;
    private final OtpChallengeVerifier verifier;
    private final OtpChallengeConsumer consumer;

    LoginOtpOperations(OtpChallengeIssuer issuer, OtpChallengeVerifier verifier,
                       OtpChallengeConsumer consumer) {
        this.issuer = issuer;
        this.verifier = verifier;
        this.consumer = consumer;
    }

    public Challenge issue(VerifiedLoginState state, String trustedClientIp) {
        OtpRequestContext context = requestContext(trustedClientIp);
        try {
            var issued = issuer.issueLogin(state, context);
            return new Challenge(issued.challengeReference(), issued.expiresAt(), issued.timing());
        } catch (OtpChallengeIssuer.LoginChallengeRejected rejected) {
            throw rejection(rejected);
        }
    }

    public Challenge resend(UUID reference, String trustedClientIp, boolean employee) {
        OtpRequestContext context = requestContext(trustedClientIp);
        try {
            var issued = employee ? issuer.resendEmployeeLogin(reference, context) : issuer.resendLogin(reference, context);
            return new Challenge(issued.challengeReference(), issued.expiresAt(), issued.resendTiming());
        } catch (OtpChallengeIssuer.LoginChallengeRejected rejected) {
            throw rejection(rejected);
        }
    }

    /**
     * Internal, standalone, atomic completion. The trusted action runs only for a
     * freshly verified and consumed LOGIN challenge, while both row locks are held.
     * It must perform only local/database work and must not expose the result.
     * The result is returned exclusively after the verifier transaction commits.
     */
    public <T> T complete(UUID reference, String code, String trustedClientIp,
                          boolean employee, Function<CompletionIdentity, T> authenticatedAction) {
        OtpVerificationContract.requireReference(reference);
        OtpVerificationContract.validateCode(code);
        OtpRequestContext context = requestContext(trustedClientIp);
        Objects.requireNonNull(authenticatedAction);
        // A method-local holder, never published until successful transaction return.
        AtomicReference<T> completed = new AtomicReference<>();
        OtpVerificationOutcome outcome;
        try {
            outcome = verifier.verifyLoginForCompletion(reference, code, context, employee,
                    (ownerId, role) -> {
                        consumer.consumeLogin(ownerId, reference);
                        completed.set(Objects.requireNonNull(authenticatedAction.apply(
                                new CompletionIdentity(ownerId, role))));
                    });
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw OtpVerificationContract.rejected(
                    rejected.reason() == OtpChallengeConsumer.Rejection.CHALLENGE_EXPIRED
                            ? OtpVerificationOutcome.CHALLENGE_EXPIRED
                            : OtpVerificationOutcome.INVALID_CHALLENGE);
        }
        // Failed-attempt accounting has committed before this rejection is thrown.
        if (outcome != OtpVerificationOutcome.VERIFIED) {
            throw OtpVerificationContract.rejected(outcome);
        }
        return Objects.requireNonNull(completed.get());
    }

    public record CompletionIdentity(UUID userId, UserRole role) {
        @Override public String toString() { return "CompletionIdentity[REDACTED]"; }
    }

    static ApexBankException rejection(OtpChallengeIssuer.LoginChallengeRejected rejected) {
        if ("OTP_ATTEMPTS_EXCEEDED".equals(rejected.errorCode())) {
            return new ApexBankException("OTP_ATTEMPTS_EXCEEDED", HttpStatus.CONFLICT,
                    "The permitted OTP attempts have been exceeded.");
        }
        return new ApexBankException("INVALID_CHALLENGE", HttpStatus.BAD_REQUEST,
                "The OTP challenge is invalid.");
    }

    private static OtpRequestContext requestContext(String ip) {
        try {
            return new OtpRequestContext(ip);
        } catch (IllegalArgumentException invalid) {
            throw new ApexBankException("OTP_CLIENT_IP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "OTP functionality is temporarily unavailable.");
        }
    }

    public record Challenge(UUID challengeId, Instant expiresAt, OtpChallengeTiming timing) {
        @Override public String toString() { return "LoginOtpChallenge[REDACTED]"; }
    }
}
