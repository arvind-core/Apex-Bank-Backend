package com.apexbank.modules.auth.application.otp;

import org.springframework.transaction.support.TransactionSynchronization;
import lombok.extern.slf4j.Slf4j;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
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
@Slf4j
class OtpChallengeIssuer {

    private static final List<OtpChallengeStatus> ACTIVE_STATES =
            List.of(
                    OtpChallengeStatus.PENDING,
                    OtpChallengeStatus.VERIFIED
            );

    private final OtpChallengeRepository repository;
    private final UserAccountRepository userAccountRepository;
    private final SecureRandomOtpGenerator generator;
    private final HmacOtpCodeHasher hasher;
    private final Clock clock;
    private final Validator validator;
    private final TransactionTemplate transaction;
    private final AuditRecorder auditRecorder;
    private final OtpIssuanceDelivery issuanceDelivery;
    private final OtpChallengeRotator rotator;
    private final OtpPolicyResolver policyResolver;
    private final OtpAbuseProtection abuseProtection;

    OtpChallengeIssuer(
            OtpChallengeRepository repository,
            UserAccountRepository userAccountRepository,
            SecureRandomOtpGenerator generator,
            HmacOtpCodeHasher hasher,
            Clock clock,
            Validator validator,
            PlatformTransactionManager transactionManager,
            AuditRecorder auditRecorder,
            OtpIssuanceDelivery issuanceDelivery,
            OtpChallengeRotator rotator,
            OtpPolicyResolver policyResolver,
            OtpAbuseProtection abuseProtection
    ) {
        this.repository = repository;
        this.userAccountRepository = userAccountRepository;
        this.generator = generator;
        this.hasher = hasher;
        this.clock = clock;
        this.validator = validator;
        this.auditRecorder = auditRecorder;

        this.transaction =
                new TransactionTemplate(transactionManager);

        this.transaction.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRED
        );

        this.transaction.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
        this.issuanceDelivery = issuanceDelivery;
        this.rotator = rotator;
        this.policyResolver = policyResolver;
        this.abuseProtection = abuseProtection;
    }

    // Purpose-specific issuance operations

    public IssuedChallenge issueLogin(
            UUID ownerId,
            String targetEmail,
            OtpRequestContext context
    ) {
        requireStandaloneTransaction();
        abuseProtection.admitIssue(false, context);

        if (ownerId == null) {
            throw new IllegalArgumentException(
                    "OTP owner is required");
        }

        String email = normalizeEmail(targetEmail);
        OtpPolicy policy = policyResolver.resolve();

        UUID rotationReference = plannedRotation(
                repository.findByOwnerAndPurpose(
                        ownerId, OtpPurpose.LOGIN, ACTIVE_STATES),
                policy
        );

        abuseProtection.issueOwned(
                ownerId, rotationReference, context);

        IssuanceResult result = transaction.execute(status -> {
            UserAccount owner = lockOwnerForIssue(ownerId);

            List<OtpChallenge> candidates =
                    repository.findByOwnerAndPurposeForUpdate(
                            ownerId, OtpPurpose.LOGIN, ACTIVE_STATES);
            Instant now = currentTime();
            OtpChallenge existing = singleActiveChallenge(candidates, now);

            if (existing != null) {
                return rotator.reuseOrRotateRealChallenge(
                        existing, email, policy, now,
                        rotationReference);
            }

            return createRealChallenge(
                    owner, OtpPurpose.LOGIN, email,
                    null, policy, now);
        });

        return completeIssuance(result);
    }

    public IssuedChallenge issueRecovery(
            UUID ownerId,
            OtpPurpose purpose,
            String targetEmail,
            String submittedIdentifier,
            OtpRequestContext context
    ) {
        requireStandaloneTransaction();
        requireRecoveryPurpose(purpose);

        if (ownerId == null) {
            throw new IllegalArgumentException(
                    "OTP owner is required");
        }

        return issueRecoveryChallenge(
                ownerId, purpose, normalizeEmail(targetEmail),
                submittedIdentifier, context);
    }

    public IssuedChallenge issueSyntheticRecovery(
            OtpPurpose purpose,
            String submittedIdentifier,
            OtpRequestContext context
    ) {
        requireStandaloneTransaction();
        requireRecoveryPurpose(purpose);

        return issueRecoveryChallenge(
                null, purpose, null,
                submittedIdentifier, context);
    }

    private IssuedChallenge issueRecoveryChallenge(
            UUID ownerId,
            OtpPurpose purpose,
            String email,
            String submittedIdentifier,
            OtpRequestContext context
    ) {
        abuseProtection.admitIssue(true, context);
        OtpPolicy policy = policyResolver.resolve();

        OtpRecoveryIdentity identity =
                abuseProtection.bindRecovery(
                        purpose, submittedIdentifier);

        UUID rotationReference = plannedRotation(
                repository.findByRecoveryIdentity(
                        purpose.name(), identity.digest()),
                policy
        );

        abuseProtection.issueRecovery(
                identity, rotationReference, context);

        IssuanceResult result = transaction.execute(status -> {
            lockRecoveryIdentity(identity);

            UserAccount owner = ownerId == null
                    ? null : lockOwnerForIssue(ownerId);

            List<OtpChallenge> ownerChallenges =
                    ownerId == null
                            ? List.of()
                            : repository.findByOwnerAndPurposeForUpdate(
                                    ownerId, purpose, ACTIVE_STATES);

            List<OtpChallenge> identityChallenges =
                    repository.findByRecoveryIdentityForUpdate(
                            purpose.name(), identity.digest());

            Instant now = currentTime();

            OtpChallenge existing = singleActiveChallenge(
                    identityChallenges, now);

            OtpChallenge owned = singleActiveChallenge(
                    ownerChallenges, now);

            if (owned != null && (existing == null
                    || !owned.getChallengeReference().equals(
                            existing.getChallengeReference()))) {

                throw new IllegalStateException(
                        "Invalid OTP challenge");
            }

            if (existing != null) {

                requireRecoveryBinding(
                        existing, ownerId, purpose, identity);

                return owner == null
                        ? rotator.reuseOrRotateSyntheticChallenge(
                                existing, policy, now,
                                rotationReference)
                        : rotator.reuseOrRotateRealChallenge(
                                existing, email, policy, now,
                                rotationReference);
            }

            return owner == null
                    ? createSyntheticChallenge(
                            purpose, identity, policy, now)
                    : createRealChallenge(
                            owner, purpose, email,
                            identity, policy, now);
        });

        return completeIssuance(result);
    }

    // Explicit resend

    public IssuedChallenge resendLogin(
            UUID ownerId,
            UUID reference,
            OtpRequestContext context
    ) {
        requireStandaloneTransaction();
        abuseProtection.admitResend(false, context);

        if (ownerId == null || reference == null) {
            throw new IllegalArgumentException(
                    "OTP owner and challenge reference are required");
        }

        OtpPolicy policy = policyResolver.resolve();

        abuseProtection.resendOwned(
                ownerId, reference, context);

        IssuanceResult result = transaction.execute(status -> {
            lockOwnerForResend(ownerId);

            List<OtpChallenge> candidates =
                    repository.findByOwnerAndPurposeForUpdate(
                            ownerId, OtpPurpose.LOGIN, ACTIVE_STATES);
            Instant now = currentTime();
            OtpChallenge existing = singleActiveChallenge(candidates, now);

            if (existing == null
                    || !reference.equals(
                            existing.getChallengeReference())) {

                throw new IllegalStateException(
                        "Invalid OTP challenge");
            }

            return rotator.reuseOrRotateRealChallenge(
                    existing, existing.getTargetEmail(),
                    policy, now, reference);
        });

        return completeIssuance(result);
    }

    public IssuedChallenge resendRecovery(
            UUID ownerId,
            UUID reference,
            OtpPurpose purpose,
            OtpRequestContext context
    ) {
        requireStandaloneTransaction();
        requireRecoveryPurpose(purpose);

        if (ownerId == null) {
            throw new IllegalArgumentException(
                    "OTP owner is required");
        }

        return resendRecoveryChallenge(
                ownerId, reference, purpose, context);
    }

    public IssuedChallenge resendSyntheticRecovery(
            UUID reference,
            OtpPurpose purpose,
            OtpRequestContext context
    ) {
        requireStandaloneTransaction();
        requireRecoveryPurpose(purpose);

        return resendRecoveryChallenge(
                null, reference, purpose, context);
    }

    private IssuedChallenge resendRecoveryChallenge(
            UUID ownerId,
            UUID reference,
            OtpPurpose purpose,
            OtpRequestContext context
    ) {
        abuseProtection.admitResend(true, context);
        OtpPolicy policy = policyResolver.resolve();

        if (reference == null) {
            abuseProtection.throttleInvalidResend(
                    null, context);

            throw new IllegalArgumentException(
                    "OTP challenge reference is required");
        }

        OtpRecoveryIdentity identity = repository
                .findByChallengeReference(reference)
                .filter(challenge -> challenge.getPurpose() == purpose)
                .flatMap(challenge ->
                        OtpRecoveryIdentity.fromContextPayload(
                                challenge.getContextPayload()))
                .orElse(null);

        if (identity == null) {
            abuseProtection.throttleInvalidResend(
                    reference, context);

            throw new IllegalStateException(
                    "Invalid OTP challenge");
        }

        abuseProtection.resendRecovery(
                identity, reference, context);

        IssuanceResult result = transaction.execute(status -> {
            lockRecoveryIdentity(identity);

            if (ownerId != null) {
                lockOwnerForResend(ownerId);
            }

            OtpChallenge challenge = repository
                    .findByChallengeReferenceForUpdate(reference)
                    .orElseThrow(() -> new IllegalStateException(
                            "Invalid OTP challenge"));

            requireRecoveryBinding(
                    challenge, ownerId, purpose, identity);

            Instant now = currentTime();

            if (challenge.isExpiredAt(now)) {
                throw new IllegalStateException(
                        "Invalid OTP challenge");
            }

            return ownerId == null
                    ? rotator.reuseOrRotateSyntheticChallenge(
                            challenge, policy, now, reference)
                    : rotator.reuseOrRotateRealChallenge(
                            challenge, challenge.getTargetEmail(),
                            policy, now, reference);
        });

        return completeIssuance(result);
    }

    // Preliminary inspection and authoritative locking

    private UUID plannedRotation(
            List<OtpChallenge> candidates,
            OtpPolicy policy
    ) {
        Instant now = currentTime();

        List<OtpChallenge> active = candidates.stream()
                .filter(challenge -> !challenge.isExpiredAt(now))
                .toList();

        if (active.size() != 1) {
            return null;
        }

        OtpChallenge challenge = active.getFirst();

        if (challenge.getStatus() == OtpChallengeStatus.PENDING
                && !now.isBefore(
                        challenge.getLastCodeIssuedAt()
                                .plus(policy.resendCooldown()))) {

            return challenge.getChallengeReference();
        }

        return null;
    }

    private OtpChallenge singleActiveChallenge(
            List<OtpChallenge> candidates,
            Instant now
    ) {
        List<OtpChallenge> active = candidates.stream()
                .filter(challenge -> !challenge.isExpiredAt(now))
                .toList();

        if (active.size() > 1) {
            throw new IllegalStateException(
                    "Multiple active OTP challenges exist");
        }

        return active.isEmpty() ? null : active.getFirst();
    }

    private UserAccount lockOwnerForIssue(UUID ownerId) {
        return userAccountRepository.findByIdForUpdate(ownerId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "OTP owner does not exist"));
    }

    private void lockOwnerForResend(UUID ownerId) {
        userAccountRepository.findByIdForUpdate(ownerId)
                .orElseThrow(() -> new IllegalStateException(
                        "Invalid OTP challenge"));
    }

    private void lockRecoveryIdentity(
            OtpRecoveryIdentity identity
    ) {
        long key = Long.parseUnsignedLong(
                identity.digest().substring(0, 16), 16);

        repository.acquireRecoveryIdentityLock(key);
    }

    private void requireRecoveryBinding(
            OtpChallenge challenge,
            UUID ownerId,
            OtpPurpose purpose,
            OtpRecoveryIdentity identity
    ) {
        boolean ownerMatches = ownerId == null
                ? challenge.isSynthetic()
                : challenge.getUserAccount() != null
                    && ownerId.equals(
                            challenge.getUserAccount().getId());

        if (!ownerMatches
                || challenge.getPurpose() != purpose
                || OtpRecoveryIdentity.fromContextPayload(
                        challenge.getContextPayload())
                        .filter(identity::equals)
                        .isEmpty()) {

            throw new IllegalStateException(
                    "Invalid OTP challenge");
        }
    }

    // New challenge creation

    private IssuanceResult createRealChallenge(
            UserAccount owner,
            OtpPurpose purpose,
            String email,
            OtpRecoveryIdentity identity,
            OtpPolicy policy,
            Instant now
    ) {
        UUID reference = UUID.randomUUID();
        String code = generator.generate(policy.length());

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                owner,
                purpose,
                email,
                identity == null
                        ? null : identity.toContextPayload(),
                hasher.hash(reference, purpose, code),
                null,
                null,
                expiry(now, policy),
                now
        );

        repository.saveAndFlush(challenge);

        auditRecorder.recordSystemEvent(
                "OTP_CHALLENGE_ISSUED",
                "OTP_CHALLENGE",
                challenge.getId().toString()
        );

        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    log.atInfo()
                            .addKeyValue("event", "OTP_CHALLENGE_ISSUED")
                            .addKeyValue("operation", "OTP_ISSUANCE")
                            .addKeyValue("outcome", "SUCCEEDED")
                            .log("OTP state transition committed");
                }
            });
        }

        return IssuanceResult.changed(
                challenge, new Delivery(email, code));
    }

    private IssuanceResult createSyntheticChallenge(
            OtpPurpose purpose,
            OtpRecoveryIdentity identity,
            OtpPolicy policy,
            Instant now
    ) {
        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                null,
                purpose,
                null,
                identity.toContextPayload(),
                hasher.generateSyntheticVerifier(),
                null,
                null,
                expiry(now, policy),
                now
        );

        repository.saveAndFlush(challenge);

        auditRecorder.recordSystemEvent(
                "OTP_CHALLENGE_ISSUED",
                "OTP_CHALLENGE",
                challenge.getId().toString()
        );

        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    log.atInfo()
                            .addKeyValue("event", "OTP_CHALLENGE_ISSUED")
                            .addKeyValue("operation", "OTP_ISSUANCE")
                            .addKeyValue("outcome", "SUCCEEDED")
                            .log("OTP state transition committed");
                }
            });
        }

        return IssuanceResult.changed(challenge, null);
    }

    private IssuedChallenge completeIssuance(
            IssuanceResult result
    ) {

        return issuanceDelivery.complete(
                result.issued(),
                result.snapshot()
        );
    }

    // Transaction validation

    private static void requireStandaloneTransaction() {
        if (TransactionSynchronizationManager
                .isActualTransactionActive()
                || TransactionSynchronizationManager
                .isSynchronizationActive()) {
            throw new IllegalTransactionStateException(
                    "OTP issuance requires a standalone transaction"
            );
        }
    }

    // Policy and input validation

    private static void requireRecoveryPurpose(
            OtpPurpose purpose
    ) {
        if (purpose != OtpPurpose.FORGOT_USER_ID
                && purpose != OtpPurpose.FORGOT_PASSWORD) {
            throw new IllegalArgumentException(
                    "Unsupported OTP recovery purpose"
            );
        }
    }

    private String normalizeEmail(String email) {
        if (email == null
                || email.chars().anyMatch(Character::isISOControl)) {
            throw invalidDestination();
        }

        String normalized = email.trim()
                .toLowerCase(Locale.ROOT);

        if (normalized.isBlank()
                || normalized.length() > 254
                || !validator.validate(
                new EmailAddress(normalized)
        ).isEmpty()) {
            throw invalidDestination();
        }

        return normalized;
    }

    private static IllegalArgumentException invalidDestination() {
        return new IllegalArgumentException(
                "Invalid OTP delivery destination"
        );
    }

    // PostgreSQL-compatible timestamps

    private Instant currentTime() {
        return clock.instant()
                .truncatedTo(ChronoUnit.MICROS);
    }

    private static Instant expiry(
            Instant now,
            OtpPolicy policy
    ) {
        return now.plus(policy.validityDuration())
                .truncatedTo(ChronoUnit.MICROS);
    }

    private record EmailAddress(@Email String value) {
    }

    record IssuanceResult(
            IssuedChallenge issued,
            OtpActiveCache.Snapshot snapshot
    ) {
        static IssuanceResult changed(
                OtpChallenge challenge,
                Delivery delivery
        ) {
            return new IssuanceResult(
                    new IssuedChallenge(
                            challenge.getChallengeReference(),
                            challenge.getExpiresAt(),
                            delivery,
                            true
                    ),
                    OtpActiveCache.Snapshot.from(challenge)
            );
        }

        static IssuanceResult reused(
                OtpChallenge challenge
        ) {
            if (TransactionSynchronizationManager.isActualTransactionActive()
                    && TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        log.atInfo()
                                .addKeyValue("event", "OTP_CHALLENGE_REUSED")
                                .addKeyValue("operation", "OTP_ISSUANCE")
                                .addKeyValue("outcome", "REUSED")
                                .log("Existing OTP challenge reused");
                    }
                });
            }
            return new IssuanceResult(
                    new IssuedChallenge(
                            challenge.getChallengeReference(),
                            challenge.getExpiresAt(),
                            null,
                            false
                    ),
                    null
            );
        }

        @Override
        public String toString() {
            return "IssuanceResult[REDACTED]";
        }
    }

    // Internal issuance result

    record IssuedChallenge(
            UUID challengeReference,
            Instant expiresAt,
            Delivery delivery,
            boolean codeChanged
    ) {

        @Override
        public String toString() {
            return "IssuedChallenge[REDACTED]";
        }
    }

    record Delivery(
            String targetEmail,
            String code
    ) {
        @Override
        public String toString() {
            return "Delivery[REDACTED]";
        }
    }
}
