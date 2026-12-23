package com.apexbank.modules.auth.application.registration;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import java.util.concurrent.TimeUnit;
import com.apexbank.shared.exception.ApexBankException;
import lombok.extern.slf4j.Slf4j;
import com.apexbank.modules.auth.application.otp.RegistrationOtpOperations;
import com.apexbank.modules.auth.application.registration.context.NormalizedIdentity;
import com.apexbank.modules.auth.application.registration.context.RegistrationContext;
import com.apexbank.modules.auth.application.identity.CustomerPasswordValidator;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;

import java.time.Instant;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
@Slf4j
public class RegistrationInitiationService {

    private final RegistrationIdentityValidator identityValidator;

    private final CustomerIdentityService customerIdentityService;

    private final PasswordEncoder passwordEncoder;

    private final RegistrationOtpOperations otpOperations;

    RegistrationInitiationService(
            RegistrationIdentityValidator identityValidator,
            CustomerIdentityService customerIdentityService,
            PasswordEncoder passwordEncoder,
            RegistrationOtpOperations otpOperations
    ) {
        this.identityValidator = identityValidator;
        this.customerIdentityService = customerIdentityService;
        this.passwordEncoder = passwordEncoder;
        this.otpOperations = otpOperations;
    }

    public InitiationResponse initiate(
            RegistrationInput input,
            String trustedClientIp
    ) {
        long started = System.nanoTime();
        try {
            InitiationResponse response = initiateInternal(input, trustedClientIp);
            log.atInfo()
                    .addKeyValue("event", "REGISTRATION_INITIATION_SUCCEEDED")
                    .addKeyValue("operation", "REGISTRATION_INITIATION")
                    .addKeyValue("outcome", "VERIFICATION_REQUIRED")
                    .addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                    .log("Registration initiation completed");
            return response;
        } catch (ApexBankException failure) {
            var entry = failure.getStatus().is5xxServerError() ? log.atError() : log.atWarn();
            String code = failure.getErrorCode();
            entry.addKeyValue("event", "REGISTRATION_INITIATION_FAILED")
                    .addKeyValue("operation", "REGISTRATION_INITIATION")
                    .addKeyValue("outcome", failure.getStatus().is5xxServerError() ? "FAILED" : "REJECTED")
                    .addKeyValue("errorCode", code != null && code.matches("[A-Z][A-Z0-9_]{0,63}") ? code : "UNCLASSIFIED_ERROR")
                    .addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                    .log("Registration operation did not complete");
            throw failure;
        } catch (RuntimeException failure) {
            log.atError()
                    .addKeyValue("event", "REGISTRATION_INITIATION_FAILED")
                    .addKeyValue("operation", "REGISTRATION_INITIATION")
                    .addKeyValue("outcome", "FAILED")
                    .addKeyValue("errorCode", "REGISTRATION_INITIATION_FAILED")
                    .addKeyValue("exceptionType", failure.getClass().getName())
                    .addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                    .log("Registration operation did not complete");
            throw failure;
        }
    }

    private InitiationResponse initiateInternal(
            RegistrationInput input,
            String trustedClientIp
    ) {
        requireStandaloneExecution();

        // Admit the trusted request IP before processing
        // registration identity or accessing the database.
        otpOperations.admitInitiation(trustedClientIp);

        NormalizedIdentity identity =
                identityValidator.normalize(input);

        // All stable registration identity quotas must
        // permit the request before expensive password hashing.
        otpOperations.enforceInitiationIdentityLimits(
                identity,
                trustedClientIp
        );

        CustomerPasswordValidator.requireValid(
                input.password()
        );

        // Preliminary uniqueness only. Final uniqueness
        // enforcement belongs to registration completion.
        identityValidator.requireAvailableIdentifiers(
                identity
        );

        OtpPolicy policy = otpOperations.resolvePolicy();

        requireStandaloneExecution();

        // Password hashing must never run inside
        // the OTP persistence transaction.
        String passwordHash =
                passwordEncoder.encode(input.password());

        RegistrationContext registration =
                RegistrationContext.create(
                        identity,
                        passwordHash,
                        customerIdentityService
                );

        RegistrationOtpOperations.IssuedRegistrationChallenge issued =
                otpOperations.issueRegistration(
                        registration,
                        policy
                );

        return new InitiationResponse(
                "VERIFICATION_REQUIRED",
                issued.challengeReference(),
                issued.expiresAt(),
                issued.timing()
        );
    }

    private static void requireStandaloneExecution() {

        if (TransactionSynchronizationManager
                .isActualTransactionActive()
                || TransactionSynchronizationManager
                .isSynchronizationActive()) {

            throw new IllegalTransactionStateException(
                    "Registration initiation requires standalone execution"
            );
        }
    }

    public record InitiationResponse(
            String status,
            UUID challengeId,
            Instant expiresAt,
            OtpChallengeTiming timing
    ) {
        public InitiationResponse(String status, UUID challengeId, Instant expiresAt) {
            this(status, challengeId, expiresAt, null);
        }
    }
}
