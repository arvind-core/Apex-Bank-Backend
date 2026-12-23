package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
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
    private final CustomerEmailChangeOperations emailChange;
    private final CustomerEmailChangeCompletion emailChangeCompletion;
    private final ObjectProvider<TelegramOtp> telegram;

    OtpChallengeApplicationService(
            OtpChallengeVerifier verifier,
            RegistrationOtpIssuer registration,
            OtpChallengeIssuer login,
            OtpChallengeRepository challenges,
            OtpAbuseProtection abuse,
            RecoveryOtpIssuer recovery,
            CustomerEmailChangeOperations emailChange,
            CustomerEmailChangeCompletion emailChangeCompletion, ObjectProvider<TelegramOtp> telegram
    ) {
        this.verifier = verifier;
        this.registration = registration;
        this.login = login;
        this.challenges = challenges;
        this.abuse = abuse;
        this.recovery = recovery;
        this.emailChange = emailChange;
        this.emailChangeCompletion = emailChangeCompletion;
        this.telegram = telegram;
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

    public VerificationResponse startEmailChange(AuthenticatedIdentity actor, String proposedEmail, String trustedClientIp) {
        return emailChange.start(actor, proposedEmail, trustedClientIp);
    }

    public void completeEmailChange(AuthenticatedIdentity actor, String email, UUID challengeId, String trustedClientIp) {
        emailChangeCompletion.complete(actor, email, challengeId, trustedClientIp);
    }

    public VerificationResponse verifyWithEmailChange(UUID challengeId, String code, String trustedClientIp,
            boolean registrationAllowed, boolean recoveryAllowed, Supplier<UUID> passwordOwner,
            Supplier<AuthenticatedIdentity> emailChangeActor) {
        return verifyCustomerActions(challengeId, code, trustedClientIp, registrationAllowed, recoveryAllowed,
                passwordOwner, emailChangeActor, null);
    }

    public VerificationResponse verifyWithEmailChange(UUID challengeId, String code, String trustedClientIp,
            boolean registrationAllowed, boolean recoveryAllowed, Supplier<UUID> passwordOwner,
            Supplier<AuthenticatedIdentity> emailChangeActor, Supplier<AuthenticatedIdentity> telegramActor) {
        return verifyCustomerActions(challengeId, code, trustedClientIp, registrationAllowed, recoveryAllowed,
                passwordOwner, emailChangeActor, telegramActor);
    }

    private VerificationResponse verifyCustomerActions(UUID challengeId, String code, String trustedClientIp,
            boolean registrationAllowed, boolean recoveryAllowed, Supplier<UUID> passwordOwner,
            Supplier<AuthenticatedIdentity> emailChangeActor, Supplier<AuthenticatedIdentity> telegramActor) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        OtpVerificationContract.requireReference(challengeId);
        OtpVerificationContract.validateCode(code);
        var context = requestContext(trustedClientIp);
        try {
            abuse.admitVerification(context);
            var hint = challenges.findByChallengeReference(challengeId);
            OtpPurpose purpose = hint.map(OtpChallenge::getPurpose).orElse(null);
            if (telegramActor != null && purpose != null && purpose.isTelegramLinkage()) {
                return telegram.getObject().verifyAdmitted(telegramActor.get(), hint.orElseThrow(), code, context);
            }
            if (emailChangeActor != null && EmailChangeChallengeState.isEmailChangePurpose(purpose)) {
                return verifyEmailChange(emailChangeActor.get(), hint.orElseThrow(), code, context);
            }
            return verified(verifier.verifyAdmittedEnabled(challengeId, code, context, registrationAllowed,
                    recoveryAllowed, passwordOwner, hint));
        } catch (DataAccessException | TransactionException unavailable) {
            if (recoveryAllowed) {
                throw RecoveryOtpIssuer.recoveryUnavailable();
            }
            throw EmailChangeAccountAccess.authenticationUnavailable();
        }
    }

    private VerificationResponse verifyEmailChange(AuthenticatedIdentity actor, OtpChallenge hint, String code,
            OtpRequestContext context) {
        try {
            return emailChange.verifyAdmitted(actor, hint, code, context);
        } catch (DataAccessException | TransactionException unavailable) {
            throw EmailChangeAccountAccess.authenticationUnavailable();
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw OtpVerificationContract.rejected(rejected.reason() == OtpChallengeConsumer.Rejection.CHALLENGE_EXPIRED
                    ? OtpVerificationOutcome.CHALLENGE_EXPIRED : OtpVerificationOutcome.INVALID_CHALLENGE);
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
                verified.expiresAt(),
                verified.timing()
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
        return resendEnabled(challengeId, trustedClientIp, registrationAllowed, true, false, null, null);
    }

    public ResendResponse resendWithRecovery(UUID challengeId, String trustedClientIp,
                                             boolean registrationAllowed, boolean customerLoginAllowed) {
        return resendEnabled(challengeId, trustedClientIp, registrationAllowed, customerLoginAllowed, true, null, null);
    }

    public ResendResponse resendWithEmailChange(UUID challengeId, String trustedClientIp, boolean registrationAllowed,
            boolean customerLoginAllowed, boolean recoveryAllowed, Supplier<AuthenticatedIdentity> emailChangeActor) {
        return resendEnabled(challengeId, trustedClientIp, registrationAllowed, customerLoginAllowed,
                recoveryAllowed, emailChangeActor, null);
    }

    public ResendResponse resendWithEmailChange(UUID challengeId, String trustedClientIp, boolean registrationAllowed,
            boolean customerLoginAllowed, boolean recoveryAllowed, Supplier<AuthenticatedIdentity> emailChangeActor,
            Supplier<AuthenticatedIdentity> telegramActor) {
        return resendEnabled(challengeId, trustedClientIp, registrationAllowed, customerLoginAllowed,
                recoveryAllowed, emailChangeActor, telegramActor);
    }

    private ResendResponse resendEnabled(UUID challengeId, String trustedClientIp, boolean registrationAllowed,
            boolean customerLoginAllowed, boolean recoveryAllowed, Supplier<AuthenticatedIdentity> emailChangeActor,
            Supplier<AuthenticatedIdentity> telegramActor) {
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
                return new ResendResponse(result.challengeId(), "RESENT", result.expiresAt(), result.timing());
            } else if (telegramActor != null && purpose != null && purpose.isTelegramLinkage()) {
                issued = telegram.getObject().resendAdmitted(telegramActor.get(), hint, context);
            } else if (emailChangeActor != null && EmailChangeChallengeState.isEmailChangePurpose(purpose)) {
                issued = emailChange.resendAdmitted(emailChangeActor.get(), hint, context);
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
                issued.expiresAt(),
                issued.resendTiming()
        );
    }

    static OtpRequestContext requestContext(
            String trustedClientIp
    ) {
        return OtpRequestContext.fromTrustedIp(trustedClientIp);
    }

    public record VerificationResponse(
            UUID challengeId,
            String purpose,
            String status,
            Instant expiresAt,
            @JsonUnwrapped OtpChallengeTiming timing
    ) {
        public VerificationResponse(UUID challengeId, String purpose, String status, Instant expiresAt) {
            this(challengeId, purpose, status, expiresAt, null);
        }
    }

    public record ResendResponse(
            UUID challengeId,
            String status,
            Instant expiresAt,
            @JsonUnwrapped OtpChallengeTiming timing
    ) {
        public ResendResponse(UUID challengeId, String status, Instant expiresAt) {
            this(challengeId, status, expiresAt, null);
        }
    }
}