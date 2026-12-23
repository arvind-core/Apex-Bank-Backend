package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver.RecoveryDestination;
import com.apexbank.modules.auth.application.identity.EmployeePasswordValidator;
import com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.IssuanceResult;
import com.apexbank.modules.auth.application.recovery.delivery.RecoveredLoginIdDelivery;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Scope;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.EmployeeRecoveryHttpEnabled;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import com.apexbank.shared.notification.NotificationType;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import static com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.requireStandaloneTransaction;
import static com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.singleActiveChallenge;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(EmployeeRecoveryHttpEnabled.class)
public class EmployeeRecovery {
    private final OtpChallengeRepository challenges;
    private final UserAccountRepository accounts;
    private final EmployeeRepository employees;
    private final AuthenticationEmailResolver emails;
    private final OtpAbuseProtection abuse;
    private final OtpChallengeIssuer issuer;
    private final OtpChallengeRotator rotator;
    private final OtpIssuanceDelivery delivery;
    private final OtpActiveCache cache;
    private final OtpChallengeVerifier verifier;
    private final OtpChallengeConsumer consumer;
    private final RecoveredLoginIdDelivery recoveredIds;
    private final PasswordEncoder passwords;
    private final AuditRecorder audit;
    private final OtpPolicy policy;
    private final Validator validator;
    private final TransactionTemplate transaction;

    EmployeeRecovery(OtpChallengeRepository challenges, UserAccountRepository accounts, EmployeeRepository employees,
                     AuthenticationEmailResolver emails, OtpAbuseProtection abuse, OtpChallengeIssuer issuer,
                     OtpChallengeRotator rotator, OtpIssuanceDelivery delivery, LoginOtpPolicyResolver policies,
                     OtpActiveCache cache, OtpChallengeVerifier verifier, OtpChallengeConsumer consumer,
                     RecoveredLoginIdDelivery recoveredIds, PasswordEncoder passwords, AuditRecorder audit,
                     Validator validator, PlatformTransactionManager transactions) {
        this.challenges = challenges;
        this.accounts = accounts;
        this.employees = employees;
        this.emails = emails;
        this.abuse = abuse;
        this.issuer = issuer;
        this.rotator = rotator;
        this.delivery = delivery;
        this.cache = cache;
        this.verifier = verifier;
        this.consumer = consumer;
        this.recoveredIds = recoveredIds;
        this.passwords = passwords;
        this.audit = audit;
        this.policy = policies.resolve(UserRole.ADMIN);
        this.validator = validator;
        this.transaction = new TransactionTemplate(transactions);
        if (!policy.equals(new OtpPolicy(8, Duration.ofSeconds(180), 3, Duration.ofSeconds(60), Duration.ofSeconds(60)))) {
            throw new IllegalArgumentException("Employee recovery requires the approved employee OTP policy");
        }
    }

    public Challenge forgotUserId(String email, String trustedIp) {
        requireSafeIdentifier(email);
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty() || normalized.length() > 254
                || normalized.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))
                || !validator.validate(new EmailAddress(normalized)).isEmpty()) {
            throw invalidInput();
        }
        return initiate(OtpPurpose.EMPLOYEE_FORGOT_USER_ID, normalized, trustedIp);
    }

    public Challenge forgotPassword(String loginId, String trustedIp) {
        requireSafeIdentifier(loginId);
        String normalized;
        try {
            normalized = UserAccount.normalizeLoginId(loginId);
        } catch (IllegalArgumentException invalid) {
            throw invalidInput();
        }
        return initiate(OtpPurpose.EMPLOYEE_FORGOT_PASSWORD, normalized, trustedIp);
    }

    private Challenge initiate(OtpPurpose purpose, String identifier, String ip) {
        requireStandaloneTransaction();
        var request = OtpRequestContext.fromTrustedIp(ip);
        var identity = abuse.bindRecovery(purpose, identifier);
        try {
            abuse.admitEmployeeRecoveryIssue(identity, request);
            UUID ownerId = (purpose == OtpPurpose.EMPLOYEE_FORGOT_USER_ID
                    ? employees.findAccountIdByNormalizedEmail(identifier) : accounts.findEmployeeAccountIdByLoginId(identifier))
                    .orElse(null);
            if (ownerId != null) {
                abuse.issueEmployee(ownerId, null, request);
            }
            IssuanceResult result = transaction.execute(status -> {
                challenges.acquireRecoveryIdentityLock(identity.lockKey());
                UserAccount owner = lockAccount(ownerId);
                RecoveryDestination destination = emails.resolveEmployeeRecovery(owner).orElse(null);
                var candidates = challenges.findUnexpiredRecoveryIdentityForUpdate(purpose.name(), identity.digest(),
                        issuer.currentTime());
                Instant now = issuer.currentTime();
                boolean real = destination != null && destination.isCurrentAt(now)
                        && identifier.equals(identifier(purpose, owner, destination));
                var existing = singleActiveChallenge(candidates.stream().filter(challenge ->
                        real ? matches(challenge, owner, destination, identity) : challenge.isSynthetic()).toList(), now);
                if (existing != null) {
                    return IssuanceResult.reused(existing, policy, now);
                }
                return real ? issuer.createRealChallengeWithContext(owner, purpose, destination.email(),
                        binding(identity, owner, destination), policy, now)
                        : issuer.createSyntheticChallenge(purpose, identity, policy, now);
            });
            return deliver(result, ownerId, identity, false);
        } catch (DataAccessException | TransactionException unavailable) {
            throw RecoveryOtpIssuer.recoveryUnavailable();
        }
    }

    public Challenge resend(UUID reference, String trustedIp) {
        requireStandaloneTransaction();
        OtpVerificationContract.requireReference(reference);
        var request = OtpRequestContext.fromTrustedIp(trustedIp);
        try {
            abuse.admitEmployeeRecoveryResend(reference, request);
            Hint hint = hint(reference);
            abuse.employeeRecoveryIdentity(Scope.RESEND_IDENTITY, hint.identity(), hint.ownerId());
            IssuanceResult result = transaction.execute(status -> {
                challenges.acquireRecoveryIdentityLock(hint.identity().lockKey());
                var owner = lockAccount(hint.ownerId());
                var challenge = lockChallenge(reference, hint);
                Instant now = issuer.currentTime();
                if (challenge.getStatus() != OtpChallengeStatus.PENDING || challenge.isExpiredAt(now)
                        || challenge.getAttemptCount() >= policy.maxAttempts()) {
                    throw invalidChallenge();
                }
                if (challenge.isSynthetic()) {
                    return rotator.reuseOrRotateSyntheticChallenge(challenge, policy, now, reference);
                }
                var destination = emails.resolveEmployeeRecovery(owner).orElse(null);
                now = issuer.currentTime();
                if (challenge.isExpiredAt(now)) {
                    throw invalidChallenge();
                }
                return destination != null && destination.isCurrentAt(now)
                        && matches(challenge, owner, destination, hint.identity())
                        ? rotator.reuseOrRotateRealChallenge(challenge, destination.email(), policy, now, reference)
                        : IssuanceResult.reused(challenge, policy, now);
            });
            return deliver(result, hint.ownerId(), hint.identity(), true);
        } catch (DataAccessException | TransactionException unavailable) {
            throw RecoveryOtpIssuer.recoveryUnavailable();
        }
    }

    public void verify(UUID reference, String code, String trustedIp) {
        requireStandaloneTransaction();
        OtpVerificationContract.requireReference(reference);
        OtpVerificationContract.validateCode(code);
        if (code.length() != policy.length()) {
            throw invalidInput();
        }
        var request = OtpRequestContext.fromTrustedIp(trustedIp);
        try {
            abuse.admitEmployeeRecoveryVerification(reference, request);
            Hint hint = hint(reference);
            abuse.employeeRecoveryIdentity(Scope.VERIFY_IDENTITY, hint.identity(), hint.ownerId());
            long started = System.nanoTime();
            var cached = cache.evaluate(reference, hint.purpose(), code);
            var result = transaction.execute(status -> {
                challenges.acquireRecoveryIdentityLock(hint.identity().lockKey());
                var owner = lockAccount(hint.ownerId());
                var challenge = lockChallenge(reference, hint);
                if (challenge.getStatus() != OtpChallengeStatus.PENDING) {
                    throw invalidChallenge();
                }
                var destination = emails.resolveEmployeeRecovery(owner).orElse(null);
                Instant now = issuer.currentTime();
                boolean current = destination != null && destination.isCurrentAt(now)
                        && matches(challenge, owner, destination, hint.identity());
                var verified = verifier.verifyLockedPendingAt(challenge, code, policy, cached, current, started, now);
                if (verified.outcome() == OtpVerificationOutcome.VERIFIED
                        && hint.purpose() == OtpPurpose.EMPLOYEE_FORGOT_USER_ID) {
                    consumer.consumeVerifiedRecovery(challenge, hint.ownerId(), hint.purpose());
                    if (!destination.isCurrentAt(issuer.currentTime())) {
                        throw invalidChallenge();
                    }
                    recoveredIds.enqueue(challenge.getId(), owner.getId(), owner.getAuthRevision(),
                            challenge.getVerifiedAt(), challenge.getExpiresAt());
                    audit.recordSystemEvent("RECOVERED_LOGIN_ID_EMAIL_REQUESTED", "OTP_CHALLENGE",
                            challenge.getId().toString());
                }
                return verified;
            });
            verifier.afterVerification(result, reference, started);
            if (result.outcome() != OtpVerificationOutcome.VERIFIED) {
                throw invalidChallenge();
            }
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw invalidChallenge();
        } catch (DataAccessException | TransactionException unavailable) {
            throw RecoveryOtpIssuer.recoveryUnavailable();
        }
    }

    public void resetPassword(UUID reference, String newPassword, String trustedIp) {
        requireStandaloneTransaction();
        OtpVerificationContract.requireReference(reference);
        EmployeePasswordValidator.requireValid(newPassword);
        var request = OtpRequestContext.fromTrustedIp(trustedIp);
        try {
            abuse.admitEmployeeRecoveryReset(reference, request);
            Hint hint = hint(reference);
            abuse.employeeRecoveryIdentity(Scope.PROTECTED_SUBMISSION_IDENTITY, hint.identity(), hint.ownerId());
            if (hint.purpose() != OtpPurpose.EMPLOYEE_FORGOT_PASSWORD || hint.ownerId() == null) {
                throw invalidChallenge();
            }
            transaction.executeWithoutResult(status -> reset(reference, hint, null));
            String hash = passwords.encode(newPassword);
            transaction.executeWithoutResult(status -> reset(reference, hint, hash));
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw invalidChallenge();
        } catch (DataAccessException | TransactionException unavailable) {
            throw RecoveryOtpIssuer.recoveryUnavailable();
        }
    }

    private void reset(UUID reference, Hint hint, String passwordHash) {
        challenges.acquireRecoveryIdentityLock(hint.identity().lockKey());
        var owner = lockAccount(hint.ownerId());
        var challenge = lockChallenge(reference, hint);
        var destination = emails.resolveEmployeeRecovery(owner).orElseThrow(EmployeeRecovery::invalidChallenge);
        if (!matches(challenge, owner, destination, hint.identity())) {
            throw invalidChallenge();
        }
        Instant now = consumer.requireVerifiedRecovery(challenge, hint.ownerId(), hint.purpose());
        if (!destination.isCurrentAt(now)) {
            throw invalidChallenge();
        }
        if (passwordHash != null) {
            consumer.consumeVerifiedRecovery(challenge, hint.ownerId(), hint.purpose());
            now = issuer.currentTime();
            if (!destination.isCurrentAt(now)) {
                throw invalidChallenge();
            }
            owner.replaceEmployeePasswordHash(passwordHash, now);
            accounts.saveAndFlush(owner);
            audit.recordActorOutcome(owner.getId(), owner.getRole().name(), null, "EMPLOYEE_PASSWORD_RESET",
                    "USER_ACCOUNT", owner.getId().toString(),
                AuditCommunication.user(NotificationType.PASSWORD_CHANGED, owner.getId(), owner.getId()));
        }
    }

    private Challenge deliver(IssuanceResult result, UUID ownerId, OtpRecoveryIdentity identity, boolean resend) {
        var issued = result.issued();
        try {
            delivery.complete(issued, result.snapshot(), () -> {
                var current = transaction.execute(status -> {
                    challenges.acquireRecoveryIdentityLock(identity.lockKey());
                    var owner = lockAccount(ownerId);
                    var challenge = challenges.findByChallengeReferenceForUpdate(issued.challengeReference()).orElse(null);
                    var destination = emails.resolveEmployeeRecovery(owner).orElse(null);
                    Instant now = issuer.currentTime();
                    return destination != null && destination.isCurrentAt(now) && challenge != null
                            && matches(challenge, owner, destination, identity)
                            && challenge.getStatus() == OtpChallengeStatus.PENDING && !challenge.isExpiredAt(now)
                            && challenge.getAttemptCount() < policy.maxAttempts()
                            && OtpActiveCache.Snapshot.from(challenge).equals(result.snapshot());
                });
                if (!Boolean.TRUE.equals(current)) {
                    throw new SupersededDelivery();
                }
            });
        } catch (SupersededDelivery | EmailDeliveryException suppressed) {
            // A committed neutral response also covers stale challenges and SMTP failure.
        } catch (DataAccessException | TransactionException unavailable) {
            RecoveryOtpIssuer.recoveryUnavailable();
        }
        return new Challenge("VERIFICATION_REQUIRED", issued.challengeReference(), issued.expiresAt(),
                resend ? issued.resendTiming() : issued.timing());
    }

    private UserAccount lockAccount(UUID ownerId) {
        return ownerId == null ? null : accounts.findByIdForUpdate(ownerId).orElse(null);
    }

    private Hint hint(UUID reference) {
        var challenge = challenges.findByChallengeReference(reference).filter(row -> row.getPurpose().isEmployeeRecovery())
                .orElseThrow(EmployeeRecovery::invalidChallenge);
        var identity = OtpRecoveryIdentity.fromContextPayload(challenge.getContextPayload())
                .orElseThrow(EmployeeRecovery::invalidChallenge);
        return new Hint(challenge.getPurpose(), ownerId(challenge), identity);
    }

    private OtpChallenge lockChallenge(UUID reference, Hint hint) {
        return challenges.findByChallengeReferenceForUpdate(reference)
                .filter(row -> row.getPurpose() == hint.purpose() && Objects.equals(ownerId(row), hint.ownerId())
                        && OtpRecoveryIdentity.fromContextPayload(row.getContextPayload()).filter(hint.identity()::equals).isPresent())
                .orElseThrow(EmployeeRecovery::invalidChallenge);
    }

    private boolean matches(OtpChallenge challenge, UserAccount owner, RecoveryDestination destination,
                            OtpRecoveryIdentity identity) {
        var context = challenge.getContextPayload();
        if (!challenge.getPurpose().isEmployeeRecovery() || !owner.getId().equals(ownerId(challenge))
                || !destination.email().equals(challenge.getTargetEmail()) || context == null || context.size() != 6
                || !Integer.valueOf(1).equals(context.get("recoveryBindingVersion"))
                || !owner.getRole().name().equals(context.get("role"))
                || !destination.employeeId().toString().equals(context.get("employeeId"))) {
            return false;
        }
        var revision = context.get("authRevision");
        return (revision instanceof Long || revision instanceof Integer)
                && ((Number) revision).longValue() == owner.getAuthRevision()
                && OtpRecoveryIdentity.fromContextPayload(context).filter(identity::equals).isPresent()
                && identity.equals(abuse.bindRecovery(challenge.getPurpose(),
                        identifier(challenge.getPurpose(), owner, destination)));
    }

    static Map<String, Object> binding(OtpRecoveryIdentity identity, UserAccount owner, RecoveryDestination destination) {
        var context = new HashMap<>(identity.toContextPayload());
        context.put("recoveryBindingVersion", 1);
        context.put("authRevision", owner.getAuthRevision());
        context.put("role", owner.getRole().name());
        context.put("employeeId", destination.employeeId().toString());
        return Map.copyOf(context);
    }

    private static String identifier(OtpPurpose purpose, UserAccount owner, RecoveryDestination destination) {
        return purpose == OtpPurpose.EMPLOYEE_FORGOT_USER_ID ? destination.email() : owner.getLoginId();
    }

    private static UUID ownerId(OtpChallenge challenge) {
        return challenge.getUserAccount() == null ? null : challenge.getUserAccount().getId();
    }

    private static void requireSafeIdentifier(String input) {
        if (input == null || input.length() > 4096 || input.chars().anyMatch(Character::isISOControl)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(input)) {
            throw invalidInput();
        }
    }

    private static ApexBankException invalidInput() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid recovery request.");
    }

    private static ApexBankException invalidChallenge() {
        return OtpVerificationContract.rejected(OtpVerificationOutcome.INVALID_CHALLENGE);
    }

    public record Challenge(String status, UUID challengeId, Instant expiresAt, @JsonUnwrapped OtpChallengeTiming timing) {
        @Override public String toString() { return "EmployeeRecoveryChallenge[REDACTED]"; }
    }

    private record Hint(OtpPurpose purpose, UUID ownerId, OtpRecoveryIdentity identity) {
        @Override public String toString() { return "EmployeeRecoveryHint[REDACTED]"; }
    }

    private record EmailAddress(@Email String value) {
        @Override public String toString() { return "RecoveryEmail[REDACTED]"; }
    }

    private static final class SupersededDelivery extends RuntimeException {}
}
