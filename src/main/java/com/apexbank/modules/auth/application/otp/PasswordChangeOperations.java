package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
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
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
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
@ConditionalOnProperty(name = {"apexbank.auth.otp.enabled", "apexbank.auth.jwt.enabled",
        "apexbank.auth.password-change.http-enabled"}, havingValue = "true")
public class PasswordChangeOperations {
    private static final OtpPurpose PURPOSE = OtpPurpose.CHANGE_PASSWORD;
    private static final List<OtpChallengeStatus> ACTIVE = List.of(OtpChallengeStatus.PENDING, OtpChallengeStatus.VERIFIED);
    private final UserAccountRepository accounts;
    private final OtpChallengeRepository challenges;
    private final AuthenticationEmailResolver emails;
    private final PasswordEncoder encoder;
    private final HmacOtpCodeHasher hasher;
    private final OtpAbuseProtection abuse;
    private final OtpPolicyResolver policies;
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
                             OtpChallengeConsumer consumer, AuditRecorder audit, PlatformTransactionManager transactions) {
        this.accounts = accounts;
        this.challenges = challenges;
        this.emails = emails;
        this.encoder = encoder;
        this.hasher = hasher;
        this.abuse = abuse;
        this.policies = policies;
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
        OtpChallengeIssuer.requireStandaloneTransaction();
        if (ownerId == null) {
            throw denied();
        }
        var context = OtpChallengeApplicationService.requestContext(trustedIp);
        try {
            abuse.admitPasswordChange(ownerId, reference, context);
            CustomerPasswordValidator.requireValid(newPassword);
            if (!AuthenticationPasswordInput.isSupported(currentPassword)) {
                throw currentPasswordInvalid();
            }
            var evidence = transaction.execute(status -> {
                var locked = lockEligible(ownerId);
                return new CredentialEvidence(locked.owner().getAuthRevision(), locked.owner().getPasswordHash(),
                        locked.email());
            });
            if (!AuthenticationPasswordHash.supports(evidence.hash()) || !encoder.matches(currentPassword, evidence.hash())) {
                throw currentPasswordInvalid();
            }

            if (reference == null) {
                return Optional.of(issue(ownerId, evidence, newPassword, context));
            }

            transaction.executeWithoutResult(status -> {
                var locked = lockEligible(ownerId, evidence);
                lockVerified(reference, locked, newPassword);
            });
            String newHash = encoder.encode(newPassword);
            transaction.executeWithoutResult(status -> {
                var locked = lockEligible(ownerId, evidence);
                var challenge = lockVerified(reference, locked, newPassword);
                consumer.consumeVerifiedPasswordChange(challenge, ownerId);
                locked.owner().replaceCustomerPasswordHash(newHash, issuer.currentTime());
                accounts.saveAndFlush(locked.owner());
                audit.recordActorEvent(ownerId, UserRole.CUSTOMER.name(), null, "CUSTOMER_PASSWORD_CHANGED",
                        "USER_ACCOUNT", ownerId.toString());
            });
            log.atInfo().addKeyValue("event", "CUSTOMER_PASSWORD_CHANGED")
                    .addKeyValue("operation", "PASSWORD_CHANGE").addKeyValue("outcome", "SUCCEEDED")
                    .log("Customer password change committed");
            return Optional.empty();
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw OtpVerificationContract.rejected(rejected.reason() == OtpChallengeConsumer.Rejection.CHALLENGE_EXPIRED
                    ? OtpVerificationOutcome.CHALLENGE_EXPIRED : OtpVerificationOutcome.INVALID_CHALLENGE);
        } catch (DataAccessException | TransactionException | EmailDeliveryException unavailable) {
            log.atError().addKeyValue("event", "PASSWORD_CHANGE_UNAVAILABLE")
                    .addKeyValue("operation", "PASSWORD_CHANGE").addKeyValue("outcome", "FAILED")
                    .log("Password change temporarily unavailable");
            throw new ApexBankException("PASSWORD_CHANGE_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Password change is temporarily unavailable.");
        }
    }

    private Challenge issue(UUID ownerId, CredentialEvidence evidence, String newPassword, OtpRequestContext context) {
        abuse.admitIssue(false, context);
        OtpPolicy policy = policies.resolve();
        UUID rotationReference = issuer.plannedRotation(challenges.findByOwnerAndPurpose(ownerId, PURPOSE, ACTIVE),
                policy);
        abuse.issueOwned(ownerId, rotationReference, context);

        var mutation = transaction.execute(status -> {
            var locked = lockEligible(ownerId, evidence);
            var candidates = challenges.findByOwnerAndPurposeForUpdate(ownerId, PURPOSE, ACTIVE);
            Instant now = issuer.currentTime();
            var existing = OtpChallengeIssuer.singleActiveChallenge(candidates, now);
            if (existing != null && PasswordChangeChallengeState.matches(existing, locked.owner(), locked.email())) {
                if (!matchesPassword(existing, locked.owner(), newPassword)) {
                    throw new ApexBankException("INVALID_CHALLENGE", HttpStatus.BAD_REQUEST,
                            "A password change for another requested password is already in progress.");
                }
                if (existing.getStatus() == OtpChallengeStatus.PENDING && existing.getAttemptCount() >= policy.maxAttempts()) {
                    throw OtpVerificationContract.rejected(OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED);
                }
                var result = existing.getStatus() == OtpChallengeStatus.PENDING
                        && existing.getChallengeReference().equals(rotationReference)
                        ? rotator.reuseOrRotateRealChallenge(existing, locked.email(), policy, now, rotationReference)
                        : IssuanceResult.reused(existing);
                return new Issuance(result, null);
            }
            UUID stale = null;
            if (existing != null) {
                stale = existing.getChallengeReference();
                audit.recordSystemEvent("PASSWORD_CHANGE_CHALLENGE_INVALIDATED", "OTP_CHALLENGE",
                        existing.getId().toString());
                challenges.delete(existing);
                challenges.flush();
            }
            UUID reference = UUID.randomUUID();
            String binding = hasher.bindPasswordChange(reference, ownerId, evidence.revision(), newPassword);
            var result = issuer.createRealChallengeWithContext(reference, locked.owner(), PURPOSE, locked.email(),
                    PasswordChangeChallengeState.context(evidence.revision(), binding), policy, now);
            return new Issuance(result, stale);
        });

        if (mutation.staleReference() != null) {
            cache.invalidate(mutation.staleReference());
        }
        var result = mutation.result();
        var issued = delivery.complete(result.issued(), result.snapshot(), () -> {
            Boolean current = transaction.execute(status -> {
                var locked = lockEligible(ownerId, evidence);
                return challenges.findByChallengeReferenceForUpdate(result.issued().challengeReference())
                        .filter(row -> PasswordChangeChallengeState.matches(row, locked.owner(), locked.email()))
                        .filter(row -> row.getStatus() == OtpChallengeStatus.PENDING
                                && !row.isExpiredAt(issuer.currentTime()))
                        .map(OtpActiveCache.Snapshot::from).filter(result.snapshot()::equals).isPresent();
            });
            if (!Boolean.TRUE.equals(current)) {
                throw invalidChallenge();
            }
        });
        return new Challenge("SECOND_FACTOR_REQUIRED", issued.challengeReference(), issued.expiresAt());
    }

    private OtpChallenge lockVerified(UUID reference, LockedCustomer locked, String newPassword) {
        var challenge = challenges.findByChallengeReferenceForUpdate(reference)
                .filter(row -> PasswordChangeChallengeState.matches(row, locked.owner(), locked.email()))
                .filter(row -> matchesPassword(row, locked.owner(), newPassword))
                .orElseThrow(PasswordChangeOperations::invalidChallenge);
        consumer.requireVerifiedPasswordChange(challenge, locked.owner().getId());
        return challenge;
    }

    private boolean matchesPassword(OtpChallenge challenge, UserAccount owner, String newPassword) {
        return hasher.matchesPasswordChange(challenge.getChallengeReference(), owner.getId(), owner.getAuthRevision(),
                newPassword, PasswordChangeChallengeState.binding(challenge));
    }

    private LockedCustomer lockEligible(UUID ownerId) {
        var owner = accounts.findByIdForUpdate(ownerId).filter(account -> account.getRole() == UserRole.CUSTOMER)
                .orElseThrow(PasswordChangeOperations::denied);
        return new LockedCustomer(owner, emails.resolve(owner).orElseThrow(PasswordChangeOperations::denied));
    }

    private LockedCustomer lockEligible(UUID ownerId, CredentialEvidence evidence) {
        var locked = lockEligible(ownerId);
        if (evidence.revision() != locked.owner().getAuthRevision()
                || !evidence.hash().equals(locked.owner().getPasswordHash())
                || !evidence.email().equals(locked.email())) {
            throw invalidChallenge();
        }
        return locked;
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

    private record LockedCustomer(UserAccount owner, String email) {
        @Override public String toString() { return "PasswordChangeCustomer[REDACTED]"; }
    }

    private record CredentialEvidence(long revision, String hash, String email) {
        @Override public String toString() { return "PasswordChangeEvidence[REDACTED]"; }
    }

    private record Issuance(IssuanceResult result, UUID staleReference) {
        @Override public String toString() { return "PasswordChangeIssuance[REDACTED]"; }
    }

    public record Challenge(String status, UUID challengeId, Instant expiresAt) {
        @Override public String toString() { return "PasswordChangeChallenge[REDACTED]"; }
    }
}
