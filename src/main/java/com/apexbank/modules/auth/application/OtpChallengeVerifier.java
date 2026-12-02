package com.apexbank.modules.auth.application;

import com.apexbank.modules.auth.domain.OtpChallenge;
import com.apexbank.modules.auth.domain.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.OtpPolicy;
import com.apexbank.modules.auth.domain.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.HmacOtpCodeHasher;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.apexbank.modules.audit.application.AuditRecorder;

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
class OtpChallengeVerifier {

    private final OtpChallengeRepository repository;
    private final HmacOtpCodeHasher hasher;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final AuditRecorder auditRecorder;

    OtpChallengeVerifier(
            OtpChallengeRepository repository,
            HmacOtpCodeHasher hasher,
            Clock clock,
            PlatformTransactionManager transactionManager,
            AuditRecorder auditRecorder
    ) {
        this.repository = repository;
        this.hasher = hasher;
        this.clock = clock;
        this.auditRecorder = auditRecorder;

        this.transaction =
                new TransactionTemplate(transactionManager);

        this.transaction.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRED
        );

        this.transaction.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
    }

    // Owner-bound verification

    public OtpVerificationOutcome verifyOwned(
            UUID ownerId,
            UUID reference,
            OtpPurpose expectedPurpose,
            String code,
            OtpPolicy policy
    ) {
        requireStandaloneTransaction();
        requirePolicy(policy);

        if (ownerId == null
                || !isOwnedPurpose(expectedPurpose)) {
            return OtpVerificationOutcome.INVALID_CHALLENGE;
        }

        return verify(
                ownerId,
                reference,
                expectedPurpose,
                code,
                policy,
                VerificationFlow.OWNED
        );
    }

    // Public recovery verification

    public OtpVerificationOutcome verifyPublicRecovery(
            UUID reference,
            OtpPurpose expectedPurpose,
            String code,
            OtpPolicy policy
    ) {
        requireStandaloneTransaction();
        requirePolicy(policy);

        if (!isRecoveryPurpose(expectedPurpose)) {
            return OtpVerificationOutcome.INVALID_CHALLENGE;
        }

        return verify(
                null,
                reference,
                expectedPurpose,
                code,
                policy,
                VerificationFlow.PUBLIC_RECOVERY
        );
    }

    // Registration verification

    public OtpVerificationOutcome verifyRegistration(
            UUID reference,
            String code,
            OtpPolicy policy
    ) {
        requireStandaloneTransaction();
        requirePolicy(policy);

        return verify(
                null,
                reference,
                OtpPurpose.REGISTER_CUSTOMER,
                code,
                policy,
                VerificationFlow.REGISTRATION
        );
    }

    // Transactional verification

    private OtpVerificationOutcome verify(
            UUID ownerId,
            UUID reference,
            OtpPurpose expectedPurpose,
            String code,
            OtpPolicy policy,
            VerificationFlow flow
    ) {
        if (reference == null) {
            return OtpVerificationOutcome.INVALID_CHALLENGE;
        }

        return transaction.execute(status -> {
            OtpChallenge challenge = repository
                    .findByChallengeReferenceForUpdate(reference)
                    .orElse(null);

            if (challenge == null) {
                return OtpVerificationOutcome.INVALID_CHALLENGE;
            }

            if (challenge.getPurpose() != expectedPurpose
                    || !isAuthorized(challenge, ownerId, flow)) {
                return OtpVerificationOutcome.INVALID_CHALLENGE;
            }

            if (challenge.getStatus()
                    != OtpChallengeStatus.PENDING) {
                return OtpVerificationOutcome.INVALID_CHALLENGE;
            }

            // Read the clock only after acquiring the row lock.
            Instant now = clock.instant()
                    .truncatedTo(ChronoUnit.MICROS);

            if (challenge.isExpiredAt(now)) {
                return OtpVerificationOutcome.CHALLENGE_EXPIRED;
            }

            if (challenge.getAttemptCount()
                    >= policy.maxAttempts()) {
                return OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED;
            }

            boolean matches = hasher.matches(
                    challenge.getChallengeReference(),
                    challenge.getPurpose(),
                    code,
                    challenge.getCodeHash()
            );

            // Synthetic challenges can never verify successfully.
            if (!matches || challenge.isSynthetic()) {
                challenge.recordFailedAttempt(now);

                repository.saveAndFlush(challenge);

                auditRecorder.recordSystemEvent(
                        "OTP_VERIFICATION_FAILED",
                        "OTP_CHALLENGE",
                        challenge.getId().toString()
                );

                return OtpVerificationOutcome.INVALID_OTP;
            }

            Instant consumptionDeadline = now
                    .plus(policy.consumptionDuration())
                    .truncatedTo(ChronoUnit.MICROS);

            challenge.markVerified(
                    now,
                    consumptionDeadline
            );

            repository.saveAndFlush(challenge);

            auditRecorder.recordSystemEvent(
                    "OTP_CHALLENGE_VERIFIED",
                    "OTP_CHALLENGE",
                    challenge.getId().toString()
            );

            return OtpVerificationOutcome.VERIFIED;
        });
    }

    // Ownership and flow validation

    private static boolean isAuthorized(
            OtpChallenge challenge,
            UUID ownerId,
            VerificationFlow flow
    ) {
        return switch (flow) {
            case OWNED ->
                    ownerId != null
                            && challenge.getUserAccount() != null
                            && ownerId.equals(
                            challenge.getUserAccount().getId()
                    );

            case PUBLIC_RECOVERY ->
                    isRecoveryPurpose(challenge.getPurpose());

            case REGISTRATION ->
                    challenge.getPurpose()
                            == OtpPurpose.REGISTER_CUSTOMER
                            && challenge.getUserAccount() == null
                            && challenge.getContextPayload() != null;
        };
    }

    private static boolean isRecoveryPurpose(
            OtpPurpose purpose
    ) {
        return purpose == OtpPurpose.FORGOT_USER_ID
                || purpose == OtpPurpose.FORGOT_PASSWORD;
    }

    private static boolean isOwnedPurpose(
            OtpPurpose purpose
    ) {
        return purpose != null
                && purpose != OtpPurpose.REGISTER_CUSTOMER
                && !isRecoveryPurpose(purpose);
    }

    // Transaction and policy validation

    private static void requireStandaloneTransaction() {
        if (TransactionSynchronizationManager
                .isActualTransactionActive()
                || TransactionSynchronizationManager
                .isSynchronizationActive()) {
            throw new IllegalTransactionStateException(
                    "OTP verification requires a standalone transaction"
            );
        }
    }

    private static void requirePolicy(OtpPolicy policy) {
        if (policy == null) {
            throw new IllegalArgumentException(
                    "Effective OTP policy is required"
            );
        }
    }

    private enum VerificationFlow {
        OWNED,
        PUBLIC_RECOVERY,
        REGISTRATION
    }
}