package com.apexbank.modules.auth.application.registration;

import org.springframework.transaction.support.TransactionSynchronization;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import com.apexbank.modules.auth.application.otp.RegistrationOtpOperations;
import com.apexbank.modules.auth.application.registration.context.NormalizedIdentity;
import com.apexbank.modules.auth.application.registration.context.RegistrationContext;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.identity.CustomerIdentityProvisioner;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.config.registration.RegistrationCompletionProperties;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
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
@Slf4j
public class RegistrationCompletionService {

    private static final String COMPLETION_FINGERPRINT_SCHEMA =
            "REGISTRATION_COMPLETION_V1";

    private static final String REGISTERED_STATUS =
            "REGISTERED";

    private final RegistrationOtpOperations otpOperations;

    private final RegistrationIdentityValidator identityValidator;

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
            RegistrationOtpOperations otpOperations,
            RegistrationIdentityValidator identityValidator,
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

        this.otpOperations = otpOperations;
        this.identityValidator = identityValidator;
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
        long started = System.nanoTime();
        try {
            CompletionResponse response = completeInternal(verificationChallengeId, idempotencyKey, trustedClientIp);
            return response;
        } catch (ApexBankException failure) {
            var entry = failure.getStatus().is5xxServerError() ? log.atError() : log.atWarn();
            String code = failure.getErrorCode();
            entry.addKeyValue("event", "REGISTRATION_COMPLETION_FAILED")
                    .addKeyValue("operation", "REGISTRATION_COMPLETION")
                    .addKeyValue("outcome", failure.getStatus().is5xxServerError() ? "FAILED" : "REJECTED")
                    .addKeyValue("errorCode", code != null && code.matches("[A-Z][A-Z0-9_]{0,63}") ? code : "UNCLASSIFIED_ERROR")
                    .addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                    .log("Registration operation did not complete");
            throw failure;
        } catch (RuntimeException failure) {
            log.atError()
                    .addKeyValue("event", "REGISTRATION_COMPLETION_FAILED")
                    .addKeyValue("operation", "REGISTRATION_COMPLETION")
                    .addKeyValue("outcome", "FAILED")
                    .addKeyValue("errorCode", "REGISTRATION_COMPLETION_FAILED")
                    .addKeyValue("exceptionType", failure.getClass().getName())
                    .addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                    .log("Registration operation did not complete");
            throw failure;
        }
    }

    private CompletionResponse completeInternal(
            UUID verificationChallengeId,
            String idempotencyKey,
            String trustedClientIp
    ) {

        requireStandaloneExecution();

        // Protect invalid requests and committed replays
        // before acquiring a database connection.
        otpOperations.admitCompletion(
                verificationChallengeId,
                trustedClientIp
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
                RegistrationOtpOperations.ConsumptionRejectedException
                        exception
        ) {

            // TransactionTemplate has already rolled back
            // the complete operation before this mapping.
            throw exception.toApplicationException();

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
        RegistrationContext registration =
                otpOperations.lockVerifiedRegistrationContext(
                        verificationChallengeId
                );

        RegistrationCompletionProperties.InitialPreferences
                preferences =
                properties.requireInitialPreferences();

        NormalizedIdentity
                identity =
                new NormalizedIdentity(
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
        otpOperations.bindRegistrationCompletion(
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
        otpOperations.consumeBoundRegistration(
                verificationChallengeId,
                registrationFingerprint,
                completionKeyDigest
        );

        auditRecorder.recordSystemEvent(
                "CUSTOMER_REGISTRATION_COMPLETED",
                "USER_ACCOUNT",
                userAccountId.toString()
        );

        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    log.atInfo()
                            .addKeyValue("event", "CUSTOMER_REGISTRATION_COMPLETED")
                            .addKeyValue("operation", "REGISTRATION_COMPLETION")
                            .addKeyValue("outcome", "SUCCEEDED")
                            .log("Customer registration committed");
                }
            });
        }

        // The existing idempotency service persists this
        // logical result reference before transaction commit.
        return customerId;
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
