package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.identity.CustomerIdentityProvisioner;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.infrastructure.config.RegistrationCompletionProperties;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.trustscore.application.initialization.TrustScoreInitializationService;
import com.apexbank.modules.upi.application.initialization.DefaultUpiReservationService;
import com.apexbank.shared.exception.ApexBankException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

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
public class RegistrationCompletionService {

    private static final String COMPLETION_FINGERPRINT_SCHEMA =
            "REGISTRATION_COMPLETION_V1";

    private static final String REGISTERED_STATUS =
            "REGISTERED";

    private final OtpAbuseProtection abuseProtection;

    private final OtpChallengeConsumer challengeConsumer;

    private final RegistrationIdentityValidator identityValidator;

    private final CustomerIdentityService customerIdentityService;

    private final UserAccountRepository userAccountRepository;

    private final CustomerIdentityProvisioner identityProvisioner;

    private final TrustScoreInitializationService trustScoreInitializer;

    private final DefaultUpiReservationService defaultUpiReservation;

    private final IdempotencyService idempotencyService;

    private final RegistrationCompletionProperties properties;

    private final AuditRecorder auditRecorder;

    private final Clock clock;

    private final TransactionTemplate transaction;

    RegistrationCompletionService(
            OtpAbuseProtection abuseProtection,
            OtpChallengeConsumer challengeConsumer,
            RegistrationIdentityValidator identityValidator,
            CustomerIdentityService customerIdentityService,
            UserAccountRepository userAccountRepository,
            CustomerIdentityProvisioner identityProvisioner,
            TrustScoreInitializationService trustScoreInitializer,
            DefaultUpiReservationService defaultUpiReservation,
            IdempotencyService idempotencyService,
            RegistrationCompletionProperties properties,
            AuditRecorder auditRecorder,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {

        this.abuseProtection = abuseProtection;
        this.challengeConsumer = challengeConsumer;
        this.identityValidator = identityValidator;
        this.customerIdentityService = customerIdentityService;
        this.userAccountRepository = userAccountRepository;
        this.identityProvisioner = identityProvisioner;
        this.trustScoreInitializer = trustScoreInitializer;
        this.defaultUpiReservation = defaultUpiReservation;
        this.idempotencyService = idempotencyService;
        this.properties = properties;
        this.auditRecorder = auditRecorder;
        this.clock = clock;

        this.transaction =
                new TransactionTemplate(transactionManager);

        this.transaction.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRED
        );

        this.transaction.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );

        this.transaction.setReadOnly(false);
    }

    // Standalone application entry point

    public CompletionResponse complete(
            UUID verificationChallengeId,
            String idempotencyKey,
            String trustedClientIp
    ) {

        requireStandaloneExecution();

        OtpRequestContext requestContext =
                requestContext(trustedClientIp);

        // Protect invalid requests and committed replays
        // before acquiring a database connection.
        abuseProtection.admitRegistrationCompletion(
                verificationChallengeId,
                requestContext
        );

        if (verificationChallengeId == null) {

            throw new ApexBankException(
                    "VALIDATION_FAILED",
                    HttpStatus.BAD_REQUEST,
                    "A verification challenge ID is required."
            );
        }

        String completionKeyDigest =
                IdempotencyService.digestKey(
                        idempotencyKey
                );

        RequestFingerprint completionFingerprint =
                completionFingerprint(
                        verificationChallengeId
                );

        Optional<Duration> retention =
                properties.usableIdempotencyRetention();

        requireStandaloneExecution();

        try {

            IdempotencyService.Result result =
                    transaction.execute(status ->
                            executeRegistration(
                                    verificationChallengeId,
                                    idempotencyKey,
                                    completionKeyDigest,
                                    completionFingerprint,
                                    retention
                            )
                    );

            Objects.requireNonNull(
                    result,
                    "Registration transaction result is required"
            );

        } catch (
                OtpChallengeConsumer.ConsumptionRejectedException
                        exception
        ) {

            // TransactionTemplate has already rolled back
            // the complete operation before this mapping.
            throw consumptionRejected(exception);

        } catch (RuntimeException exception) {

            // Classify recognized persistence failures only
            // after the transaction has terminated.
            throw RegistrationPersistenceFailureMapper.translate(
                    exception
            );
        }

        // TransactionTemplate returns only after successful
        // completion of the standalone database transaction.
        return new CompletionResponse(REGISTERED_STATUS);
    }

    // Idempotent execution

    private IdempotencyService.Result executeRegistration(
            UUID verificationChallengeId,
            String idempotencyKey,
            String completionKeyDigest,
            RequestFingerprint completionFingerprint,
            Optional<Duration> retention
    ) {

        if (retention.isEmpty()) {

            // A committed result remains replayable using
            // its persisted expiration timestamp.
            // No processing record may be created here.
            return idempotencyService.replayRegistration(
                    verificationChallengeId,
                    idempotencyKey,
                    completionFingerprint
            ).orElseThrow(
                    RegistrationCompletionProperties::unavailable
            );
        }

        return idempotencyService.execute(
                IdempotencyService.Scope.registration(
                        verificationChallengeId
                ),
                idempotencyKey,
                completionFingerprint,
                retention.orElseThrow(),
                () -> provisionRegistration(
                        verificationChallengeId,
                        completionKeyDigest
                )
        );
    }

    // Atomic business operation for new execution only

    private UUID provisionRegistration(
            UUID verificationChallengeId,
            String completionKeyDigest
    ) {

        // Lock ordering:
        // idempotency record -> registration challenge.
        OtpChallenge challenge =
                challengeConsumer.lockVerifiedRegistration(
                        verificationChallengeId
                );

        RegistrationContext registration =
                requireRegistrationContext(challenge);

        RegistrationCompletionProperties.InitialPreferences
                preferences =
                properties.requireInitialPreferences();

        RegistrationIdentityValidator.NormalizedIdentity
                identity =
                new RegistrationIdentityValidator.NormalizedIdentity(
                        registration.loginId(),
                        registration.profile()
                );

        // This is only a preliminary availability check.
        // PostgreSQL uniqueness constraints remain final.
        identityValidator.requireAvailableIdentifiers(
                identity
        );

        String registrationFingerprint =
                registration.fingerprint(
                        verificationChallengeId
                );

        // Preserve the issued snapshot fingerprint.
        // Only the completion-key digest is established.
        challengeConsumer.bindRegistrationCompletion(
                verificationChallengeId,
                registrationFingerprint,
                completionKeyDigest
        );

        Instant now = clock.instant()
                .truncatedTo(ChronoUnit.MICROS);

        // The password was already hashed during initiation.
        // Never encode or otherwise transform it again.
        UserAccount userAccount = UserAccount.create(
                registration.loginId(),
                registration.passwordHash(),
                UserRole.CUSTOMER,
                now
        );

        UserAccount savedAccount =
                userAccountRepository.saveAndFlush(
                        userAccount
                );

        UUID userAccountId = savedAccount.getId();

        UUID customerId = identityProvisioner.provision(
                userAccountId,
                registration.profile(),
                preferences.marketingEmailEnabled(),
                preferences.nonCriticalTelegramEnabled()
        );

        trustScoreInitializer.initialize(customerId);

        defaultUpiReservation.reserve(customerId);

        // The consumer validates authoritative state and
        // the flushed binding, consumes the challenge,
        // removes its registration context and records
        // the OTP consumption audit event.
        challengeConsumer.consumeBoundRegistration(
                verificationChallengeId,
                registrationFingerprint,
                completionKeyDigest
        );

        auditRecorder.recordSystemEvent(
                "CUSTOMER_REGISTRATION_COMPLETED",
                "USER_ACCOUNT",
                userAccountId.toString()
        );

        // The existing idempotency service persists this
        // logical result reference before transaction commit.
        return customerId;
    }

    // Authoritative registration context

    private RegistrationContext requireRegistrationContext(
            OtpChallenge challenge
    ) {

        try {

            return RegistrationContext.requireBoundContext(
                    challenge,
                    customerIdentityService
            );

        } catch (IllegalArgumentException exception) {

            // Never propagate registration snapshot or
            // password-hash validation details.
            throw invalidChallenge();
        }
    }

    // Stable completion request fingerprint

    private static RequestFingerprint completionFingerprint(
            UUID verificationChallengeId
    ) {

        return RequestFingerprint.builder(
                        COMPLETION_FINGERPRINT_SCHEMA
                )
                .uuid(
                        "verificationChallengeId",
                        verificationChallengeId
                )
                .build();
    }

    // Safe challenge error mapping

    private static ApexBankException consumptionRejected(
            OtpChallengeConsumer.ConsumptionRejectedException
                    exception
    ) {

        return switch (exception.reason()) {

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

    private static ApexBankException invalidChallenge() {

        return new ApexBankException(
                "INVALID_CHALLENGE",
                HttpStatus.BAD_REQUEST,
                "The OTP challenge is invalid."
        );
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

    // Transaction boundary protection

    private static void requireStandaloneExecution() {

        if (TransactionSynchronizationManager
                .isActualTransactionActive()
                || TransactionSynchronizationManager
                .isSynchronizationActive()) {

            throw new IllegalTransactionStateException(
                    "Registration completion requires "
                            + "standalone execution"
            );
        }
    }

    // Application response

    public record CompletionResponse(
            String status
    ) {
    }
}