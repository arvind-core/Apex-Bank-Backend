package com.apexbank.modules.auth.application.otp;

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
public class OtpChallengeApplicationService {

    private final OtpChallengeVerifier verifier;
    private final RegistrationOtpIssuer issuer;

    OtpChallengeApplicationService(
            OtpChallengeVerifier verifier,
            RegistrationOtpIssuer issuer
    ) {
        this.verifier = verifier;
        this.issuer = issuer;
    }

    public VerificationResponse verify(
            UUID challengeId,
            String code,
            String trustedClientIp
    ) {
        OtpVerificationContract.requireReference(challengeId);
        OtpVerificationContract.validateCode(code);

        OtpRequestContext context =
                requestContext(trustedClientIp);

        // Registration is the only prepared verification flow.
        // The verifier resolves and revalidates the actual
        // persisted challenge purpose and registration ownership.
        var result = verifier.verifyRegistrationWithMetadata(
                challengeId,
                code,
                context
        );

        // This executes after the verifier's transaction.
        if (result.outcome()
                != OtpVerificationOutcome.VERIFIED) {

            throw OtpVerificationContract.rejected(result.outcome());
        }

        var verified = result.verifiedChallenge();

        return new VerificationResponse(
                verified.challengeReference(),
                verified.purpose().name(),
                "VERIFIED",
                verified.expiresAt()
        );
    }

    public ResendResponse resend(
            UUID challengeId,
            String trustedClientIp
    ) {
        OtpVerificationContract.requireReference(challengeId);

        OtpRequestContext context =
                requestContext(trustedClientIp);

        OtpChallengeIssuer.IssuedChallenge issued =
                issuer.resendRegistration(
                        challengeId,
                        context
                );

        return new ResendResponse(
                issued.challengeReference(),
                "RESENT",
                issued.expiresAt()
        );
    }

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

    public record VerificationResponse(
            UUID challengeId,
            String purpose,
            String status,
            Instant expiresAt
    ) {
    }

    public record ResendResponse(
            UUID challengeId,
            String status,
            Instant expiresAt
    ) {
    }
}