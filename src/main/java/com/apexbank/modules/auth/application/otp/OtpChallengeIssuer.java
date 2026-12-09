package com.apexbank.modules.auth.application.otp;

import org.springframework.transaction.support.TransactionSynchronization;
import lombok.extern.slf4j.Slf4j;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.application.identity.VerifiedLoginState;
import com.apexbank.shared.exception.ApexBankException;
import org.springframework.http.HttpStatus;
import java.util.Map;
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
    private final AuthenticationEmailResolver emailResolver;
    private final LoginOtpPolicyResolver loginPolicyResolver;
    private final OtpActiveCache activeCache;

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
            OtpAbuseProtection abuseProtection,
            AuthenticationEmailResolver emailResolver,
            LoginOtpPolicyResolver loginPolicyResolver,
            OtpActiveCache activeCache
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
        this.emailResolver = emailResolver;
        this.loginPolicyResolver = loginPolicyResolver;
        this.activeCache = activeCache;
    }

    // Purpose-specific issuance operations

    IssuedChallenge issueLogin(VerifiedLoginState evidence, OtpRequestContext context) {
        requireStandaloneTransaction();
        abuseProtection.admitIssue(false, context);
        if (evidence == null) throw new IllegalArgumentException("Verified login state is required");
        UUID ownerId = evidence.accountId();

        // Resolve only from an eligible, authoritative identity under the account lock.
        String email = transaction.execute(status -> {
            UserAccount owner = userAccountRepository.findByIdForUpdate(ownerId)
                    .filter(evidence::matches).orElseThrow(OtpChallengeIssuer::staleCredentials);
            return emailResolver.resolve(owner)
                    .orElseThrow(OtpChallengeIssuer::staleCredentials);
        });
        OtpPolicy policy = loginPolicyResolver.resolve(evidence.role());
        UUID rotationReference = plannedRotation(repository.findByOwnerAndPurpose(
                ownerId, OtpPurpose.LOGIN, ACTIVE_STATES).stream()
                .filter(challenge -> LoginChallengeState.matches(challenge, evidence)
                        && email.equals(challenge.getTargetEmail())).toList(), policy);
        abuseProtection.issueOwned(ownerId, rotationReference, context);

        LoginMutation mutation = transaction.execute(status -> {
            UserAccount owner = userAccountRepository.findByIdForUpdate(ownerId)
                    .filter(evidence::matches).orElseThrow(OtpChallengeIssuer::staleCredentials);
            String currentEmail = emailResolver.resolve(owner)
                    .orElseThrow(OtpChallengeIssuer::staleCredentials);
            if (!email.equals(currentEmail)) throw staleCredentials();
            List<OtpChallenge> candidates = repository.findByOwnerAndPurposeForUpdate(
                    ownerId, OtpPurpose.LOGIN, ACTIVE_STATES);
            Instant now = currentTime();
            OtpChallenge existing = singleActiveChallenge(candidates, now);
            UUID invalidated = null;
            if (existing != null && !LoginChallengeState.matches(existing, owner, currentEmail)) {
                invalidated = existing.getChallengeReference();
                auditRecorder.recordSystemEvent("LOGIN_CHALLENGE_INVALIDATED", "OTP_CHALLENGE",
                        existing.getId().toString());
                repository.delete(existing);
                repository.flush();
                existing = null;
            }
            IssuanceResult result = existing == null
                    ? createRealChallengeWithContext(owner, OtpPurpose.LOGIN, currentEmail,
                            LoginChallengeState.context(owner), policy, now)
                    : reuseOrRotateLogin(existing, currentEmail, policy, now, rotationReference);
            return new LoginMutation(result, invalidated);
        });
        if (mutation.invalidatedReference() != null) {
            activeCache.invalidate(mutation.invalidatedReference());
            log.atInfo().addKeyValue("event", "LOGIN_CHALLENGE_INVALIDATED")
                    .addKeyValue("operation", "LOGIN_INITIATION")
                    .addKeyValue("outcome", "SUCCEEDED").log("Stale login challenge invalidated");
        }
        return completeLoginIssuance(ownerId, mutation.result(), false);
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

    IssuedChallenge resendLogin(UUID reference, OtpRequestContext context) {
        requireStandaloneTransaction();
        abuseProtection.admitResend(false, context);
        return resendAdmittedLogin(null, reference, context, false, null);
    }

    // Internal owner-bound callers may additionally constrain ownership; this is not authorization.
    IssuedChallenge resendLogin(UUID expectedOwnerId, UUID reference, OtpRequestContext context) {
        requireStandaloneTransaction();
        abuseProtection.admitResend(false, context);
        return resendAdmittedLogin(expectedOwnerId, reference, context, true, null);
    }

    IssuedChallenge resendAdmittedCustomerLogin(UUID reference, OtpRequestContext context) {
        return resendAdmittedLogin(null, reference, context, false, UserRole.CUSTOMER);
    }

    private IssuedChallenge resendAdmittedLogin(UUID expectedOwnerId, UUID reference,
            OtpRequestContext context, boolean requireExpectedOwner, UserRole requiredRole) {
        requireStandaloneTransaction();
        if (reference == null || (requireExpectedOwner && expectedOwnerId == null)) {
            abuseProtection.throttleInvalidResend(reference, context);
            throw new LoginChallengeRejected();
        }
        UUID ownerId = repository.findByChallengeReference(reference)
                .filter(challenge -> challenge.getPurpose() == OtpPurpose.LOGIN)
                .filter(challenge -> challenge.getUserAccount() != null)
                .map(challenge -> challenge.getUserAccount().getId()).orElse(null);
        if (ownerId == null || (requireExpectedOwner && !ownerId.equals(expectedOwnerId))) {
            abuseProtection.throttleInvalidResend(reference, context);
            throw new LoginChallengeRejected();
        }
        abuseProtection.resendOwned(ownerId, reference, context);
        UserRole role = userAccountRepository.findById(ownerId).map(UserAccount::getRole)
                .orElseThrow(() -> new LoginChallengeRejected());
        if (requiredRole != null && role != requiredRole) {
            throw new LoginChallengeRejected();
        }
        OtpPolicy policy = loginPolicyResolver.resolve(role);
        IssuanceResult result = transaction.execute(status -> {
            UserAccount owner = userAccountRepository.findByIdForUpdate(ownerId)
                    .orElseThrow(() -> new LoginChallengeRejected());
            String email = emailResolver.resolve(owner).orElse(null);
            List<OtpChallenge> candidates = repository.findByOwnerAndPurposeForUpdate(
                    ownerId, OtpPurpose.LOGIN, ACTIVE_STATES);
            Instant now = currentTime();
            OtpChallenge existing = singleActiveChallenge(candidates, now);
            if (owner.getRole() != role || existing == null
                    || !reference.equals(existing.getChallengeReference())
                    || !LoginChallengeState.matches(existing, owner, email)) {
                log.atWarn().addKeyValue("event", "LOGIN_CHALLENGE_STALE")
                        .addKeyValue("operation", "LOGIN_RESEND")
                        .addKeyValue("outcome", "REJECTED").log("Login challenge rejected");
                throw new LoginChallengeRejected();
            }
            return reuseOrRotateLogin(existing, email, policy, now, reference);
        });
        return completeLoginIssuance(ownerId, result, true);
    }

    private IssuanceResult reuseOrRotateLogin(OtpChallenge challenge, String email,
            OtpPolicy policy, Instant now, UUID rotationReference) {
        if (challenge.getStatus() != OtpChallengeStatus.PENDING) {
            throw new LoginChallengeRejected("INVALID_CHALLENGE", "An active OTP challenge already exists");
        }
        if (challenge.getAttemptCount() >= policy.maxAttempts()) {
            throw new LoginChallengeRejected("OTP_ATTEMPTS_EXCEEDED", "An active OTP challenge already exists");
        }
        return rotator.reuseOrRotateRealChallenge(challenge, email, policy, now, rotationReference);
    }

    private IssuedChallenge completeLoginIssuance(UUID ownerId, IssuanceResult result, boolean resend) {
        // Run the guard after cache publication, immediately before SMTP. Neither external
        // operation holds the account lock; the durable challenge remains authoritative.
        return issuanceDelivery.complete(result.issued(), result.snapshot(), () -> {
            Boolean current = transaction.execute(status -> {
                UserAccount owner = userAccountRepository.findByIdForUpdate(ownerId).orElse(null);
                if (owner == null) return false;
                String email = emailResolver.resolve(owner).orElse(null);
                OtpChallenge challenge = repository.findByChallengeReferenceForUpdate(
                        result.issued().challengeReference()).orElse(null);
                return challenge != null && LoginChallengeState.matches(challenge, owner, email)
                        && challenge.getStatus() == OtpChallengeStatus.PENDING
                        && !challenge.isExpiredAt(currentTime())
                        && OtpActiveCache.Snapshot.from(challenge).equals(result.snapshot());
            });
            if (!Boolean.TRUE.equals(current)) {
                activeCache.invalidate(result.issued().challengeReference());
                if (resend) throw new LoginChallengeRejected();
                throw staleCredentials();
            }
        });
    }

    private static ApexBankException staleCredentials() {
        log.atWarn().addKeyValue("event", "LOGIN_CREDENTIAL_STATE_STALE")
                .addKeyValue("operation", "LOGIN_INITIATION").addKeyValue("outcome", "REJECTED")
                .addKeyValue("errorCode", "AUTHENTICATION_FAILED").log("Login credential state rejected");
        return new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED,
                "Authentication failed.");
    }

    static final class LoginChallengeRejected extends IllegalStateException {
        private final String errorCode;
        LoginChallengeRejected() { this("INVALID_CHALLENGE", "Invalid OTP challenge"); }
        LoginChallengeRejected(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }
        String errorCode() { return errorCode; }
    }

    private record LoginMutation(IssuanceResult result, UUID invalidatedReference) {
        @Override public String toString() { return "LoginMutation[REDACTED]"; }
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
        return createRealChallengeWithContext(owner, purpose, email,
                identity == null ? null : identity.toContextPayload(), policy, now);
    }

    private IssuanceResult createRealChallengeWithContext(UserAccount owner, OtpPurpose purpose,
            String email, Map<String, Object> context, OtpPolicy policy, Instant now) {
        UUID reference = UUID.randomUUID();
        String code = generator.generate(policy.length());

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                owner,
                purpose,
                email,
                context,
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
