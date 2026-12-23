package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.apexbank.modules.auth.application.registration.context.NormalizedIdentity;
import com.apexbank.modules.auth.application.registration.context.RegistrationContext;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.exception.ApexBankException;

import java.time.Instant;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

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
public class RegistrationOtpOperations {

    private final OtpAbuseProtection abuseProtection;

    private final OtpPolicyResolver policyResolver;

    private final RegistrationOtpIssuer issuer;

    private final OtpChallengeConsumer consumer;

    private final CustomerIdentityService customerIdentityService;

    RegistrationOtpOperations(
            OtpAbuseProtection abuseProtection,
            OtpPolicyResolver policyResolver,
            RegistrationOtpIssuer issuer,
            OtpChallengeConsumer consumer,
            CustomerIdentityService customerIdentityService
    ) {
        this.abuseProtection = abuseProtection;
        this.policyResolver = policyResolver;
        this.issuer = issuer;
        this.consumer = consumer;
        this.customerIdentityService = customerIdentityService;
    }

    // Registration initiation

    public void admitInitiation(String trustedClientIp) {

        abuseProtection.admitIssue(
                false,
                requestContext(trustedClientIp)
        );
    }

    public void enforceInitiationIdentityLimits(
            NormalizedIdentity identity,
            String trustedClientIp
    ) {

        abuseProtection.issueRegistration(
                identity,
                requestContext(trustedClientIp)
        );
    }

    public OtpPolicy resolvePolicy() {

        return policyResolver.resolve();
    }

    public IssuedRegistrationChallenge issueRegistration(
            RegistrationContext registration,
            OtpPolicy policy
    ) {

        OtpChallengeIssuer.IssuedChallenge issued =
                issuer.issueRegistration(
                        registration,
                        policy
                );

        return new IssuedRegistrationChallenge(
                issued.challengeReference(),
                issued.expiresAt(),
                issued.timing()
        );
    }

    // Registration completion

    public void admitCompletion(
            UUID reference,
            String trustedClientIp
    ) {

        abuseProtection.admitRegistrationCompletion(
                reference,
                requestContext(trustedClientIp)
        );
    }

    public RegistrationContext lockVerifiedRegistrationContext(
            UUID reference
    ) {

        OtpChallenge challenge;

        try {

            challenge = consumer.lockVerifiedRegistration(
                    reference
            );

        } catch (
                OtpChallengeConsumer.ConsumptionRejectedException
                        exception
        ) {

            throw new ConsumptionRejectedException(exception);
        }

        try {

            return RegistrationContext.requireBoundContext(
                    challenge,
                    customerIdentityService
            );

        } catch (IllegalArgumentException exception) {

            // Never expose persisted registration context
            // or password-hash validation details.
            throw invalidChallenge();
        }
    }

    public void bindRegistrationCompletion(
            UUID reference,
            String expectedFingerprint,
            String completionKeyDigest
    ) {

        try {

            consumer.bindRegistrationCompletion(
                    reference,
                    expectedFingerprint,
                    completionKeyDigest
            );

        } catch (
                OtpChallengeConsumer.ConsumptionRejectedException
                        exception
        ) {

            throw new ConsumptionRejectedException(exception);
        }
    }

    public void consumeBoundRegistration(
            UUID reference,
            String expectedFingerprint,
            String completionKeyDigest
    ) {

        try {

            consumer.consumeBoundRegistration(
                    reference,
                    expectedFingerprint,
                    completionKeyDigest
            );

        } catch (
                OtpChallengeConsumer.ConsumptionRejectedException
                        exception
        ) {

            throw new ConsumptionRejectedException(exception);
        }
    }

    // Trusted request context

    private static OtpRequestContext requestContext(
            String trustedClientIp
    ) {

        try {

            return new OtpRequestContext(trustedClientIp);

        } catch (IllegalArgumentException exception) {

            throw new ApexBankException(
                    "OTP_CLIENT_IP_UNAVAILABLE",
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "OTP functionality is temporarily unavailable."
            );
        }
    }

    private static ApexBankException invalidChallenge() {

        return new ApexBankException(
                "INVALID_CHALLENGE",
                HttpStatus.BAD_REQUEST,
                "The OTP challenge is invalid."
        );
    }

    // Safe issuance metadata

    public record IssuedRegistrationChallenge(
            UUID challengeReference,
            Instant expiresAt,
            OtpChallengeTiming timing
    ) {
    }

    // Safe boundary exception.
    // Application error mapping occurs after rollback.

    public static final class ConsumptionRejectedException
            extends RuntimeException {

        private final OtpChallengeConsumer.Rejection reason;

        private ConsumptionRejectedException(
                OtpChallengeConsumer.ConsumptionRejectedException
                        exception
        ) {
            super("Registration challenge consumption rejected");

            this.reason = exception.reason();
        }

        public ApexBankException toApplicationException() {

            return switch (reason) {

                case INVALID_CHALLENGE, BINDING_MISMATCH ->
                        invalidChallenge();

                case CHALLENGE_EXPIRED ->
                        new ApexBankException(
                                "CHALLENGE_EXPIRED",
                                HttpStatus.CONFLICT,
                                "The OTP challenge has expired."
                        );

                case ALREADY_CONSUMED ->
                        new ApexBankException(
                                "CHALLENGE_ALREADY_CONSUMED",
                                HttpStatus.CONFLICT,
                                "The OTP challenge has already been consumed."
                        );
            };
        }
    }
}