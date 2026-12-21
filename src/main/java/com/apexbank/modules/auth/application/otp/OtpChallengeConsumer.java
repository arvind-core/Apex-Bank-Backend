package com.apexbank.modules.auth.application.otp;

import org.springframework.transaction.support.TransactionSynchronization;
import lombok.extern.slf4j.Slf4j;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver.Destination;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.apexbank.modules.audit.application.AuditRecorder;

@Service
@Transactional(propagation = Propagation.MANDATORY)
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
class OtpChallengeConsumer {

    private final OtpChallengeRepository repository;
    private final EntityManager entityManager;
    private final Clock clock;
    private final AuditRecorder auditRecorder;
    private final UserAccountRepository accounts;
    private final AuthenticationEmailResolver emailResolver;
    private final LoginOtpPolicyResolver loginPolicyResolver;

    OtpChallengeConsumer(
            OtpChallengeRepository repository,
            EntityManager entityManager,
            Clock clock,
            AuditRecorder auditRecorder,
            UserAccountRepository accounts,
            AuthenticationEmailResolver emailResolver,
            LoginOtpPolicyResolver loginPolicyResolver
    ) {
        this.repository = repository;
        this.entityManager = entityManager;
        this.clock = clock;
        this.auditRecorder = auditRecorder;
        this.accounts = accounts;
        this.emailResolver = emailResolver;
        this.loginPolicyResolver = loginPolicyResolver;
    }

    // Login consumption

    public void consumeLogin(
            UUID ownerId,
            UUID reference
    ) {
        consume(
                ownerId,
                reference,
                OtpPurpose.LOGIN,
                null,
                null,
                ConsumptionMode.OWNED_UNBOUND
        );
    }

    // Password recovery consumption

    public void consumePasswordReset(
            UUID ownerId,
            UUID reference
    ) {
        consume(
                ownerId,
                reference,
                OtpPurpose.FORGOT_PASSWORD,
                null,
                null,
                ConsumptionMode.OWNED_UNBOUND
        );
    }

    // Protected operation consumption

    public void consumeBoundOperation(
            UUID ownerId,
            UUID reference,
            OtpPurpose expectedPurpose,
            String requestFingerprint,
            String idempotencyKey
    ) {
        requireWritableTransaction();

        if (!isBoundOperationPurpose(expectedPurpose)) {
            throw rejected(Rejection.INVALID_CHALLENGE);
        }

        consume(
                ownerId,
                reference,
                expectedPurpose,
                requestFingerprint,
                idempotencyKey,
                ConsumptionMode.OWNED_BOUND
        );
    }

    public OtpChallenge lockVerifiedRegistration(
            UUID reference
    ) {
        requireWritableTransaction();

        OtpChallenge challenge =
                lockAndRefresh(reference);

        requireConsumable(
                challenge,
                null,
                OtpPurpose.REGISTER_CUSTOMER,
                ConsumptionMode.REGISTRATION_BOUND
        );

        return challenge;
    }

    public void bindRegistrationCompletion(
            UUID reference,
            String expectedFingerprint,
            String completionKeyDigest
    ) {
        requireWritableTransaction();

        OtpChallenge challenge =
                lockAndRefresh(reference);

        Instant now = requireConsumable(
                challenge,
                null,
                OtpPurpose.REGISTER_CUSTOMER,
                ConsumptionMode.REGISTRATION_BOUND
        );

        if (expectedFingerprint == null
                || !expectedFingerprint.matches("[0-9a-f]{64}")
                || !expectedFingerprint.equals(
                challenge.getRequestFingerprint()
        )
                || completionKeyDigest == null
                || !completionKeyDigest.matches("[0-9a-f]{64}")) {

            throw rejected(Rejection.BINDING_MISMATCH);
        }

        String storedKey = challenge.getIdempotencyKey();

        if (storedKey != null
                && !storedKey.equals(completionKeyDigest)) {

            throw rejected(Rejection.BINDING_MISMATCH);
        }

        challenge.bindRegistrationCompletion(
                expectedFingerprint,
                completionKeyDigest,
                now
        );

        // The existing consumption path refreshes the entity.
        // Flush the binding before that refresh can occur.
        // This does not commit the enclosing transaction.
        repository.saveAndFlush(challenge);
    }

    // Registration consumption

    public void consumeBoundRegistration(
            UUID reference,
            String requestFingerprint,
            String idempotencyKey
    ) {
        consume(
                null,
                reference,
                OtpPurpose.REGISTER_CUSTOMER,
                requestFingerprint,
                idempotencyKey,
                ConsumptionMode.REGISTRATION_BOUND
        );
    }

    // Transactional consumption

    private void consume(
            UUID ownerId,
            UUID reference,
            OtpPurpose expectedPurpose,
            String requestFingerprint,
            String idempotencyKey,
            ConsumptionMode mode
    ) {
        requireWritableTransaction();

        if (reference == null
                || (mode != ConsumptionMode.REGISTRATION_BOUND
                && ownerId == null)) {

            throw rejected(Rejection.INVALID_CHALLENGE);
        }

        UserAccount loginOwner = null;
        Destination loginDestination = null;
        if (expectedPurpose == OtpPurpose.LOGIN) {
            loginOwner = accounts.findByIdForUpdate(ownerId)
                    .orElseThrow(() -> rejected(Rejection.INVALID_CHALLENGE));
            entityManager.refresh(loginOwner, LockModeType.PESSIMISTIC_WRITE);
            loginDestination = emailResolver.resolveDestination(loginOwner).orElse(null);
        }
        OtpChallenge challenge = lockAndRefresh(reference);
        if ((expectedPurpose == OtpPurpose.FORGOT_PASSWORD && RecoveryChallengeState.isBound(challenge))
                || (expectedPurpose == OtpPurpose.CHANGE_PASSWORD && PasswordChangeChallengeState.isVersioned(challenge))) {
            throw rejected(Rejection.INVALID_CHALLENGE);
        }
        if (expectedPurpose == OtpPurpose.LOGIN
                && !LoginChallengeState.matches(challenge, loginOwner, loginDestination)) {
            throw rejected(Rejection.INVALID_CHALLENGE);
        }

        Instant now = requireConsumable(
                challenge,
                ownerId,
                expectedPurpose,
                mode
        );

        validateBinding(
                challenge,
                requestFingerprint,
                idempotencyKey,
                mode
        );

        if (expectedPurpose == OtpPurpose.LOGIN && loginOwner.getRole() != UserRole.CUSTOMER) {
            loginPolicyResolver.resolve(loginOwner.getRole());
        }
        markConsumed(challenge, now);
    }

    Instant requireVerifiedRecovery(OtpChallenge lockedChallenge, UUID ownerId, OtpPurpose purpose) {
        requireWritableTransaction();
        Instant now = requireConsumable(lockedChallenge, ownerId, purpose, ConsumptionMode.OWNED_UNBOUND);
        validateBinding(lockedChallenge, null, null, ConsumptionMode.OWNED_UNBOUND);
        return now;
    }

    void consumeVerifiedRecovery(OtpChallenge lockedChallenge, UUID ownerId, OtpPurpose purpose) {
        markConsumed(lockedChallenge, requireVerifiedRecovery(lockedChallenge, ownerId, purpose));
    }

    Instant requireVerifiedPasswordChange(OtpChallenge lockedChallenge, UUID ownerId, OtpPurpose purpose) {
        requireWritableTransaction();
        if (purpose != OtpPurpose.CHANGE_PASSWORD && purpose != OtpPurpose.EMPLOYEE_CHANGE_PASSWORD) {
            throw rejected(Rejection.INVALID_CHALLENGE);
        }
        Instant now = requireConsumable(lockedChallenge, ownerId, purpose, ConsumptionMode.OWNED_UNBOUND);
        validateBinding(lockedChallenge, null, null, ConsumptionMode.OWNED_UNBOUND);
        return now;
    }

    void consumeVerifiedPasswordChange(OtpChallenge lockedChallenge, UUID ownerId, OtpPurpose purpose) {
        markConsumed(lockedChallenge, requireVerifiedPasswordChange(lockedChallenge, ownerId, purpose));
    }

    void consumeVerifiedProvisioning(OtpChallenge challenge, UUID adminId, OtpPurpose purpose,
                                      String fingerprint, String keyDigest) {
        requireWritableTransaction();
        if (!purpose.isProvisioningStepUp()) {
            throw rejected(Rejection.INVALID_CHALLENGE);
        }
        Instant now = requireConsumable(challenge, adminId, purpose, ConsumptionMode.OWNED_BOUND);
        validateBinding(challenge, fingerprint, keyDigest, ConsumptionMode.OWNED_BOUND);
        markConsumed(challenge, now);
    }

    void consumeVerifiedAccountAction(OtpChallenge challenge, UUID owner, OtpPurpose purpose,
                                      String fingerprint, String keyDigest) {
        authorizeCustomerAction(challenge, owner, purpose, fingerprint, keyDigest, true);
    }

    void authorizeCustomerAction(OtpChallenge challenge, UUID owner, OtpPurpose purpose,
                                 String fingerprint, String keyDigest, boolean consume) {
        requireWritableTransaction();
        if (!purpose.isCustomerBoundAction()) {
            throw rejected(Rejection.INVALID_CHALLENGE);
        }
        Instant now = requireConsumable(challenge, owner, purpose, ConsumptionMode.OWNED_BOUND);
        validateBinding(challenge, fingerprint, keyDigest, ConsumptionMode.OWNED_BOUND);
        if (consume) {
            markConsumed(challenge, now);
        }
    }

    void consumeVerifiedCurrentEmail(OtpChallenge challenge, UUID ownerId) {
        markConsumed(challenge, requireVerifiedEmail(challenge, ownerId, OtpPurpose.CUSTOMER_EMAIL_CHANGE_CURRENT));
    }

    void requireVerifiedNewEmail(OtpChallenge challenge, UUID ownerId) {
        requireVerifiedEmail(challenge, ownerId, OtpPurpose.CUSTOMER_EMAIL_CHANGE_NEW);
    }

    void consumeVerifiedNewEmail(OtpChallenge challenge, UUID ownerId) {
        markConsumed(challenge, requireVerifiedEmail(challenge, ownerId, OtpPurpose.CUSTOMER_EMAIL_CHANGE_NEW));
    }

    void consumeVerifiedTelegram(OtpChallenge challenge, UUID ownerId, OtpPurpose purpose) {
        if (!purpose.isTelegramLinkage()) {
            throw rejected(Rejection.INVALID_CHALLENGE);
        }
        markConsumed(challenge, requireVerifiedEmail(challenge, ownerId, purpose));
    }

    private Instant requireVerifiedEmail(OtpChallenge challenge, UUID ownerId, OtpPurpose purpose) {
        requireWritableTransaction();
        Instant now = requireConsumable(challenge, ownerId, purpose, ConsumptionMode.OWNED_UNBOUND);
        validateBinding(challenge, null, null, ConsumptionMode.OWNED_UNBOUND);
        return now;
    }

    private void markConsumed(OtpChallenge challenge, Instant now) {
        challenge.markConsumed(now);
        repository.saveAndFlush(challenge);

        auditRecorder.recordSystemEvent(
                "OTP_CHALLENGE_CONSUMED",
                "OTP_CHALLENGE",
                challenge.getId().toString()
        );

        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    log.atInfo()
                            .addKeyValue("event", "OTP_CHALLENGE_CONSUMED")
                            .addKeyValue("operation", "OTP_CONSUMPTION")
                            .addKeyValue("outcome", "SUCCEEDED")
                            .log("OTP state transition committed");
                }
            });
        }
    }

    private OtpChallenge lockAndRefresh(
            UUID reference
    ) {
        if (reference == null) {

            throw rejected(Rejection.INVALID_CHALLENGE);
        }

        OtpChallenge challenge = repository
                .findByChallengeReferenceForUpdate(reference)
                .orElseThrow(() ->
                        rejected(Rejection.INVALID_CHALLENGE)
                );

        // A caller-owned persistence context may already
        // contain an older representation of this challenge.
        // Reload authoritative state under the row lock.
        entityManager.refresh(
                challenge,
                LockModeType.PESSIMISTIC_WRITE
        );

        return challenge;
    }

    private Instant requireConsumable(
            OtpChallenge challenge,
            UUID ownerId,
            OtpPurpose expectedPurpose,
            ConsumptionMode mode
    ) {
        if (challenge.getPurpose() != expectedPurpose
                || challenge.isSynthetic()
                || !isAuthorized(challenge, ownerId, mode)) {

            throw rejected(Rejection.INVALID_CHALLENGE);
        }

        if (challenge.getStatus()
                == OtpChallengeStatus.CONSUMED) {

            throw rejected(Rejection.ALREADY_CONSUMED);
        }

        if (challenge.getStatus()
                != OtpChallengeStatus.VERIFIED) {

            throw rejected(Rejection.INVALID_CHALLENGE);
        }

        if (mode == ConsumptionMode.REGISTRATION_BOUND
                && challenge.getContextPayload() == null) {

            throw rejected(Rejection.INVALID_CHALLENGE);
        }

        // Evaluate expiry only after acquiring the lock
        // and refreshing the persistent state.
        Instant now = clock.instant()
                .truncatedTo(ChronoUnit.MICROS);

        if (challenge.isExpiredAt(now)) {

            throw rejected(Rejection.CHALLENGE_EXPIRED);
        }

        return now;
    }

    // Ownership validation

    private static boolean isAuthorized(
            OtpChallenge challenge,
            UUID ownerId,
            ConsumptionMode mode
    ) {
        if (mode == ConsumptionMode.REGISTRATION_BOUND) {
            return challenge.getUserAccount() == null;
        }

        return ownerId != null
                && challenge.getUserAccount() != null
                && ownerId.equals(
                challenge.getUserAccount().getId()
        );
    }

    // Request binding validation

    private static void validateBinding(
            OtpChallenge challenge,
            String requestFingerprint,
            String idempotencyKey,
            ConsumptionMode mode
    ) {
        String storedFingerprint =
                challenge.getRequestFingerprint();

        String storedKey =
                challenge.getIdempotencyKey();

        if (mode == ConsumptionMode.OWNED_UNBOUND) {
            if (storedFingerprint != null
                    || storedKey != null) {
                throw rejected(Rejection.BINDING_MISMATCH);
            }

            return;
        }

        if (!isNonBlank(storedFingerprint)
                || !isNonBlank(storedKey)
                || !isNonBlank(requestFingerprint)
                || !isNonBlank(idempotencyKey)
                || !storedFingerprint.equals(requestFingerprint)
                || !storedKey.equals(idempotencyKey)) {
            throw rejected(Rejection.BINDING_MISMATCH);
        }
    }

    private static boolean isNonBlank(String value) {
        return value != null && !value.isBlank();
    }

    // Purpose validation

    private static boolean isBoundOperationPurpose(
            OtpPurpose purpose
    ) {
        if (purpose == null) {
            return false;
        }

        return switch (purpose) {
            case UPI_TRANSFER,
                 CHANGE_PASSWORD,
                 TELEGRAM_UNLINK -> true;

            default -> false;
        };
    }

    // Transaction validation

    private static void requireWritableTransaction() {
        if (!TransactionSynchronizationManager
                .isActualTransactionActive()
                || TransactionSynchronizationManager
                .isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException(
                    "OTP consumption requires an existing writable transaction"
            );
        }
    }

    private static ConsumptionRejectedException rejected(
            Rejection reason
    ) {
        return new ConsumptionRejectedException(reason);
    }

    private enum ConsumptionMode {
        OWNED_UNBOUND,
        OWNED_BOUND,
        REGISTRATION_BOUND
    }

    enum Rejection {
        INVALID_CHALLENGE,
        CHALLENGE_EXPIRED,
        ALREADY_CONSUMED,
        BINDING_MISMATCH
    }

    static final class ConsumptionRejectedException
            extends RuntimeException {

        private final Rejection reason;

        ConsumptionRejectedException(Rejection reason) {
            super(reason.name());
            this.reason = reason;
        }

        Rejection reason() {
            return reason;
        }
    }
}
