package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver.Destination;
import com.apexbank.modules.auth.application.identity.EmployeePasswordValidator;
import com.apexbank.modules.auth.application.login.EmployeeCurrentPasswordVerification;
import com.apexbank.modules.auth.application.login.EmployeeCurrentPasswordVerification.Evidence;
import com.apexbank.modules.auth.application.identity.CustomerPasswordValidator;
import com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.IssuanceResult;
import com.apexbank.modules.auth.domain.identity.AuthenticationPasswordHash;
import com.apexbank.modules.auth.domain.identity.AuthenticationPasswordInput;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.ManagerReactivationStore;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.notification.NotificationType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"apexbank.auth.otp.enabled", "apexbank.auth.jwt.enabled"}, havingValue = "true")
public class PasswordChangeOperations {
    private static final List<OtpChallengeStatus> ACTIVE = List.of(OtpChallengeStatus.PENDING, OtpChallengeStatus.VERIFIED);
    private final UserAccountRepository accounts;
    private final ManagerReactivationStore reactivation;
    private final OtpChallengeRepository challenges;
    private final AuthenticationEmailResolver emails;
    private final PasswordEncoder encoder;
    private final HmacOtpCodeHasher hasher;
    private final OtpAbuseProtection abuse;
    private final OtpPolicyResolver policies;
    private final LoginOtpPolicyResolver employeePolicies;
    private final ObjectProvider<EmployeeCurrentPasswordVerification> employeePasswords;
    private final OtpChallengeVerifier verifier;
    private final OtpChallengeIssuer issuer;
    private final OtpChallengeRotator rotator;
    private final OtpIssuanceDelivery delivery;
    private final OtpActiveCache cache;
    private final OtpChallengeConsumer consumer;
    private final AuditRecorder audit;
    private final TransactionTemplate transaction;

    PasswordChangeOperations(UserAccountRepository accounts, OtpChallengeRepository challenges,
                             AuthenticationEmailResolver emails, PasswordEncoder encoder, HmacOtpCodeHasher hasher,
                             OtpAbuseProtection abuse, OtpPolicyResolver policies, OtpChallengeIssuer issuer,
                             OtpChallengeRotator rotator, OtpIssuanceDelivery delivery, OtpActiveCache cache,
                             OtpChallengeConsumer consumer, AuditRecorder audit, PlatformTransactionManager transactions,
                             LoginOtpPolicyResolver employeePolicies,
                             ObjectProvider<EmployeeCurrentPasswordVerification> employeePasswords,
                             OtpChallengeVerifier verifier, ManagerReactivationStore reactivation) {
        this.accounts = accounts;
        this.reactivation = reactivation;
        this.challenges = challenges;
        this.emails = emails;
        this.encoder = encoder;
        this.hasher = hasher;
        this.abuse = abuse;
        this.policies = policies;
        this.employeePolicies = employeePolicies;
        this.employeePasswords = employeePasswords;
        this.verifier = verifier;
        this.issuer = issuer;
        this.rotator = rotator;
        this.delivery = delivery;
        this.cache = cache;
        this.consumer = consumer;
        this.audit = audit;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Optional<Challenge> change(UUID ownerId, String currentPassword, String newPassword, UUID reference,
                                      String trustedIp) {
        return change(ownerId, UserRole.CUSTOMER, currentPassword, newPassword, reference, trustedIp, null);
    }

    public Optional<Challenge> changeEmployee(AuthenticatedIdentity actor, String currentPassword, String newPassword,
                                              UUID reference, String trustedIp) {
        UserRole role = employeeRole(actor);
        return change(actor.userId(), role, currentPassword, newPassword, reference, trustedIp,
                actor.managerAccessGeneration());
    }

    public Challenge verifyEmployee(AuthenticatedIdentity actor, UUID reference, String code, String trustedIp) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        UserRole role = employeeRole(actor);
        OtpVerificationContract.requireReference(reference);
        OtpVerificationContract.validateCode(code);
        UUID owner = actor.userId();
        var context = OtpChallengeApplicationService.requestContext(trustedIp);
        try {
            abuse.admitEmployeeVerification(reference, context);
            abuse.verifyEmployee(owner);
            OtpPolicy policy = employeePolicies.resolve(role);
            long started = System.nanoTime();
            var cached = cache.evaluate(reference, OtpPurpose.EMPLOYEE_CHANGE_PASSWORD, code);
            var result = transaction.execute(status -> {
                var locked = lockEligible(owner, role);
                requireAccessGeneration(locked, actor.managerAccessGeneration());
                var challenge = challenges.findByChallengeReferenceForUpdate(reference)
                        .filter(row -> matches(row, locked) && row.getStatus() == OtpChallengeStatus.PENDING)
                        .orElseThrow(PasswordChangeOperations::invalidChallenge);
                return verifier.verifyLockedPending(challenge, code, policy, cached, true, started);
            });
            verifier.afterVerification(result, reference, started);
            if (result.outcome() != OtpVerificationOutcome.VERIFIED) {
                throw OtpVerificationContract.rejected(result.outcome());
            }
            return new Challenge("VERIFIED", reference, result.verifiedChallenge().expiresAt(), result.verifiedChallenge().timing());
        } catch (DataAccessException | TransactionException failure) {
            throw unavailable();
        }
    }

    private Optional<Challenge> change(UUID ownerId, UserRole role, String currentPassword, String newPassword,
                                       UUID reference, String trustedIp, UUID generation) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        if (ownerId == null) {
            throw denied();
        }
        var context = OtpChallengeApplicationService.requestContext(trustedIp);
        try {
            CredentialEvidence evidence = checkPassword(ownerId, role, currentPassword, newPassword, reference, context,
                    trustedIp, generation);
            if (reference == null) {
                return Optional.of(issue(ownerId, role, evidence, newPassword, context));
            }

            transaction.executeWithoutResult(status -> lockVerified(reference, lockEligible(ownerId, role, evidence), newPassword));
            String newHash = encoder.encode(newPassword);
            transaction.executeWithoutResult(status -> {
                var locked = lockEligible(ownerId, role, evidence);
                var challenge = lockVerified(reference, locked, newPassword);
                consumer.consumeVerifiedPasswordChange(challenge, ownerId, purpose(role));
                if (role.isEmployee()) {
                    locked.owner().replaceEmployeePasswordHash(newHash, issuer.currentTime());
                } else {
                    locked.owner().replaceCustomerPasswordHash(newHash, issuer.currentTime());
                }
                accounts.saveAndFlush(locked.owner());
                audit.recordActorOutcome(ownerId, role.name(), null, action(role), "USER_ACCOUNT", ownerId.toString(),
                AuditCommunication.user(NotificationType.PASSWORD_CHANGED, ownerId, ownerId));
            });
            log.atInfo().addKeyValue("event", action(role))
                    .addKeyValue("operation", "PASSWORD_CHANGE").addKeyValue("outcome", "SUCCEEDED")
                    .log("Password change committed");
            return Optional.empty();
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw OtpVerificationContract.rejected(rejected.reason() == OtpChallengeConsumer.Rejection.CHALLENGE_EXPIRED
                    ? OtpVerificationOutcome.CHALLENGE_EXPIRED : OtpVerificationOutcome.INVALID_CHALLENGE);
        } catch (DataAccessException | TransactionException | EmailDeliveryException failure) {
            throw unavailable();
        }
    }

    private CredentialEvidence checkPassword(UUID ownerId, UserRole role, String currentPassword, String newPassword,
                                            UUID reference, OtpRequestContext context, String trustedIp, UUID generation) {
        if (role.isEmployee()) {
            abuse.admitEmployeeSubmission(ownerId, context);
            EmployeePasswordValidator.requireValid(newPassword);
            var snapshot = transaction.execute(status -> {
                var locked = lockEligible(ownerId, role);
                requireAccessGeneration(locked, generation);
                return evidence(locked);
            });
            Evidence verified = employeePasswords.getObject().reverify(ownerId, role, snapshot.loginId(),
                    currentPassword, trustedIp);
            return snapshot.withEmployeeProof(verified);
        }
        abuse.admitPasswordChange(ownerId, reference, context);
        CustomerPasswordValidator.requireValid(newPassword);
        if (!AuthenticationPasswordInput.isSupported(currentPassword)) {
            throw currentPasswordInvalid();
        }
        var snapshot = transaction.execute(status -> evidence(lockEligible(ownerId, role)));
        if (!AuthenticationPasswordHash.supports(snapshot.hash()) || !encoder.matches(currentPassword, snapshot.hash())) {
            throw currentPasswordInvalid();
        }
        return snapshot;
    }

    private Challenge issue(UUID ownerId, UserRole role, CredentialEvidence evidence, String newPassword,
                            OtpRequestContext context) {
        OtpPurpose purpose = purpose(role);
        boolean employee = role.isEmployee();
        if (employee) {
            abuse.admitEmployeeIssue(context);
        } else {
            abuse.admitIssue(false, context);
        }
        OtpPolicy policy = employee ? employeePolicies.resolve(role) : policies.resolve();
        UUID rotationReference = issuer.plannedRotation(challenges.findByOwnerAndPurpose(ownerId, purpose, ACTIVE), policy);
        if (employee) {
            abuse.issueEmployee(ownerId, rotationReference, context);
        } else {
            abuse.issueOwned(ownerId, rotationReference, context);
        }

        var mutation = transaction.execute(status -> {
            var locked = lockEligible(ownerId, role, evidence);
            var candidates = challenges.findByOwnerAndPurposeForUpdate(ownerId, purpose, ACTIVE);
            Instant now = issuer.currentTime();
            var existing = OtpChallengeIssuer.singleActiveChallenge(candidates, now);
            if (existing != null && matches(existing, locked)) {
                if (matchesPassword(existing, locked, newPassword)) {
                    if (existing.getStatus() == OtpChallengeStatus.PENDING && existing.getAttemptCount() >= policy.maxAttempts()) {
                        throw OtpVerificationContract.rejected(OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED);
                    }
                    var result = existing.getStatus() == OtpChallengeStatus.PENDING
                            && existing.getChallengeReference().equals(rotationReference)
                            ? rotator.reuseOrRotateRealChallenge(existing, locked.destination().email(), policy, now, rotationReference)
                            : IssuanceResult.reused(existing, policy, now);
                    return new Issuance(result, null, employee && existing.getStatus() == OtpChallengeStatus.VERIFIED);
                }
                if (!employee) {
                    throw new ApexBankException("INVALID_CHALLENGE", HttpStatus.BAD_REQUEST,
                            "A password change for another requested password is already in progress.");
                }
            }
            // The employee partial unique index includes expired PENDING and VERIFIED rows.
            if (employee && existing == null && !candidates.isEmpty()) {
                existing = candidates.getFirst();
            }
            UUID stale = null;
            if (existing != null) {
                stale = existing.getChallengeReference();
                audit.recordSystemEvent("PASSWORD_CHANGE_CHALLENGE_INVALIDATED", "OTP_CHALLENGE", existing.getId().toString());
                challenges.delete(existing);
                challenges.flush();
            }
            UUID reference = UUID.randomUUID();
            var binding = employee
                    ? PasswordChangeChallengeState.employeeContext(locked.owner(), locked.destination(),
                        hasher.bindEmployeePasswordChange(employeeSubject(reference, locked), newPassword))
                    : PasswordChangeChallengeState.context(evidence.revision(),
                        hasher.bindPasswordChange(reference, ownerId, evidence.revision(), newPassword));
            var result = issuer.createRealChallengeWithContext(reference, locked.owner(), purpose, locked.destination().email(),
                    binding, policy, now);
            return new Issuance(result, stale, false);
        });

        if (mutation.staleReference() != null) {
            cache.invalidate(mutation.staleReference());
        }
        var result = mutation.result();
        var issued = delivery.complete(result.issued(), result.snapshot(), () -> {
            Boolean current = transaction.execute(status -> {
                var locked = lockEligible(ownerId, role, evidence);
                return challenges.findByChallengeReferenceForUpdate(result.issued().challengeReference())
                        .filter(row -> matches(row, locked))
                        .filter(row -> row.getStatus() == OtpChallengeStatus.PENDING && !row.isExpiredAt(issuer.currentTime()))
                        .map(OtpActiveCache.Snapshot::from).filter(result.snapshot()::equals).isPresent();
            });
            if (!Boolean.TRUE.equals(current)) {
                throw invalidChallenge();
            }
        });
        String status = mutation.verified() ? "VERIFIED" : "SECOND_FACTOR_REQUIRED";
        return new Challenge(status, issued.challengeReference(), issued.expiresAt(), issued.timing());
    }

    private OtpChallenge lockVerified(UUID reference, LockedIdentity locked, String newPassword) {
        var challenge = challenges.findByChallengeReferenceForUpdate(reference)
                .filter(row -> matches(row, locked))
                .filter(row -> matchesPassword(row, locked, newPassword))
                .orElseThrow(PasswordChangeOperations::invalidChallenge);
        consumer.requireVerifiedPasswordChange(challenge, locked.owner().getId(), purpose(locked.owner().getRole()));
        return challenge;
    }

    private static boolean matches(OtpChallenge challenge, LockedIdentity locked) {
        return locked.owner().getRole().isEmployee()
                ? PasswordChangeChallengeState.matchesEmployee(challenge, locked.owner(), locked.destination())
                : PasswordChangeChallengeState.matches(challenge, locked.owner(), locked.destination().email());
    }

    private boolean matchesPassword(OtpChallenge challenge, LockedIdentity locked, String newPassword) {
        var owner = locked.owner();
        String binding = PasswordChangeChallengeState.binding(challenge);
        return owner.getRole().isEmployee()
                ? hasher.matchesEmployeePasswordChange(employeeSubject(challenge.getChallengeReference(), locked), newPassword, binding)
                : hasher.matchesPasswordChange(challenge.getChallengeReference(), owner.getId(), owner.getAuthRevision(), newPassword, binding);
    }

    private static String employeeSubject(UUID reference, LockedIdentity locked) {
        return PasswordChangeChallengeState.employeeSubject(reference, locked.owner(), locked.destination());
    }

    private LockedIdentity lockEligible(UUID ownerId, UserRole role) {
        var owner = accounts.findByIdForUpdate(ownerId).filter(account -> account.getRole() == role)
                .orElseThrow(PasswordChangeOperations::denied);
        var destination = emails.resolveDestination(owner).orElseThrow(PasswordChangeOperations::denied);
        return new LockedIdentity(owner, destination);
    }

    private void requireAccessGeneration(LockedIdentity locked, UUID generation) {
        if (!reactivation.matchesAccessGeneration(locked.owner(), generation)) {
            throw denied();
        }
    }

    private LockedIdentity lockEligible(UUID ownerId, UserRole role, CredentialEvidence evidence) {
        var locked = lockEligible(ownerId, role);
        if (evidence.revision() != locked.owner().getAuthRevision()
                || !evidence.hash().equals(locked.owner().getPasswordHash())
                || !evidence.destination().equals(locked.destination())
                || (role.isEmployee() && !evidence.proof().matches(locked.owner()))) {
            throw invalidChallenge();
        }
        return locked;
    }

    private static CredentialEvidence evidence(LockedIdentity locked) {
        var owner = locked.owner();
        return new CredentialEvidence(owner.getAuthRevision(), owner.getPasswordHash(), owner.getLoginId(),
                locked.destination(), null);
    }

    private static UserRole employeeRole(AuthenticatedIdentity actor) {
        if (actor == null || actor.userId() == null) {
            throw denied();
        }
        return switch (actor.role()) {
            case "MANAGER" -> UserRole.MANAGER;
            case "ADMIN" -> UserRole.ADMIN;
            case null, default -> throw denied();
        };
    }

    private static OtpPurpose purpose(UserRole role) {
        return role.isEmployee() ? OtpPurpose.EMPLOYEE_CHANGE_PASSWORD : OtpPurpose.CHANGE_PASSWORD;
    }

    private static String action(UserRole role) {
        return role.isEmployee() ? "EMPLOYEE_PASSWORD_CHANGED" : "CUSTOMER_PASSWORD_CHANGED";
    }

    private static ApexBankException unavailable() {
        log.atError().addKeyValue("event", "PASSWORD_CHANGE_UNAVAILABLE")
                .addKeyValue("operation", "PASSWORD_CHANGE").addKeyValue("outcome", "FAILED")
                .log("Password change temporarily unavailable");
        return new ApexBankException("PASSWORD_CHANGE_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Password change is temporarily unavailable.");
    }

    private static ApexBankException denied() {
        return new ApexBankException("ACCESS_DENIED", HttpStatus.FORBIDDEN, "Access denied.");
    }

    private static ApexBankException invalidChallenge() {
        return OtpVerificationContract.rejected(OtpVerificationOutcome.INVALID_CHALLENGE);
    }

    private static ApexBankException currentPasswordInvalid() {
        return new ApexBankException("CURRENT_PASSWORD_INVALID", HttpStatus.BAD_REQUEST,
                "The current password is invalid.");
    }

    private record LockedIdentity(UserAccount owner, Destination destination) {
        @Override public String toString() { return "PasswordChangeIdentity[REDACTED]"; }
    }

    private record CredentialEvidence(long revision, String hash, String loginId, Destination destination, Evidence proof) {
        CredentialEvidence withEmployeeProof(Evidence credential) {
            return new CredentialEvidence(revision, hash, loginId, destination, credential);
        }
        @Override public String toString() { return "PasswordChangeEvidence[REDACTED]"; }
    }

    private record Issuance(IssuanceResult result, UUID staleReference, boolean verified) {
        @Override public String toString() { return "PasswordChangeIssuance[REDACTED]"; }
    }

    public record Challenge(String status, UUID challengeId, Instant expiresAt, @JsonUnwrapped OtpChallengeTiming timing) {
        @Override public String toString() { return "PasswordChangeChallenge[REDACTED]"; }
    }
}
