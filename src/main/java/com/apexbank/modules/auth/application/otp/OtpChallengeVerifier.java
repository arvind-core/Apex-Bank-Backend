package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import java.util.concurrent.TimeUnit;
import com.apexbank.modules.auth.application.recovery.delivery.RecoveredLoginIdDelivery;
import org.springframework.transaction.support.TransactionSynchronization;
import lombok.extern.slf4j.Slf4j;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver.Destination;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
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
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import com.apexbank.shared.exception.ApexBankException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.TransactionException;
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
@Slf4j
class OtpChallengeVerifier {

    private final OtpChallengeRepository repository;
    private final HmacOtpCodeHasher hasher;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final AuditRecorder auditRecorder;
    private final OtpActiveCache activeCache;
    private final OtpPolicyResolver policyResolver;
    private final OtpAbuseProtection abuseProtection;
    private final UserAccountRepository accounts;
    private final AuthenticationEmailResolver emailResolver;
    private final LoginOtpPolicyResolver loginPolicyResolver;
    private final OtpChallengeConsumer consumer;
    private final RecoveredLoginIdDelivery recoveryDelivery;

    OtpChallengeVerifier(
            OtpChallengeRepository repository,
            HmacOtpCodeHasher hasher,
            Clock clock,
            PlatformTransactionManager transactionManager,
            AuditRecorder auditRecorder,
            OtpActiveCache activeCache,
            OtpPolicyResolver policyResolver,
            OtpAbuseProtection abuseProtection,
            UserAccountRepository accounts,
            AuthenticationEmailResolver emailResolver,
            LoginOtpPolicyResolver loginPolicyResolver,
            OtpChallengeConsumer consumer,
            RecoveredLoginIdDelivery recoveryDelivery
    ) {
        this.repository = repository;
        this.hasher = hasher;
        this.clock = clock;
        this.auditRecorder = auditRecorder;
        this.activeCache = activeCache;
        this.policyResolver = policyResolver;
        this.abuseProtection = abuseProtection;
        this.accounts = accounts;
        this.emailResolver = emailResolver;
        this.loginPolicyResolver = loginPolicyResolver;
        this.consumer = consumer;
        this.recoveryDelivery = recoveryDelivery;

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

        // Preserve policy resolution before owner/challenge quota charging.
        // LOGIN selects its policy using the authoritative account role.
        UserRole loginRole = null;
        OtpPolicy policy = expectedPurpose == OtpPurpose.LOGIN
                ? null : policyResolver.resolve();

        if (ownerId == null || reference == null) {
            abuseProtection.throttleInvalidVerification(reference, context);
            return logEarlyRejection();
        }

        if (expectedPurpose == OtpPurpose.LOGIN) {
            loginRole = accounts.findById(ownerId).map(UserAccount::getRole).orElse(null);
            if (loginRole == null) {
                abuseProtection.verifyOwned(ownerId, reference, context);
                return logEarlyRejection();
            }
            policy = loginPolicyResolver.resolve(loginRole);
        }

        abuseProtection.verifyOwned(ownerId, reference, context);
        if (!isOwnedPurpose(expectedPurpose)) return logEarlyRejection();
        return verify(ownerId, reference, expectedPurpose, code, policy,
                VerificationFlow.OWNED, null, null, loginRole).outcome();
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
            return logEarlyRejection();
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
            return logEarlyRejection();
        }

        abuseProtection.verifyRecovery(
                identity, reference, context);

        return verify(
                null, reference, expectedPurpose,
                code, policy, VerificationFlow.PUBLIC_RECOVERY,
                identity, null, null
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
        var hint = reference == null ? Optional.<OtpChallenge>empty() : repository.findByChallengeReference(reference);
        return verifyAdmittedRegistration(reference, code, context, hint, policy);
    }

    VerificationResult verifyEnabled(UUID reference, String code, OtpRequestContext context,
                                     boolean registrationAllowed, boolean recoveryAllowed,
                                     Supplier<UUID> passwordOwner) {
        requireStandaloneTransaction();
        abuseProtection.admitVerification(context);
        OtpPolicy policy = policyResolver.resolve();
        var hint = repository.findByChallengeReference(reference);
        return verifyAdmittedEnabled(reference, code, context, registrationAllowed, recoveryAllowed,
                passwordOwner, hint, policy);
    }

    VerificationResult verifyAdmittedEnabled(UUID reference, String code, OtpRequestContext context,
            boolean registrationAllowed, boolean recoveryAllowed, Supplier<UUID> passwordOwner,
            Optional<OtpChallenge> hint) {
        return verifyAdmittedEnabled(reference, code, context, registrationAllowed, recoveryAllowed,
                passwordOwner, hint, policyResolver.resolve());
    }

    private VerificationResult verifyAdmittedEnabled(UUID reference, String code, OtpRequestContext context,
            boolean registrationAllowed, boolean recoveryAllowed, Supplier<UUID> passwordOwner,
            Optional<OtpChallenge> hint, OtpPolicy policy) {
        OtpPurpose purpose = hint.map(OtpChallenge::getPurpose).orElse(null);
        if (purpose == OtpPurpose.CHANGE_PASSWORD) {
            UUID ownerId = passwordOwner.get();
            if (ownerId != null) {
                abuseProtection.verifyOwned(ownerId, reference, context);
                try {
                    return verify(ownerId, reference, OtpPurpose.CHANGE_PASSWORD, code, policy,
                            VerificationFlow.OWNED, null, null, null);
                } catch (DataAccessException | TransactionException unavailable) {
                    throw new ApexBankException("AUTHENTICATION_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                            "Authentication is temporarily unavailable.");
                }
            }
        }
        if (recoveryAllowed && RecoveryChallengeState.isRecoveryPurpose(purpose)) {
            abuseProtection.admitRecoveryIp(context);
            var challenge = hint.get();
            var identity = OtpRecoveryIdentity.fromContextPayload(challenge.getContextPayload()).orElse(null);
            if (identity != null) {
                abuseProtection.verifyRecovery(identity, reference, context);
                UUID ownerId = challenge.getUserAccount() == null ? null : challenge.getUserAccount().getId();
                return verify(ownerId, reference, challenge.getPurpose(), code, policy,
                        VerificationFlow.BOUND_RECOVERY, identity, null, null);
            }
        } else if (registrationAllowed) {
            return verifyAdmittedRegistration(reference, code, context, hint, policy);
        }
        abuseProtection.throttleInvalidVerification(reference, context);
        return VerificationResult.keep(logEarlyRejection());
    }

    private VerificationResult verifyAdmittedRegistration(UUID reference, String code, OtpRequestContext context,
                                                           Optional<OtpChallenge> hint, OtpPolicy policy) {
        String email = hint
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

            return VerificationResult.keep(logEarlyRejection());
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
                email, null
        );
    }

    /** Completion resolves the owner from durable state, not caller input. */
    OtpVerificationOutcome verifyLoginForCompletion(
            UUID reference, String code, OtpRequestContext context, boolean employee,
            BiConsumer<UUID, UserRole> completeFreshVerification
    ) {
        requireStandaloneTransaction();
        java.util.Objects.requireNonNull(completeFreshVerification);
        if (employee) {
            abuseProtection.admitEmployeeVerification(reference, context);
        } else {
            abuseProtection.admitVerification(context);
        }
        UUID ownerId = repository.findByChallengeReference(reference)
                .filter(challenge -> challenge.getPurpose() == OtpPurpose.LOGIN)
                .filter(challenge -> challenge.getUserAccount() != null)
                .map(challenge -> challenge.getUserAccount().getId()).orElse(null);
        if (ownerId == null) {
            if (!employee) abuseProtection.throttleInvalidVerification(reference, context);
            return logEarlyRejection();
        }
        // Charge the challenge and owner even for stale/malformed contexts.
        if (employee) {
            abuseProtection.verifyEmployee(ownerId);
        } else {
            abuseProtection.verifyOwned(ownerId, reference, context);
        }
        return verify(ownerId, reference, OtpPurpose.LOGIN, code, null,
                VerificationFlow.OWNED, null, null, role -> employee ? role.isEmployee() : role == UserRole.CUSTOMER,
                completeFreshVerification).outcome();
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
            String expectedRegistrationEmail,
            UserRole loginRole
    ) {
        return verify(ownerId, reference, expectedPurpose, code, policy, flow,
                expectedRecoveryIdentity, expectedRegistrationEmail, role -> loginRole == null || role == loginRole, null);
    }

    private VerificationResult verify(
            UUID ownerId, UUID reference, OtpPurpose expectedPurpose,
            String code, OtpPolicy policy, VerificationFlow flow,
            OtpRecoveryIdentity expectedRecoveryIdentity,
            String expectedRegistrationEmail, Predicate<UserRole> allowedRole,
            BiConsumer<UUID, UserRole> loginCompletion
    ) {
        if (reference == null) {
            return VerificationResult.keep(logEarlyRejection());
        }

        // Redis access and cached cryptographic evaluation
        // occur before acquiring the PostgreSQL row lock.
        long started = System.nanoTime();
        Optional<OtpActiveCache.CachedMatch> cachedMatch =
                activeCache.evaluate(reference, expectedPurpose, code);

        VerificationResult result = transaction.execute(status -> {
            UserAccount lockedOwner = null;
            String ownerEmail = null;
            Destination loginDestination = null;
            if (expectedPurpose == OtpPurpose.LOGIN || expectedPurpose == OtpPurpose.CHANGE_PASSWORD) {
                lockedOwner = accounts.findByIdForUpdate(ownerId).orElse(null);
                if (lockedOwner == null || !allowedRole.test(lockedOwner.getRole())
                        || (expectedPurpose == OtpPurpose.CHANGE_PASSWORD && lockedOwner.getRole() != UserRole.CUSTOMER)) {
                    return VerificationResult.keep(OtpVerificationOutcome.INVALID_CHALLENGE);
                }
                if (expectedPurpose == OtpPurpose.LOGIN) {
                    loginDestination = emailResolver.resolveDestination(lockedOwner).orElse(null);
                } else {
                    ownerEmail = emailResolver.resolve(lockedOwner).orElse(null);
                }
            }
            UserAccount recoveryOwner = null;
            String recoveryEmail = null;
            if (flow == VerificationFlow.BOUND_RECOVERY) {
                repository.acquireRecoveryIdentityLock(expectedRecoveryIdentity.lockKey());
                if (ownerId != null) {
                    recoveryOwner = accounts.findByIdForUpdate(ownerId).orElse(null);
                    if (recoveryOwner != null && recoveryOwner.getRole() == UserRole.CUSTOMER) {
                        recoveryEmail = emailResolver.resolve(recoveryOwner).orElse(null);
                    }
                }
            }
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

            if (expectedPurpose == OtpPurpose.LOGIN
                    && !LoginChallengeState.matches(challenge, lockedOwner, loginDestination)) {
                return VerificationResult.remove(OtpVerificationOutcome.INVALID_CHALLENGE);
            }

            if (expectedPurpose == OtpPurpose.CHANGE_PASSWORD
                    && !PasswordChangeChallengeState.matches(challenge, lockedOwner, ownerEmail)) {
                return VerificationResult.keep(OtpVerificationOutcome.INVALID_CHALLENGE);
            }

            // The identity charged by the limiter must agree
            // with the authoritative locked challenge.
            if (flow == VerificationFlow.PUBLIC_RECOVERY
                    && (RecoveryChallengeState.isBound(challenge)
                    || OtpRecoveryIdentity.fromContextPayload(challenge.getContextPayload())
                            .filter(expectedRecoveryIdentity::equals).isEmpty())) {

                return VerificationResult.keep(
                        OtpVerificationOutcome.INVALID_CHALLENGE
                );
            }

            boolean currentRecovery = false;
            if (flow == VerificationFlow.BOUND_RECOVERY) {
                if (OtpRecoveryIdentity.fromContextPayload(challenge.getContextPayload())
                        .filter(expectedRecoveryIdentity::equals).isEmpty()
                        || (!challenge.isSynthetic() && !RecoveryChallengeState.isBound(challenge))
                        || challenge.getIdempotencyKey() != null || challenge.getRequestFingerprint() != null) {
                    return VerificationResult.keep(OtpVerificationOutcome.INVALID_CHALLENGE);
                }
                currentRecovery = !challenge.isSynthetic()
                        && RecoveryChallengeState.matches(challenge, recoveryOwner, recoveryEmail, abuseProtection);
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

            if (loginCompletion != null && (challenge.getRequestFingerprint() != null
                    || challenge.getIdempotencyKey() != null)) {
                return VerificationResult.keep(OtpVerificationOutcome.INVALID_CHALLENGE);
            }

            // For completion, select current policy only from the locked owner.
            OtpPolicy effectivePolicy = loginCompletion == null ? policy
                    : loginPolicyResolver.resolve(lockedOwner.getRole());

            VerificationResult verification = verifyLockedPending(challenge, code, effectivePolicy, cachedMatch,
                    flow != VerificationFlow.BOUND_RECOVERY || currentRecovery, started);
            if (verification.outcome() != OtpVerificationOutcome.VERIFIED) {
                return verification;
            }

            // Only a fresh PENDING -> VERIFIED transition reaches this callback.
            // It consumes the challenge and performs login work in THIS transaction.
            // An exception rolls back verification, consumption, login and audit.
            if (loginCompletion != null) {
                loginCompletion.accept(ownerId, lockedOwner.getRole());
            }
            if (flow == VerificationFlow.BOUND_RECOVERY && expectedPurpose == OtpPurpose.FORGOT_USER_ID) {
                consumer.consumeVerifiedRecovery(challenge, ownerId, OtpPurpose.FORGOT_USER_ID);
                recoveryDelivery.enqueue(challenge.getId(), recoveryOwner.getId(), recoveryOwner.getAuthRevision(),
                        challenge.getVerifiedAt(), challenge.getExpiresAt());
                auditRecorder.recordSystemEvent("RECOVERED_LOGIN_ID_EMAIL_REQUESTED", "OTP_CHALLENGE",
                        challenge.getId().toString());
            }
            return VerificationResult.success(challenge);
        });

        afterVerification(result, reference, started);
        return result;
    }

    /** Evaluates a PENDING row whose owner, purpose and workflow binding are already locked and validated. */
    VerificationResult verifyLockedPending(OtpChallenge challenge, String code, OtpPolicy policy,
            Optional<OtpActiveCache.CachedMatch> cachedMatch, boolean eligibleToVerify, long started) {
        // Read the clock only after acquiring the row lock.
        Instant now = clock.instant()
                .truncatedTo(ChronoUnit.MICROS);
        return verifyLockedPendingAt(challenge, code, policy, cachedMatch, eligibleToVerify, started, now);
    }

    VerificationResult verifyLockedPendingAt(OtpChallenge challenge, String code, OtpPolicy policy,
            Optional<OtpActiveCache.CachedMatch> cachedMatch, boolean eligibleToVerify, long started, Instant now) {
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
                .orElseGet(() -> {
                    log.atDebug()
                            .addKeyValue("event", "OTP_VERIFIER_FALLBACK")
                            .addKeyValue("operation", "OTP_VERIFICATION")
                            .addKeyValue("outcome", "FALLBACK")
                            .log("Using authoritative database verifier");
                    return hasher.matches(
                            challenge.getChallengeReference(),
                            challenge.getPurpose(),
                            code,
                            challenge.getCodeHash()
                    );
                });

        // Synthetic challenges can never verify successfully.
        if (!matches || challenge.isSynthetic() || !eligibleToVerify) {
            challenge.recordFailedAttempt(now);

            repository.saveAndFlush(challenge);

            auditRecorder.recordSystemEvent(
                    "OTP_VERIFICATION_FAILED",
                    "OTP_CHALLENGE",
                    challenge.getId().toString()
            );

            if (TransactionSynchronizationManager.isActualTransactionActive()
                    && TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        logOutcome(OtpVerificationOutcome.INVALID_OTP, started);
                    }
                });
            }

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

        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    logOutcome(OtpVerificationOutcome.VERIFIED, started);
                }
            });
        }

        return VerificationResult.success(challenge);
    }

    void afterVerification(VerificationResult result, UUID reference, long started) {
        if (result.outcome() != OtpVerificationOutcome.VERIFIED
                && result.outcome() != OtpVerificationOutcome.INVALID_OTP) {
            logOutcome(result.outcome(), started);
        }

        // No invalidation is performed if the transaction fails.
        if (result.invalidateCache()) {
            activeCache.invalidate(reference);
        }
    }

    private static OtpVerificationOutcome logEarlyRejection() {
        logOutcome(OtpVerificationOutcome.INVALID_CHALLENGE, -1);
        return OtpVerificationOutcome.INVALID_CHALLENGE;
    }

    private static void logOutcome(OtpVerificationOutcome outcome, long started) {
        boolean verified = outcome == OtpVerificationOutcome.VERIFIED;
        var entry = (verified ? log.atInfo() : log.atWarn())
                .addKeyValue("event", verified ? "OTP_CHALLENGE_VERIFIED" : "OTP_VERIFICATION_REJECTED")
                .addKeyValue("operation", "OTP_VERIFICATION")
                .addKeyValue("outcome", verified ? "SUCCEEDED" : "REJECTED");
        if (!verified) {
            entry.addKeyValue("errorCode", outcome.name());
        }
        if (started != -1) {
            entry.addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
        entry.log("OTP verification evaluated");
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

            case BOUND_RECOVERY -> ownerId == null
                    ? challenge.isSynthetic() && challenge.getUserAccount() == null
                    : !challenge.isSynthetic() && challenge.getUserAccount() != null
                            && ownerId.equals(challenge.getUserAccount().getId());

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
                && !isRecoveryPurpose(purpose)
                && !purpose.isProvisioningStepUp()
                && !purpose.isCustomerBoundAction()
                && purpose != OtpPurpose.EMPLOYEE_CHANGE_PASSWORD
                && purpose != OtpPurpose.CUSTOMER_EMAIL_CHANGE_CURRENT
                && purpose != OtpPurpose.CUSTOMER_EMAIL_CHANGE_NEW;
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
                            challenge.getExpiresAt(),
                            challenge.getVerifiedAt()
                    )
            );
        }
    }

    record VerifiedChallenge(
            UUID challengeReference,
            OtpPurpose purpose,
            Instant expiresAt,
            Instant verifiedAt
    ) {
        OtpChallengeTiming timing() {
            return OtpChallengeTiming.verified(verifiedAt, expiresAt);
        }
    }

    private enum VerificationFlow {
        OWNED,
        PUBLIC_RECOVERY,
        BOUND_RECOVERY,
        REGISTRATION
    }
}
