package com.apexbank.modules.auth.application.registration;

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
                issued.expiresAt()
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
            Instant expiresAt
    ) {
    }
}