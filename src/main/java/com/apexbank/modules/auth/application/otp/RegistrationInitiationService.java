package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.identity.CustomerPasswordValidator;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.exception.ApexBankException;

import java.time.Instant;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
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

    private final OtpAbuseProtection abuseProtection;

    private final OtpPolicyResolver policyResolver;

    private final OtpChallengeIssuer issuer;

    RegistrationInitiationService(
            RegistrationIdentityValidator identityValidator,
            CustomerIdentityService customerIdentityService,
            PasswordEncoder passwordEncoder,
            OtpAbuseProtection abuseProtection,
            OtpPolicyResolver policyResolver,
            OtpChallengeIssuer issuer
    ) {
        this.identityValidator = identityValidator;
        this.customerIdentityService = customerIdentityService;
        this.passwordEncoder = passwordEncoder;
        this.abuseProtection = abuseProtection;
        this.policyResolver = policyResolver;
        this.issuer = issuer;
    }

    public InitiationResponse initiate(
            RegistrationInput input,
            String trustedClientIp
    ) {
        requireStandaloneExecution();

        OtpRequestContext requestContext =
                requestContext(trustedClientIp);

        // Admit the trusted request IP before processing
        // registration identity or accessing the database.
        abuseProtection.admitIssue(
                false,
                requestContext
        );

        RegistrationIdentityValidator.NormalizedIdentity identity =
                identityValidator.normalize(input);

        // All stable registration identity quotas must
        // permit the request before expensive password hashing.
        abuseProtection.issueRegistration(
                identity,
                requestContext
        );

        CustomerPasswordValidator.requireValid(
                input.password()
        );

        // Preliminary uniqueness only. Final uniqueness
        // enforcement belongs to registration completion.
        identityValidator.requireAvailableIdentifiers(
                identity
        );

        OtpPolicy policy = policyResolver.resolve();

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

        OtpChallengeIssuer.IssuedChallenge issued =
                issuer.issueRegistration(
                        registration,
                        policy
                );

        return new InitiationResponse(
                "VERIFICATION_REQUIRED",
                issued.challengeReference(),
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