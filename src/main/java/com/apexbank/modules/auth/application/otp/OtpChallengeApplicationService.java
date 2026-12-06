package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpCodeLength;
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
    private final OtpAbuseProtection abuseProtection;
    private final OtpPolicyResolver policyResolver;

    OtpChallengeApplicationService(
            OtpChallengeVerifier verifier,
            OtpAbuseProtection abuseProtection,
            OtpPolicyResolver policyResolver
    ) {
        this.verifier = verifier;
        this.abuseProtection = abuseProtection;
        this.policyResolver = policyResolver;
    }

    public VerificationResponse verify(
            UUID challengeId,
            String code,
            String trustedClientIp
    ) {
        requireReference(challengeId);
        validateCode(code);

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

            throw verificationRejected(result.outcome());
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
        requireReference(challengeId);

        OtpRequestContext context =
                requestContext(trustedClientIp);

        abuseProtection.admitResend(false, context);

        policyResolver.resolve();

        abuseProtection.throttleInvalidResend(
                challengeId,
                context
        );

        // No public resend workflow currently has a
        // complete authorization and issuance contract.
        // Do not dispatch to login or recovery issuance.
        throw invalidChallenge();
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

    private static void requireReference(UUID reference) {

        if (reference == null) {
            throw new ApexBankException(
                    "VALIDATION_FAILED",
                    HttpStatus.BAD_REQUEST,
                    "A valid challenge identifier is required."
            );
        }
    }

    private static void validateCode(String code) {

        if (code == null
                || !OtpCodeLength.isSupported(code.length())
                || !code.chars().allMatch(
                character ->
                        character >= '0'
                                && character <= '9'
        )) {

            throw new ApexBankException(
                    "VALIDATION_FAILED",
                    HttpStatus.BAD_REQUEST,
                    "A valid OTP code is required."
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

    private static ApexBankException verificationRejected(
            OtpVerificationOutcome outcome
    ) {

        return switch (outcome) {

            case INVALID_CHALLENGE -> invalidChallenge();

            case CHALLENGE_EXPIRED ->
                    new ApexBankException(
                            "CHALLENGE_EXPIRED",
                            HttpStatus.CONFLICT,
                            "The OTP challenge has expired."
                    );

            case INVALID_OTP ->
                    new ApexBankException(
                            "INVALID_OTP",
                            HttpStatus.BAD_REQUEST,
                            "The verification code is invalid."
                    );

            case OTP_ATTEMPTS_EXCEEDED ->
                    new ApexBankException(
                            "OTP_ATTEMPTS_EXCEEDED",
                            HttpStatus.CONFLICT,
                            "The permitted OTP attempts have been exceeded."
                    );

            case VERIFIED ->
                    throw new IllegalStateException(
                            "Unexpected successful verification outcome"
                    );
        };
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