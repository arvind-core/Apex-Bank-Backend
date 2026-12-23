package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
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
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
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
    private final TransactionTemplate transaction;
    private final AuditRecorder auditRecorder;
    private final OtpIssuanceDelivery issuanceDelivery;
    private final OtpChallengeRotator rotator;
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
            PlatformTransactionManager transactionManager,
            AuditRecorder auditRecorder,
            OtpIssuanceDelivery issuanceDelivery,
            OtpChallengeRotator rotator,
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
        this.abuseProtection = abuseProtection;
        this.emailResolver = emailResolver;
        this.loginPolicyResolver = loginPolicyResolver;
        this.activeCache = activeCache;
    }

    // Purpose-specific issuance operations

    IssuedChallenge issueLogin(VerifiedLoginState evidence, OtpRequestContext context) {
        requireStandaloneTransaction();
        if (evidence == null) throw new IllegalArgumentException("Verified login state is required");
        boolean employee = evidence.role().isEmployee();
        if (employee) {
            abuseProtection.admitEmployeeIssue(context);
        } else {
            abuseProtection.admitIssue(false, context);
        }
        UUID ownerId = evidence.accountId();

        // Resolve only from an eligible, authoritative identity under the account lock.
        var destination = transaction.execute(status -> {
            UserAccount owner = userAccountRepository.findByIdForUpdate(ownerId)
                    .filter(evidence::matches).orElseThrow(OtpChallengeIssuer::staleCredentials);
            return emailResolver.resolveDestination(owner)
                    .orElseThrow(OtpChallengeIssuer::staleCredentials);
        });
        OtpPolicy policy = loginPolicyResolver.resolve(evidence.role());
        UUID rotationReference = plannedRotation(repository.findByOwnerAndPurpose(
                ownerId, OtpPurpose.LOGIN, ACTIVE_STATES).stream()
                .filter(challenge -> LoginChallengeState.matches(challenge, evidence, destination)).toList(), policy);
        if (employee) {
            abuseProtection.issueEmployee(ownerId, rotationReference, context);
        } else {
            abuseProtection.issueOwned(ownerId, rotationReference, context);
        }

        LoginMutation mutation = transaction.execute(status -> {
            UserAccount owner = userAccountRepository.findByIdForUpdate(ownerId)
                    .filter(evidence::matches).orElseThrow(OtpChallengeIssuer::staleCredentials);
            var current = emailResolver.resolveDestination(owner)
                    .orElseThrow(OtpChallengeIssuer::staleCredentials);
            if (!destination.equals(current)) throw staleCredentials();
            List<OtpChallenge> candidates = repository.findByOwnerAndPurposeForUpdate(
                    ownerId, OtpPurpose.LOGIN, ACTIVE_STATES);
            Instant now = currentTime();
            OtpChallenge existing = singleActiveChallenge(candidates, now);
            UUID invalidated = null;
            if (existing != null && !LoginChallengeState.matches(existing, owner, current)) {
                invalidated = existing.getChallengeReference();
                auditRecorder.recordSystemEvent("LOGIN_CHALLENGE_INVALIDATED", "OTP_CHALLENGE",
                        existing.getId().toString());
                repository.delete(existing);
                repository.flush();
                existing = null;
            }
            IssuanceResult result = existing == null
                    ? createRealChallengeWithContext(owner, OtpPurpose.LOGIN, current.email(),
                            LoginChallengeState.context(owner, current), policy, now)
                    : reuseOrRotateLogin(existing, current.email(), policy, now, rotationReference);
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

    // Explicit resend

    IssuedChallenge resendLogin(UUID reference, OtpRequestContext context) {
        requireStandaloneTransaction();
        abuseProtection.admitResend(false, context);
        return resendAdmittedLogin(null, reference, context, false, false);
    }

    // Internal owner-bound callers may additionally constrain ownership; this is not authorization.
    IssuedChallenge resendLogin(UUID expectedOwnerId, UUID reference, OtpRequestContext context) {
        requireStandaloneTransaction();
        abuseProtection.admitResend(false, context);
        return resendAdmittedLogin(expectedOwnerId, reference, context, true, false);
    }

    IssuedChallenge resendAdmittedCustomerLogin(UUID reference, OtpRequestContext context) {
        return resendAdmittedLogin(null, reference, context, false, false);
    }

    IssuedChallenge resendEmployeeLogin(UUID reference, OtpRequestContext context) {
        requireStandaloneTransaction();
        abuseProtection.admitEmployeeResend(reference, context);
        return resendAdmittedLogin(null, reference, context, false, true);
    }

    private IssuedChallenge resendAdmittedLogin(UUID expectedOwnerId, UUID reference,
            OtpRequestContext context, boolean requireExpectedOwner, boolean employee) {
        requireStandaloneTransaction();
        if (reference == null || (requireExpectedOwner && expectedOwnerId == null)) {
            if (!employee) abuseProtection.throttleInvalidResend(reference, context);
            throw new LoginChallengeRejected();
        }
        UUID ownerId = repository.findByChallengeReference(reference)
                .filter(challenge -> challenge.getPurpose() == OtpPurpose.LOGIN)
                .filter(challenge -> challenge.getUserAccount() != null)
                .map(challenge -> challenge.getUserAccount().getId()).orElse(null);
        if (ownerId == null || (requireExpectedOwner && !ownerId.equals(expectedOwnerId))) {
            if (!employee) abuseProtection.throttleInvalidResend(reference, context);
            throw new LoginChallengeRejected();
        }
        if (employee) {
            abuseProtection.resendEmployee(ownerId);
        } else {
            abuseProtection.resendOwned(ownerId, reference, context);
        }
        UserRole role = userAccountRepository.findById(ownerId).map(UserAccount::getRole)
                .orElseThrow(() -> new LoginChallengeRejected());
        if (employee ? !role.isEmployee() : role != UserRole.CUSTOMER) {
            throw new LoginChallengeRejected();
        }
        OtpPolicy policy = loginPolicyResolver.resolve(role);
        IssuanceResult result = transaction.execute(status -> {
            UserAccount owner = userAccountRepository.findByIdForUpdate(ownerId)
                    .orElseThrow(() -> new LoginChallengeRejected());
            var destination = emailResolver.resolveDestination(owner).orElse(null);
            List<OtpChallenge> candidates = repository.findByOwnerAndPurposeForUpdate(
                    ownerId, OtpPurpose.LOGIN, ACTIVE_STATES);
            Instant now = currentTime();
            OtpChallenge existing = singleActiveChallenge(candidates, now);
            if (owner.getRole() != role || existing == null
                    || !reference.equals(existing.getChallengeReference())
                    || !LoginChallengeState.matches(existing, owner, destination)) {
                log.atWarn().addKeyValue("event", "LOGIN_CHALLENGE_STALE")
                        .addKeyValue("operation", "LOGIN_RESEND")
                        .addKeyValue("outcome", "REJECTED").log("Login challenge rejected");
                throw new LoginChallengeRejected();
            }
            return reuseOrRotateLogin(existing, destination.email(), policy, now, reference);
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
                var destination = emailResolver.resolveDestination(owner).orElse(null);
                OtpChallenge challenge = repository.findByChallengeReferenceForUpdate(
                        result.issued().challengeReference()).orElse(null);
                return challenge != null && LoginChallengeState.matches(challenge, owner, destination)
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

    // Preliminary inspection and authoritative locking

    UUID plannedRotation(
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

    static OtpChallenge singleActiveChallenge(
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

    // New challenge creation

    IssuanceResult createRealChallengeWithContext(UserAccount owner, OtpPurpose purpose,
            String email, Map<String, Object> context, OtpPolicy policy, Instant now) {
        return createRealChallengeWithContext(UUID.randomUUID(), owner, purpose, email, context, policy, now);
    }

    IssuanceResult createRealChallengeWithContext(UUID reference, UserAccount owner, OtpPurpose purpose,
            String email, Map<String, Object> context, OtpPolicy policy, Instant now) {
        return createBoundRealChallenge(reference, owner, purpose, email, context, null, null, policy, now);
    }

    IssuanceResult createBoundRealChallenge(UUID reference, UserAccount owner, OtpPurpose purpose,
            String email, Map<String, Object> context, String fingerprint, String keyDigest, OtpPolicy policy, Instant now) {
        String code = generator.generate(policy.length());

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                owner,
                purpose,
                email,
                context,
                hasher.hash(reference, purpose, code),
                fingerprint,
                keyDigest,
                expiry(now, policy),
                now,
                code.length()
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
                challenge, new Delivery(email, code), policy, now);
    }

    IssuanceResult createSyntheticChallenge(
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
                now,
                policy.length()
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

        return IssuanceResult.changed(challenge, null, policy, now);
    }

    IssuedChallenge completeIssuance(
            IssuanceResult result
    ) {

        return issuanceDelivery.complete(
                result.issued(),
                result.snapshot()
        );
    }

    // Transaction validation

    static void requireStandaloneTransaction() {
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

    // PostgreSQL-compatible timestamps

    Instant currentTime() {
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

    private static OtpChallengeTiming timing(OtpChallenge challenge, OtpPolicy policy, Instant now) {
        if (challenge.getStatus() == OtpChallengeStatus.VERIFIED) {
            return OtpChallengeTiming.verified(now, challenge.getExpiresAt());
        }
        return new OtpChallengeTiming(challenge.getCodeLength(),
                challenge.getLastCodeIssuedAt().plus(policy.resendCooldown()), now, null, null);
    }

    record IssuanceResult(
            IssuedChallenge issued,
            OtpActiveCache.Snapshot snapshot
    ) {
        static IssuanceResult changed(
                OtpChallenge challenge,
                Delivery delivery,
                OtpPolicy policy,
                Instant now
        ) {
            return new IssuanceResult(
                    new IssuedChallenge(
                            challenge.getChallengeReference(),
                            challenge.getExpiresAt(),
                            delivery,
                            true,
                            timing(challenge, policy, now)
                    ),
                    OtpActiveCache.Snapshot.from(challenge)
            );
        }

        static IssuanceResult reused(
                OtpChallenge challenge,
                OtpPolicy policy,
                Instant now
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
                            false,
                            timing(challenge, policy, now)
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
            boolean codeChanged,
            OtpChallengeTiming timing
    ) {
        IssuedChallenge(UUID reference, Instant expiresAt, Delivery delivery, boolean codeChanged) {
            this(reference, expiresAt, delivery, codeChanged, null);
        }

        OtpChallengeTiming resendTiming() {
            return timing == null ? null : timing.forResend(codeChanged);
        }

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
