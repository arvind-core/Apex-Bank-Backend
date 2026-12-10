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
import java.util.function.Supplier;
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
    private final RecoveryOtpIssuer recovery;

    OtpChallengeApplicationService(
            OtpChallengeVerifier verifier,
            RegistrationOtpIssuer registration,
            OtpChallengeIssuer login,
            OtpChallengeRepository challenges,
            OtpAbuseProtection abuse,
            RecoveryOtpIssuer recovery
    ) {
        this.verifier = verifier;
        this.registration = registration;
        this.login = login;
        this.challenges = challenges;
        this.abuse = abuse;
        this.recovery = recovery;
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

        return verified(verifier.verifyRegistrationWithMetadata(challengeId, code, context));
    }

    public VerificationResponse verifyEnabled(UUID challengeId, String code, String trustedClientIp,
                                              boolean registrationAllowed, boolean recoveryAllowed,
                                              Supplier<UUID> passwordOwner) {
        OtpVerificationContract.requireReference(challengeId);
        OtpVerificationContract.validateCode(code);
        try {
            return verified(verifier.verifyEnabled(challengeId, code, requestContext(trustedClientIp),
                    registrationAllowed, recoveryAllowed, passwordOwner));
        } catch (DataAccessException | TransactionException unavailable) {
            if (recoveryAllowed) {
                throw RecoveryOtpIssuer.recoveryUnavailable();
            }
            throw new ApexBankException("AUTHENTICATION_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Authentication is temporarily unavailable.");
        }
    }

    private static VerificationResponse verified(OtpChallengeVerifier.VerificationResult result) {
        // Translate failure after the verifier has committed any failed attempts.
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
        return resendEnabled(challengeId, trustedClientIp, registrationAllowed, true, false);
    }

    public ResendResponse resendWithRecovery(UUID challengeId, String trustedClientIp,
                                             boolean registrationAllowed, boolean customerLoginAllowed) {
        return resendEnabled(challengeId, trustedClientIp, registrationAllowed, customerLoginAllowed, true);
    }

    private ResendResponse resendEnabled(UUID challengeId, String trustedClientIp, boolean registrationAllowed,
                                          boolean customerLoginAllowed, boolean recoveryAllowed) {
        OtpVerificationContract.requireReference(challengeId);
        OtpRequestContext context = requestContext(trustedClientIp);
        OtpChallengeIssuer.IssuedChallenge issued;
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalTransactionStateException("OTP resend requires a standalone transaction");
        }
        try {
            abuse.admitResend(false, context);
            OtpChallenge hint = challenges.findByChallengeReference(challengeId).orElse(null);
            OtpPurpose purpose = hint == null ? null : hint.getPurpose();
            if (purpose == OtpPurpose.REGISTER_CUSTOMER && registrationAllowed) {
                issued = registration.resendAdmittedRegistration(challengeId, context);
            } else if (purpose == OtpPurpose.LOGIN && customerLoginAllowed) {
                issued = login.resendAdmittedCustomerLogin(challengeId, context);
            } else if (recoveryAllowed && RecoveryChallengeState.isRecoveryPurpose(purpose)) {
                abuse.admitRecoveryIp(context);
                var result = recovery.resendAdmittedCustomer(challengeId, context, hint);
                return new ResendResponse(result.challengeId(), "RESENT", result.expiresAt());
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

    static OtpRequestContext requestContext(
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