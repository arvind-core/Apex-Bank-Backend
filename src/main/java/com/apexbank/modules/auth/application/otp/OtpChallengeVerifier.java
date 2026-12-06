package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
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
    private final OtpActiveCache activeCache;
    private final OtpPolicyResolver policyResolver;
    private final OtpAbuseProtection abuseProtection;

    OtpChallengeVerifier(
            OtpChallengeRepository repository,
            HmacOtpCodeHasher hasher,
            Clock clock,
            PlatformTransactionManager transactionManager,
            AuditRecorder auditRecorder,
            OtpActiveCache activeCache,
            OtpPolicyResolver policyResolver,
            OtpAbuseProtection abuseProtection
    ) {
        this.repository = repository;
        this.hasher = hasher;
        this.clock = clock;
        this.auditRecorder = auditRecorder;
        this.activeCache = activeCache;
        this.policyResolver = policyResolver;
        this.abuseProtection = abuseProtection;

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
            OtpRequestContext context
    ) {
        requireStandaloneTransaction();
        abuseProtection.admitVerification(context);

        OtpPolicy policy = policyResolver.resolve();

        if (ownerId == null || reference == null) {
            abuseProtection.throttleInvalidVerification(
                    reference, context);
            return OtpVerificationOutcome.INVALID_CHALLENGE;
        }

        abuseProtection.verifyOwned(
                ownerId, reference, context);

        if (!isOwnedPurpose(expectedPurpose)) {
            return OtpVerificationOutcome.INVALID_CHALLENGE;
        }

        return verify(
                ownerId, reference, expectedPurpose,
                code, policy, VerificationFlow.OWNED,
                null, null
        ).outcome();
    }

    // Public recovery verification

    public OtpVerificationOutcome verifyPublicRecovery(
            UUID reference,
            OtpPurpose expectedPurpose,
            String code,
            OtpRequestContext context
    ) {
        requireStandaloneTransaction();
        abuseProtection.admitVerification(context);

        OtpPolicy policy = policyResolver.resolve();

        if (reference == null
                || !isRecoveryPurpose(expectedPurpose)) {
            abuseProtection.throttleInvalidVerification(
                    reference, context);
            return OtpVerificationOutcome.INVALID_CHALLENGE;
        }

        OtpRecoveryIdentity identity = repository
                .findByChallengeReference(reference)
                .filter(challenge ->
                        challenge.getPurpose() == expectedPurpose)
                .flatMap(challenge ->
                        OtpRecoveryIdentity.fromContextPayload(
                                challenge.getContextPayload()))
                .orElse(null);

        if (identity == null) {
            abuseProtection.throttleInvalidVerification(
                    reference, context);
            return OtpVerificationOutcome.INVALID_CHALLENGE;
        }

        abuseProtection.verifyRecovery(
                identity, reference, context);

        return verify(
                null, reference, expectedPurpose,
                code, policy, VerificationFlow.PUBLIC_RECOVERY,
                identity, null
        ).outcome();
    }

    // Registration verification

    public OtpVerificationOutcome verifyRegistration(
            UUID reference,
            String code,
            OtpRequestContext context
    ) {
        return verifyRegistrationWithMetadata(
                reference, code, context
        ).outcome();
    }

    VerificationResult verifyRegistrationWithMetadata(
            UUID reference,
            String code,
            OtpRequestContext context
    ) {
        requireStandaloneTransaction();

        abuseProtection.admitVerification(context);

        OtpPolicy policy = policyResolver.resolve();

        String email = reference == null
                ? null
                : repository.findByChallengeReference(reference)
                .filter(challenge ->
                        challenge.getPurpose()
                                == OtpPurpose.REGISTER_CUSTOMER)
                .filter(challenge ->
                        challenge.getUserAccount() == null)
                .filter(challenge ->
                        challenge.getContextPayload() != null)
                .map(OtpChallenge::getTargetEmail)
                .orElse(null);

        if (email == null) {
            abuseProtection.throttleInvalidVerification(
                    reference, context
            );

            return VerificationResult.keep(
                    OtpVerificationOutcome.INVALID_CHALLENGE
            );
        }

        abuseProtection.verifyRegistration(
                email, reference, context
        );

        return verify(
                null,
                reference,
                OtpPurpose.REGISTER_CUSTOMER,
                code,
                policy,
                VerificationFlow.REGISTRATION,
                null,
                email
        );
    }

    // Transactional verification

    private VerificationResult verify(
            UUID ownerId,
            UUID reference,
            OtpPurpose expectedPurpose,
            String code,
            OtpPolicy policy,
            VerificationFlow flow,
            OtpRecoveryIdentity expectedRecoveryIdentity,
            String expectedRegistrationEmail
    ) {
        if (reference == null) {
            return VerificationResult.keep(
                    OtpVerificationOutcome.INVALID_CHALLENGE
            );
        }

        // Redis access and cached cryptographic evaluation
        // occur before acquiring the PostgreSQL row lock.
        Optional<OtpActiveCache.CachedMatch> cachedMatch =
                activeCache.evaluate(reference, expectedPurpose, code);

        VerificationResult result = transaction.execute(status -> {
            OtpChallenge challenge = repository
                    .findByChallengeReferenceForUpdate(reference)
                    .orElse(null);

            if (challenge == null) {
                return VerificationResult.keep(
                        OtpVerificationOutcome.INVALID_CHALLENGE
                );
            }

            if (challenge.getPurpose() != expectedPurpose
                    || !isAuthorized(challenge, ownerId, flow)) {
                return VerificationResult.keep(
                        OtpVerificationOutcome.INVALID_CHALLENGE
                );
            }

            // The identity charged by the limiter must agree
            // with the authoritative locked challenge.
            if (flow == VerificationFlow.PUBLIC_RECOVERY
                    && !OtpRecoveryIdentity.fromContextPayload(
                            challenge.getContextPayload())
                            .filter(expectedRecoveryIdentity::equals)
                            .isPresent()) {

                return VerificationResult.keep(
                        OtpVerificationOutcome.INVALID_CHALLENGE
                );
            }

            if (flow == VerificationFlow.REGISTRATION
                    && !expectedRegistrationEmail.equals(
                            challenge.getTargetEmail())) {

                return VerificationResult.keep(
                        OtpVerificationOutcome.INVALID_CHALLENGE
                );
            }

            if (challenge.getStatus() != OtpChallengeStatus.PENDING) {
                return VerificationResult.remove(
                        OtpVerificationOutcome.INVALID_CHALLENGE
                );
            }

            // Read the clock only after acquiring the row lock.
            Instant now = clock.instant()
                    .truncatedTo(ChronoUnit.MICROS);

            if (challenge.isExpiredAt(now)) {
                return VerificationResult.remove(
                        OtpVerificationOutcome.CHALLENGE_EXPIRED
                );
            }

            if (challenge.getAttemptCount() >= policy.maxAttempts()) {
                return VerificationResult.remove(
                        OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED
                );
            }

            // Cached results are advisory until both generation
            // and verifier agree with the locked database row.
            boolean matches = cachedMatch
                    .filter(candidate -> candidate.appliesTo(challenge))
                    .map(OtpActiveCache.CachedMatch::matches)
                    .orElseGet(() -> hasher.matches(
                            challenge.getChallengeReference(),
                            challenge.getPurpose(),
                            code,
                            challenge.getCodeHash()
                    ));

            // Synthetic challenges can never verify successfully.
            if (!matches || challenge.isSynthetic()) {
                challenge.recordFailedAttempt(now);

                repository.saveAndFlush(challenge);

                auditRecorder.recordSystemEvent(
                        "OTP_VERIFICATION_FAILED",
                        "OTP_CHALLENGE",
                        challenge.getId().toString()
                );

                boolean exhausted = challenge.getAttemptCount()
                        >= policy.maxAttempts();

                return new VerificationResult(
                        OtpVerificationOutcome.INVALID_OTP,
                        exhausted,
                        null
                );
            }

            Instant consumptionDeadline = now
                    .plus(policy.consumptionDuration())
                    .truncatedTo(ChronoUnit.MICROS);

            challenge.markVerified(now, consumptionDeadline);

            repository.saveAndFlush(challenge);

            auditRecorder.recordSystemEvent(
                    "OTP_CHALLENGE_VERIFIED",
                    "OTP_CHALLENGE",
                    challenge.getId().toString()
            );

            return VerificationResult.success(challenge);
        });

        // No invalidation is performed if the transaction fails.
        if (result.invalidateCache()) {
            activeCache.invalidate(reference);
        }

        return result;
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

    record VerificationResult(
            OtpVerificationOutcome outcome,
            boolean invalidateCache,
            VerifiedChallenge verifiedChallenge
    ) {

        static VerificationResult keep(
                OtpVerificationOutcome outcome
        ) {
            return new VerificationResult(
                    outcome,
                    false,
                    null
            );
        }

        static VerificationResult remove(
                OtpVerificationOutcome outcome
        ) {
            return new VerificationResult(
                    outcome,
                    true,
                    null
            );
        }

        static VerificationResult success(
                OtpChallenge challenge
        ) {
            return new VerificationResult(
                    OtpVerificationOutcome.VERIFIED,
                    true,
                    new VerifiedChallenge(
                            challenge.getChallengeReference(),
                            challenge.getPurpose(),
                            challenge.getExpiresAt()
                    )
            );
        }
    }

    record VerifiedChallenge(
            UUID challengeReference,
            OtpPurpose purpose,
            Instant expiresAt
    ) {
    }

    private enum VerificationFlow {
        OWNED,
        PUBLIC_RECOVERY,
        REGISTRATION
    }
}
