package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.application.login.EmployeeCurrentPasswordVerification;
import com.apexbank.modules.auth.application.provisioning.ProvisioningIntent.Target;
import com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.IssuanceResult;
import com.apexbank.modules.auth.application.otp.ProvisioningChallengeBinding.Admin;
import com.apexbank.modules.auth.application.otp.ProvisioningChallengeBinding.Route;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.PendingEmployeeProvisioningStore;
import com.apexbank.modules.auth.infrastructure.persistence.identity.PendingEmployeeProvisioningStore.Pending;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.security.EmployeeAuthHttpEnabled;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Purpose-specific Admin authorization. This boundary cannot establish a session. */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(EmployeeAuthHttpEnabled.class)
public class ProvisioningStepUpOperations {
    private static final List<OtpChallengeStatus> ACTIVE = List.of(OtpChallengeStatus.PENDING, OtpChallengeStatus.VERIFIED);

    private final UserAccountRepository accounts;
    private final OtpChallengeRepository challenges;
    private final EmployeeRepository employees;
    private final PendingEmployeeProvisioningStore pendingStore;
    private final AuthenticationEmailResolver emails;
    private final EmployeeCurrentPasswordVerification passwords;
    private final HmacOtpCodeHasher hasher;
    private final LoginOtpPolicyResolver policies;
    private final OtpAbuseProtection abuse;
    private final OtpChallengeIssuer issuer;
    private final OtpChallengeRotator rotator;
    private final OtpChallengeVerifier verifier;
    private final OtpChallengeConsumer consumer;
    private final OtpIssuanceDelivery delivery;
    private final OtpActiveCache cache;
    private final AuditRecorder audit;
    private final IdempotencyService idempotency;
    private final TransactionTemplate transaction;

    ProvisioningStepUpOperations(UserAccountRepository accounts, OtpChallengeRepository challenges,
            EmployeeRepository employees, PendingEmployeeProvisioningStore pendingStore, AuthenticationEmailResolver emails,
            EmployeeCurrentPasswordVerification passwords, HmacOtpCodeHasher hasher, LoginOtpPolicyResolver policies,
            OtpAbuseProtection abuse, OtpChallengeIssuer issuer, OtpChallengeRotator rotator,
            OtpChallengeVerifier verifier, OtpChallengeConsumer consumer, OtpIssuanceDelivery delivery,
            OtpActiveCache cache, AuditRecorder audit, IdempotencyService idempotency,
            PlatformTransactionManager transactions) {
        this.accounts = accounts;
        this.challenges = challenges;
        this.employees = employees;
        this.pendingStore = pendingStore;
        this.emails = emails;
        this.passwords = passwords;
        this.hasher = hasher;
        this.policies = policies;
        this.abuse = abuse;
        this.issuer = issuer;
        this.rotator = rotator;
        this.verifier = verifier;
        this.consumer = consumer;
        this.delivery = delivery;
        this.cache = cache;
        this.audit = audit;
        this.idempotency = idempotency;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Challenge start(AuthenticatedIdentity actor, String password, Target target, String key, String trustedIp) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        UUID owner = requireAdminRole(actor);
        Route route = new Route(target.operation().purpose(), target.employeeId());
        String keyDigest = IdempotencyService.digestKey(key);
        String fingerprint = target.fingerprint().digest();
        var context = OtpChallengeApplicationService.requestContext(trustedIp);
        try {
            String loginId = transaction.execute(status -> lockAdmin(owner, null).account().getLoginId());
            var evidence = passwords.reverify(owner, UserRole.ADMIN, loginId, password, trustedIp);
            abuse.admitEmployeeIssue(context);
            OtpPolicy policy = policies.resolve(UserRole.ADMIN);
            UUID rotationReference = issuer.plannedRotation(challenges.findByOwnerAndPurpose(owner, route.purpose(), ACTIVE)
                    .stream().filter(row -> sameRequest(row, fingerprint, keyDigest)).toList(), policy);
            abuse.issueEmployee(owner, rotationReference, context);

            var mutation = transaction.execute(status -> {
                Admin admin = lockAdmin(owner, route.employeeId());
                if (!evidence.matches(admin.account())) {
                    throw invalidChallenge();
                }
                Pending pending = lockTarget(route);
                Instant now = issuer.currentTime();
                var existing = OtpChallengeIssuer.singleActiveChallenge(
                        challenges.findByOwnerAndPurposeForUpdate(owner, route.purpose(), ACTIVE), now);
                UUID stale = null;
                if (existing != null) {
                    if (!route.equals(ProvisioningChallengeBinding.route(existing))) {
                        throw inProgress();
                    }
                    if (ProvisioningChallengeBinding.matches(hasher, existing, admin, route, pending)) {
                        if (!sameRequest(existing, fingerprint, keyDigest)) {
                            throw inProgress();
                        }
                        if (existing.getStatus() == OtpChallengeStatus.VERIFIED) {
                            return new Mutation(IssuanceResult.reused(existing), null, "VERIFIED");
                        }
                        requirePending(existing, policy, now);
                        var result = existing.getChallengeReference().equals(rotationReference)
                                ? rotator.reuseOrRotateRealChallenge(existing, admin.email(), policy, now, rotationReference)
                                : IssuanceResult.reused(existing);
                        return new Mutation(result, null, "SECOND_FACTOR_REQUIRED");
                    }
                    stale = existing.getChallengeReference();
                    audit.recordSystemEvent("PROVISIONING_CHALLENGE_INVALIDATED", "OTP_CHALLENGE", existing.getId().toString());
                    challenges.delete(existing);
                    challenges.flush();
                }

                UUID reference = UUID.randomUUID();
                var binding = ProvisioningChallengeBinding.context(hasher, reference, admin, route, pending, fingerprint, keyDigest);
                return new Mutation(issuer.createBoundRealChallenge(reference, admin.account(), route.purpose(), admin.email(),
                        binding, fingerprint, keyDigest, policy, now), stale, "SECOND_FACTOR_REQUIRED");
            });
            if (mutation.stale() != null) {
                cache.invalidate(mutation.stale());
            }
            return dispatch(owner, route, mutation.result(), mutation.status());
        } catch (DataAccessException | TransactionException | EmailDeliveryException failure) {
            throw unavailable();
        }
    }

    public Challenge verify(AuthenticatedIdentity actor, UUID reference, String code, String trustedIp) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        UUID owner = requireAdminRole(actor);
        OtpVerificationContract.requireReference(reference);
        OtpVerificationContract.validateCode(code);
        var context = OtpChallengeApplicationService.requestContext(trustedIp);
        try {
            abuse.admitEmployeeVerification(reference, context);
            abuse.verifyEmployee(owner);
            Route route = findRoute(owner, reference);
            OtpPolicy policy = policies.resolve(UserRole.ADMIN);
            long started = System.nanoTime();
            var cached = cache.evaluate(reference, route.purpose(), code);

            var result = transaction.execute(status -> {
                var row = lockChallenge(owner, route, reference);
                if (row.getStatus() != OtpChallengeStatus.PENDING) {
                    return OtpChallengeVerifier.VerificationResult.keep(OtpVerificationOutcome.INVALID_CHALLENGE);
                }
                return verifier.verifyLockedPending(row, code, policy, cached, true, started);
            });
            verifier.afterVerification(result, reference, started);
            if (result.outcome() != OtpVerificationOutcome.VERIFIED) {
                throw OtpVerificationContract.rejected(result.outcome());
            }
            return new Challenge("VERIFIED", reference, result.verifiedChallenge().expiresAt());
        } catch (DataAccessException | TransactionException failure) {
            throw unavailable();
        }
    }

    public Challenge resend(AuthenticatedIdentity actor, UUID reference, String trustedIp) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        UUID owner = requireAdminRole(actor);
        OtpVerificationContract.requireReference(reference);
        var context = OtpChallengeApplicationService.requestContext(trustedIp);
        try {
            abuse.admitEmployeeResend(reference, context);
            abuse.resendEmployee(owner);
            Route route = findRoute(owner, reference);
            OtpPolicy policy = policies.resolve(UserRole.ADMIN);
            var result = transaction.execute(status -> {
                var row = lockChallenge(owner, route, reference);
                requirePending(row, policy, issuer.currentTime());
                return rotator.reuseOrRotateRealChallenge(row, row.getTargetEmail(), policy, issuer.currentTime(), reference);
            });
            return dispatch(owner, route, result, "SECOND_FACTOR_REQUIRED");
        } catch (DataAccessException | TransactionException | EmailDeliveryException failure) {
            throw unavailable();
        }
    }

    public void admitSubmission(AuthenticatedIdentity actor, String trustedIp) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        UUID owner = requireAdminRole(actor);
        abuse.admitEmployeeSubmission(owner, OtpChallengeApplicationService.requestContext(trustedIp));
    }

    /** A retained replay skips the action. A new claim consumes the OTP in the caller's business transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public IdempotencyService.Result executeAuthorized(AuthenticatedIdentity actor, Target target, String key, UUID reference,
            Duration retention, Function<Target, UUID> businessAction) {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("Provisioning requires a writable transaction");
        }
        UUID owner = requireAdminRole(actor);
        Route route = new Route(target.operation().purpose(), target.employeeId());
        Admin admin = lockAdmin(owner, route.employeeId());
        String keyDigest = IdempotencyService.digestKey(key);
        Objects.requireNonNull(businessAction);
        return idempotency.execute(IdempotencyService.Scope.authenticated(owner, route.purpose().name()),
                key, target.fingerprint(), retention, () -> {
                    OtpVerificationContract.requireReference(reference);
                    OtpChallenge row = lockBoundChallenge(admin, route, lockTarget(route), reference);
                    try {
                        consumer.consumeVerifiedProvisioning(row, owner, route.purpose(), target.fingerprint().digest(), keyDigest);
                    } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
                        throw OtpVerificationContract.rejected(rejected.reason() == OtpChallengeConsumer.Rejection.CHALLENGE_EXPIRED
                                ? OtpVerificationOutcome.CHALLENGE_EXPIRED : OtpVerificationOutcome.INVALID_CHALLENGE);
                    }
                    return businessAction.apply(target);
                });
    }

    private Challenge dispatch(UUID owner, Route route, IssuanceResult result, String status) {
        var issued = delivery.complete(result.issued(), result.snapshot(), () -> {
            boolean current = Boolean.TRUE.equals(transaction.execute(tx -> {
                var row = lockChallenge(owner, route, result.issued().challengeReference());
                return row.getStatus() == OtpChallengeStatus.PENDING && !row.isExpiredAt(issuer.currentTime())
                        && result.snapshot().equals(OtpActiveCache.Snapshot.from(row));
            }));
            if (!current) {
                throw invalidChallenge();
            }
        });
        return new Challenge(status, issued.challengeReference(), issued.expiresAt());
    }

    private Route findRoute(UUID owner, UUID reference) {
        return challenges.findByChallengeReference(reference)
                .filter(row -> ProvisioningChallengeBinding.ownedBy(row, owner))
                .map(ProvisioningChallengeBinding::route).orElseThrow(ProvisioningStepUpOperations::invalidChallenge);
    }

    private OtpChallenge lockChallenge(UUID owner, Route route, UUID reference) {
        Admin admin = lockAdmin(owner, route.employeeId());
        return lockBoundChallenge(admin, route, lockTarget(route), reference);
    }

    private OtpChallenge lockBoundChallenge(Admin admin, Route route, Pending pending, UUID reference) {
        return challenges.findByChallengeReferenceForUpdate(reference)
                .filter(row -> ProvisioningChallengeBinding.matches(hasher, row, admin, route, pending))
                .orElseThrow(ProvisioningStepUpOperations::invalidChallenge);
    }

    private Admin lockAdmin(UUID owner, UUID employeeId) {
        UUID targetAccount = employeeId == null ? null : pendingStore.accountId(employeeId).orElse(null);
        int order = targetAccount == null ? 0 : targetAccount.toString().compareTo(owner.toString());
        if (order < 0) accounts.findByIdForUpdate(targetAccount);
        UserAccount admin = accounts.findByIdForUpdate(owner)
                .filter(row -> row.getRole() == UserRole.ADMIN).orElseThrow(ProvisioningStepUpOperations::denied);
        if (order > 0) accounts.findByIdForUpdate(targetAccount);
        var destination = emails.resolveDestination(admin).filter(value -> value.employeeId() != null)
                .orElseThrow(ProvisioningStepUpOperations::denied);
        return new Admin(admin, destination);
    }

    private Pending lockTarget(Route route) {
        if (route.employeeId() == null) {
            return null;
        }
        UUID accountId = pendingStore.accountId(route.employeeId()).orElseThrow(ProvisioningStepUpOperations::invalidChallenge);
        employees.findLockedByUserAccountId(accountId).filter(employee -> route.employeeId().equals(employee.getId()))
                .orElseThrow(ProvisioningStepUpOperations::invalidChallenge);
        return pendingStore.lockPending(route.employeeId()).orElseThrow(ProvisioningStepUpOperations::invalidChallenge);
    }

    private static boolean sameRequest(OtpChallenge challenge, String fingerprint, String keyDigest) {
        return fingerprint.equals(challenge.getRequestFingerprint()) && keyDigest.equals(challenge.getIdempotencyKey());
    }

    private static void requirePending(OtpChallenge row, OtpPolicy policy, Instant now) {
        if (row.getStatus() != OtpChallengeStatus.PENDING) throw invalidChallenge();
        if (row.isExpiredAt(now)) throw OtpVerificationContract.rejected(OtpVerificationOutcome.CHALLENGE_EXPIRED);
        if (row.getAttemptCount() >= policy.maxAttempts()) {
            throw OtpVerificationContract.rejected(OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED);
        }
    }

    private static UUID requireAdminRole(AuthenticatedIdentity actor) {
        if (actor == null || actor.userId() == null) {
            throw new ApexBankException("AUTHENTICATION_REQUIRED", HttpStatus.UNAUTHORIZED, "Authentication is required.");
        }
        if (!UserRole.ADMIN.name().equals(actor.role())) throw denied();
        return actor.userId();
    }

    private static ApexBankException denied() {
        return new ApexBankException("ACCESS_DENIED", HttpStatus.FORBIDDEN, "Access denied.");
    }

    private static ApexBankException invalidChallenge() {
        return OtpVerificationContract.rejected(OtpVerificationOutcome.INVALID_CHALLENGE);
    }

    private static ApexBankException inProgress() {
        return new ApexBankException("PROVISIONING_CHALLENGE_IN_PROGRESS", HttpStatus.CONFLICT,
                "A different authorization for this operation is in progress.");
    }

    private static ApexBankException unavailable() {
        return new ApexBankException("PROVISIONING_STEP_UP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Provisioning authorization is temporarily unavailable.");
    }

    private record Mutation(IssuanceResult result, UUID stale, String status) { }

    public record Challenge(String status, UUID challengeId, Instant expiresAt) {
        @Override public String toString() { return "ProvisioningStepUpChallenge[REDACTED]"; }
    }
}
