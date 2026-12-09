package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.shared.exception.ApexBankException;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
    private final RegistrationOtpIssuer registration;
    private final OtpChallengeIssuer login;
    private final OtpChallengeRepository challenges;
    private final OtpAbuseProtection abuse;

    OtpChallengeApplicationService(
            OtpChallengeVerifier verifier,
            RegistrationOtpIssuer registration,
            OtpChallengeIssuer login,
            OtpChallengeRepository challenges,
            OtpAbuseProtection abuse
    ) {
        this.verifier = verifier;
        this.registration = registration;
        this.login = login;
        this.challenges = challenges;
        this.abuse = abuse;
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
        return resent(registration.resendRegistration(challengeId, requestContext(trustedClientIp)));
    }

    public ResendResponse resend(
            UUID challengeId,
            String trustedClientIp,
            boolean registrationAllowed,
            boolean customerLoginAllowed
    ) {
        if (!customerLoginAllowed) {
            return resend(challengeId, trustedClientIp);
        }
        OtpVerificationContract.requireReference(challengeId);

        OtpRequestContext context =
                requestContext(trustedClientIp);

        OtpChallengeIssuer.IssuedChallenge issued;
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalTransactionStateException("OTP resend requires a standalone transaction");
        }
        try {
            abuse.admitResend(false, context);
            OtpPurpose purpose = challenges.findByChallengeReference(challengeId)
                    .map(OtpChallenge::getPurpose).orElse(null);
            if (purpose == OtpPurpose.REGISTER_CUSTOMER && registrationAllowed) {
                issued = registration.resendAdmittedRegistration(challengeId, context);
            } else if (purpose == OtpPurpose.LOGIN) {
                issued = login.resendAdmittedCustomerLogin(challengeId, context);
            } else {
                abuse.throttleInvalidResend(challengeId, context);
                throw OtpVerificationContract.rejected(OtpVerificationOutcome.INVALID_CHALLENGE);
            }
        } catch (OtpChallengeIssuer.LoginChallengeRejected rejected) {
            throw LoginOtpOperations.rejection(rejected);
        } catch (DataAccessException | TransactionException unavailable) {
            throw new ApexBankException("AUTHENTICATION_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Authentication is temporarily unavailable.");
        }

        return resent(issued);
    }

    private static ResendResponse resent(OtpChallengeIssuer.IssuedChallenge issued) {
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