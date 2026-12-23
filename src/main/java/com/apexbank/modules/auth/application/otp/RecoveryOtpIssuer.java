package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.IssuanceResult;
import com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.IssuedChallenge;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.exception.ApexBankException;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import static com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.requireStandaloneTransaction;
import static com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.singleActiveChallenge;

@Slf4j
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.otp.enabled", havingValue = "true")
public class RecoveryOtpIssuer {
    private static final List<OtpChallengeStatus> ACTIVE_STATES =
            List.of(OtpChallengeStatus.PENDING, OtpChallengeStatus.VERIFIED);

    private final OtpChallengeRepository repository;
    private final UserAccountRepository userAccountRepository;
    private final OtpAbuseProtection abuseProtection;
    private final OtpPolicyResolver policyResolver;
    private final OtpChallengeIssuer factory;
    private final OtpChallengeRotator rotator;
    private final Validator validator;
    private final TransactionTemplate transaction;
    private final CustomerIdentityService customers;
    private final AuthenticationEmailResolver emailResolver;
    private final OtpIssuanceDelivery delivery;
    private final RecoveryPasswordReset passwordReset;

    RecoveryOtpIssuer(OtpChallengeRepository repository, UserAccountRepository userAccountRepository,
                      OtpAbuseProtection abuseProtection, OtpPolicyResolver policyResolver,
                      OtpChallengeIssuer factory, OtpChallengeRotator rotator, Validator validator,
                      PlatformTransactionManager transactionManager,
                      CustomerIdentityService customers, AuthenticationEmailResolver emailResolver,
                      OtpIssuanceDelivery delivery, RecoveryPasswordReset passwordReset) {
        this.repository = repository;
        this.userAccountRepository = userAccountRepository;
        this.abuseProtection = abuseProtection;
        this.policyResolver = policyResolver;
        this.factory = factory;
        this.rotator = rotator;
        this.validator = validator;
        this.customers = customers;
        this.emailResolver = emailResolver;
        this.delivery = delivery;
        this.passwordReset = passwordReset;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Challenge initiateCustomer(OtpPurpose purpose, String normalizedIdentifier, String trustedIp) {
        requireStandaloneTransaction();
        requireRecoveryPurpose(purpose);
        var context = publicContext(trustedIp);
        try {
            abuseProtection.admitIssue(true, context);
            var identity = abuseProtection.bindRecovery(purpose, normalizedIdentifier);
            abuseProtection.issueRecovery(identity, null, context);
            var policy = policyResolver.resolve();
            Mutation mutation = transaction.execute(status -> {
                lockRecoveryIdentity(identity);
                UserAccount owner = lockCandidate(purpose, normalizedIdentifier);
                String email = resolveCustomerEmail(owner);
                if (email != null && !normalizedIdentifier.equals(
                        purpose == OtpPurpose.FORGOT_USER_ID ? email : owner.getLoginId())) {
                    email = null;
                }

                // Use a common query for real and synthetic subjects. Old revisions are
                // retained for cleanup, but cannot block a new challenge for the current revision.
                var candidates = repository.findUnexpiredRecoveryIdentityForUpdate(
                        purpose.name(), identity.digest(), factory.currentTime());
                var now = factory.currentTime();
                String currentEmail = email;
                var existing = singleActiveChallenge(candidates.stream()
                        .filter(challenge -> hasIdentity(challenge, identity))
                        .filter(challenge -> currentEmail == null ? challenge.isSynthetic()
                                : RecoveryChallengeState.matches(challenge, owner, currentEmail)).toList(), now);

                if (existing != null) {
                    return new Mutation(IssuanceResult.reused(existing, policy, now), null);
                }
                if (email == null) {
                    return new Mutation(factory.createSyntheticChallenge(purpose, identity, policy, now), null);
                }
                var issued = factory.createRealChallengeWithContext(owner, purpose, email,
                        RecoveryChallengeState.context(identity, owner), policy, now);
                return new Mutation(issued, owner.getId());
            });
            return finishPublic(mutation, false);
        } catch (DataAccessException | TransactionException unavailable) {
            throw recoveryUnavailable();
        }
    }

    public Challenge resendCustomer(UUID reference, String trustedIp) {
        requireStandaloneTransaction();
        OtpVerificationContract.requireReference(reference);
        var context = publicContext(trustedIp);
        try {
            abuseProtection.admitResend(true, context);
            var hint = repository.findByChallengeReference(reference)
                    .filter(challenge -> isRecoveryPurpose(challenge.getPurpose()))
                    .orElse(null);
            return resendAdmittedCustomer(reference, context, hint);
        } catch (DataAccessException | TransactionException unavailable) {
            throw recoveryUnavailable();
        }
    }

    public void resetCustomerPassword(UUID reference, String newPassword, String trustedIp) {
        passwordReset.reset(reference, newPassword, publicContext(trustedIp));
    }

    Challenge resendAdmittedCustomer(UUID reference, OtpRequestContext context, OtpChallenge hint) {
        var identity = hint == null ? null : OtpRecoveryIdentity.fromContextPayload(hint.getContextPayload())
                .orElse(null);
        if (identity == null) {
            abuseProtection.throttleInvalidResend(reference, context);
            throw invalidChallenge();
        }

        abuseProtection.resendRecovery(identity, reference, context);
        var policy = policyResolver.resolve();
        UUID ownerId = hint.getUserAccount() == null ? null : hint.getUserAccount().getId();
        Mutation mutation = transaction.execute(status -> {
            lockRecoveryIdentity(identity);
            var owner = ownerId == null ? null : userAccountRepository.findByIdForUpdate(ownerId).orElse(null);
            var email = resolveCustomerEmail(owner);
            var challenge = repository.findByChallengeReferenceForUpdate(reference)
                    .orElseThrow(RecoveryOtpIssuer::invalidChallenge);
            var now = factory.currentTime();
            if (challenge.getPurpose() != hint.getPurpose() || !hasIdentity(challenge, identity)
                    || challenge.isSynthetic() != (ownerId == null)
                    || (ownerId != null && !RecoveryChallengeState.isBound(challenge))
                    || (ownerId != null && (challenge.getUserAccount() == null
                    || !ownerId.equals(challenge.getUserAccount().getId())))
                    || challenge.getStatus() != OtpChallengeStatus.PENDING || challenge.isExpiredAt(now)
                    || challenge.getAttemptCount() >= policy.maxAttempts()) {
                throw invalidChallenge();
            }
            // A stale real challenge has no delivery side effect. Its metadata follows the
            // same public contract as a pending synthetic or cooldown-limited challenge.
            IssuanceResult result;
            if (ownerId == null) {
                result = rotator.reuseOrRotateSyntheticChallenge(challenge, policy, now, reference);
            } else if (RecoveryChallengeState.matches(challenge, owner, email, abuseProtection)) {
                result = rotator.reuseOrRotateRealChallenge(challenge, email, policy, now, reference);
            } else {
                result = IssuanceResult.reused(challenge, policy, now);
            }
            return new Mutation(result, ownerId);
        });
        return finishPublic(mutation, true);
    }

    private UserAccount lockCandidate(OtpPurpose purpose, String identifier) {
        var candidate = purpose == OtpPurpose.FORGOT_USER_ID
                ? customers.findUserAccountIdByPrimaryEmail(identifier)
                : userAccountRepository.findAccountIdByLoginId(identifier);
        return candidate.flatMap(userAccountRepository::findByIdForUpdate).orElse(null);
    }

    private String resolveCustomerEmail(UserAccount owner) {
        return owner != null && owner.getRole() == UserRole.CUSTOMER
                ? emailResolver.resolve(owner).orElse(null) : null;
    }

    private Challenge finishPublic(Mutation mutation, boolean resend) {
        var result = mutation.result();
        var issued = result.issued();
        try {
            delivery.complete(issued, result.snapshot(), () -> {
                var current = transaction.execute(status -> {
                    var owner = userAccountRepository.findByIdForUpdate(mutation.ownerId()).orElse(null);
                    var email = resolveCustomerEmail(owner);
                    var challenge = repository.findByChallengeReferenceForUpdate(issued.challengeReference())
                            .orElse(null);
                    return challenge != null && RecoveryChallengeState.matches(challenge, owner, email, abuseProtection)
                            && challenge.getStatus() == OtpChallengeStatus.PENDING
                            && !challenge.isExpiredAt(factory.currentTime())
                            && OtpActiveCache.Snapshot.from(challenge).equals(result.snapshot());
                });
                if (!Boolean.TRUE.equals(current)) {
                    throw new SupersededRecoveryDelivery();
                }
            });
        } catch (SupersededRecoveryDelivery superseded) {
            log.atInfo().addKeyValue("event", "RECOVERY_OTP_DELIVERY_SUPERSEDED")
                    .addKeyValue("outcome", "SUPPRESSED").log("Recovery OTP delivery no longer current");
        } catch (EmailDeliveryException unavailable) {
            // SMTP adapter records the failure. The already committed challenge remains usable for resend.
        } catch (DataAccessException | TransactionException unavailable) {
            log.atWarn().addKeyValue("event", "RECOVERY_OTP_DELIVERY_UNAVAILABLE")
                    .addKeyValue("outcome", "FAILED").log("Recovery OTP delivery temporarily unavailable");
        }
        return new Challenge(issued.challengeReference(), issued.expiresAt(), resend ? issued.resendTiming() : issued.timing());
    }

    private static boolean hasIdentity(OtpChallenge challenge, OtpRecoveryIdentity identity) {
        return OtpRecoveryIdentity.fromContextPayload(challenge.getContextPayload()).filter(identity::equals).isPresent();
    }

    private static OtpRequestContext publicContext(String ip) {
        try {
            return new OtpRequestContext(ip);
        } catch (IllegalArgumentException invalid) {
            throw new ApexBankException("OTP_CLIENT_IP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "OTP functionality is temporarily unavailable.");
        }
    }

    static ApexBankException recoveryUnavailable() {
        log.atError().addKeyValue("event", "RECOVERY_OTP_UNAVAILABLE")
                .addKeyValue("outcome", "FAILED").log("Recovery OTP processing temporarily unavailable");
        return new ApexBankException("RECOVERY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Recovery functionality is temporarily unavailable.");
    }

    private static ApexBankException invalidChallenge() {
        return OtpVerificationContract.rejected(OtpVerificationOutcome.INVALID_CHALLENGE);
    }

    private record Mutation(IssuanceResult result, UUID ownerId) {
        @Override public String toString() { return "RecoveryMutation[REDACTED]"; }
    }

    private static final class SupersededRecoveryDelivery extends RuntimeException { }

    public record Challenge(UUID challengeId, Instant expiresAt, OtpChallengeTiming timing) {
        @Override public String toString() { return "RecoveryChallenge[REDACTED]"; }
    }

    // Low-level recovery operations retain their existing internal contract.

    IssuedChallenge issueRecovery(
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

    IssuedChallenge issueSyntheticRecovery(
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

        UUID rotationReference = factory.plannedRotation(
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

            Instant now = factory.currentTime();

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
                    ? factory.createSyntheticChallenge(
                            purpose, identity, policy, now)
                    : createRealChallenge(
                            owner, purpose, email,
                            identity, policy, now);
        });

        return factory.completeIssuance(result);
    }

    IssuedChallenge resendRecovery(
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

    IssuedChallenge resendSyntheticRecovery(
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

            Instant now = factory.currentTime();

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

        return factory.completeIssuance(result);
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
        repository.acquireRecoveryIdentityLock(identity.lockKey());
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
                || RecoveryChallengeState.isBound(challenge)
                || challenge.getPurpose() != purpose
                || OtpRecoveryIdentity.fromContextPayload(
                        challenge.getContextPayload())
                        .filter(identity::equals)
                        .isEmpty()) {

            throw new IllegalStateException(
                    "Invalid OTP challenge");
        }
    }

    private IssuanceResult createRealChallenge(
            UserAccount owner,
            OtpPurpose purpose,
            String email,
            OtpRecoveryIdentity identity,
            OtpPolicy policy,
            Instant now
    ) {
        return factory.createRealChallengeWithContext(owner, purpose, email,
                identity == null ? null : identity.toContextPayload(), policy, now);
    }

    private static void requireRecoveryPurpose(
            OtpPurpose purpose
    ) {
        if (!isRecoveryPurpose(purpose)) {
            throw new IllegalArgumentException(
                    "Unsupported OTP recovery purpose"
            );
        }
    }

    private static boolean isRecoveryPurpose(OtpPurpose purpose) {
        return purpose == OtpPurpose.FORGOT_USER_ID || purpose == OtpPurpose.FORGOT_PASSWORD;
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

    private record EmailAddress(@Email String value) { }
}
