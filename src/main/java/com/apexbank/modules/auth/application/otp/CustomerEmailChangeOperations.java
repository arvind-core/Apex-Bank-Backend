package com.apexbank.modules.auth.application.otp;

import static com.apexbank.modules.auth.application.otp.EmailChangeAccountAccess.authenticationUnavailable;
import static com.apexbank.modules.auth.application.otp.EmailChangeAccountAccess.customerActor;
import static com.apexbank.modules.auth.application.otp.EmailChangeAccountAccess.invalidChallenge;
import static com.apexbank.modules.auth.application.otp.EmailChangeAccountAccess.invalidEmail;
import static com.apexbank.modules.auth.domain.otp.OtpPurpose.CUSTOMER_EMAIL_CHANGE_CURRENT;
import static com.apexbank.modules.auth.domain.otp.OtpPurpose.CUSTOMER_EMAIL_CHANGE_NEW;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.EmailChangeAccountAccess.Owner;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService.VerificationResponse;
import com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.IssuanceResult;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.otp.enabled", havingValue = "true")
class CustomerEmailChangeOperations {
    private static final List<OtpChallengeStatus> ACTIVE = List.of(OtpChallengeStatus.PENDING, OtpChallengeStatus.VERIFIED);

    private final EmailChangeAccountAccess access;
    private final OtpChallengeRepository challenges;
    private final HmacOtpCodeHasher signer;
    private final OtpAbuseProtection abuse;
    private final OtpPolicyResolver policies;
    private final OtpChallengeIssuer issuer;
    private final OtpChallengeVerifier verifier;
    private final OtpChallengeConsumer consumer;
    private final OtpChallengeRotator rotator;
    private final OtpIssuanceDelivery delivery;
    private final OtpActiveCache cache;
    private final AuditRecorder audit;
    private final TransactionTemplate transaction;

    CustomerEmailChangeOperations(EmailChangeAccountAccess access, OtpChallengeRepository challenges,
            HmacOtpCodeHasher signer,
            OtpAbuseProtection abuse, OtpPolicyResolver policies, OtpChallengeIssuer issuer, OtpChallengeVerifier verifier,
            OtpChallengeConsumer consumer, OtpChallengeRotator rotator, OtpIssuanceDelivery delivery, OtpActiveCache cache,
            AuditRecorder audit, PlatformTransactionManager transactions) {
        this.access = access;
        this.challenges = challenges;
        this.signer = signer;
        this.abuse = abuse;
        this.policies = policies;
        this.issuer = issuer;
        this.verifier = verifier;
        this.consumer = consumer;
        this.rotator = rotator;
        this.delivery = delivery;
        this.cache = cache;
        this.audit = audit;
        transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    VerificationResponse start(AuthenticatedIdentity actor, String proposedEmail, String trustedIp) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        UUID ownerId = customerActor(actor).orElseThrow(EmailChangeAccountAccess::accessDenied);
        var context = OtpRequestContext.fromTrustedIp(trustedIp);
        try {
            abuse.admitIssue(false, context);
            abuse.issueOwned(ownerId, null, context);
            String target = access.normalize(proposedEmail);
            OtpPolicy policy = policies.resolve();
            var result = transaction.execute(status -> startLocked(access.lockCustomer(ownerId), target, policy));
            if (result.removedReference() != null) {
                cache.invalidate(result.removedReference());
            }
            return response(completeDelivery(ownerId, result.issuance()), result.purpose(), result.status());
        } catch (DataAccessException | TransactionException unavailable) {
            throw authenticationUnavailable();
        }
    }

    private StartResult startLocked(Owner owner, String target, OtpPolicy policy) {
        if (target.equals(owner.email())) {
            throw invalidEmail("The proposed email must differ from the current email.");
        }
        var existing = challenges.findActiveEmailChangeForUpdate(owner.id(), EmailChangeChallengeState.PURPOSES, ACTIVE)
                .orElse(null);
        Instant now = issuer.currentTime();
        UUID removedReference = null;
        if (existing != null) {
            if (!existing.isExpiredAt(now)) {
                var binding = access.readBinding(owner, existing);
                if (owner.matches(binding)) {
                    if (!binding.newEmail().equals(target)) {
                        throw new ApexBankException("CONCURRENT_PROFILE_CHANGE", HttpStatus.CONFLICT,
                                "A different primary email change is already in progress.");
                    }
                    if (existing.getStatus() == OtpChallengeStatus.PENDING) {
                        requireAttemptsRemaining(existing, policy);
                    }
                    access.requireAvailable(target);
                    return new StartResult(IssuanceResult.reused(existing, policy, now), existing.getPurpose(),
                            resumedStatus(existing), null);
                }
                audit.recordSystemEvent("EMAIL_CHANGE_CHALLENGE_INVALIDATED", "OTP_CHALLENGE", existing.getId().toString());
            }
            removedReference = existing.getChallengeReference();
            challenges.delete(existing);
            challenges.flush();
        }
        access.requireAvailable(target);
        UUID reference = UUID.randomUUID();
        var binding = new EmailChangeChallengeState(owner.customerId(), owner.account().getAuthRevision(),
                owner.email(), target, reference);
        return new StartResult(issue(reference, owner, CUSTOMER_EMAIL_CHANGE_CURRENT, binding, policy, now),
                CUSTOMER_EMAIL_CHANGE_CURRENT, "VERIFICATION_REQUIRED", removedReference);
    }

    private static String resumedStatus(OtpChallenge challenge) {
        if (challenge.getStatus() == OtpChallengeStatus.VERIFIED) {
            if (challenge.getPurpose() != CUSTOMER_EMAIL_CHANGE_NEW) {
                throw invalidChallenge();
            }
            return "VERIFIED";
        }
        return challenge.getPurpose() == CUSTOMER_EMAIL_CHANGE_CURRENT
                ? "VERIFICATION_REQUIRED" : "NEW_EMAIL_VERIFICATION_REQUIRED";
    }

    VerificationResponse verifyAdmitted(AuthenticatedIdentity actor, OtpChallenge hint, String code,
                                       OtpRequestContext context) {
        UUID reference = hint.getChallengeReference();
        OtpPurpose purpose = hint.getPurpose();
        UUID ownerId = customerActor(actor).filter(id -> hasOwner(hint, id)).orElse(null);
        if (ownerId == null) {
            abuse.throttleInvalidVerification(reference, context);
            throw invalidChallenge();
        }
        abuse.verifyOwned(ownerId, reference, context);
        if (purpose == CUSTOMER_EMAIL_CHANGE_CURRENT) {
            // A successful first verification also issues a code. Admit both operations before opening a transaction.
            abuse.admitIssue(false, context);
            abuse.issueOwned(ownerId, null, context);
        }
        OtpPolicy policy = policies.resolve();
        long started = System.nanoTime();
        var cached = cache.evaluate(reference, purpose, code);
        var result = transaction.execute(status -> verifyLocked(access.lockCustomer(ownerId), reference, purpose, code,
                policy, cached, started));
        var verification = result.verification();
        verifier.afterVerification(verification, reference, started);
        if (verification.outcome() != OtpVerificationOutcome.VERIFIED) {
            throw OtpVerificationContract.rejected(verification.outcome());
        }
        if (result.next() != null) {
            return response(completeDelivery(ownerId, result.next()), CUSTOMER_EMAIL_CHANGE_NEW,
                    "NEW_EMAIL_VERIFICATION_REQUIRED");
        }
        return new VerificationResponse(reference, purpose.name(), "VERIFIED", verification.verifiedChallenge().expiresAt(),
                verification.verifiedChallenge().timing());
    }

    private Transition verifyLocked(Owner owner, UUID reference, OtpPurpose purpose, String code, OtpPolicy policy,
            Optional<OtpActiveCache.CachedMatch> cached, long started) {
        var challenge = access.lockChallenge(owner, reference, purpose);
        if (challenge.getStatus() == OtpChallengeStatus.CONSUMED) {
            throw new ApexBankException("CHALLENGE_ALREADY_CONSUMED", HttpStatus.CONFLICT,
                    "The OTP challenge has already been consumed.");
        }
        var binding = access.requireBinding(owner, challenge);
        if (challenge.getStatus() != OtpChallengeStatus.PENDING) {
            return new Transition(OtpChallengeVerifier.VerificationResult.remove(OtpVerificationOutcome.INVALID_CHALLENGE), null);
        }
        var result = verifier.verifyLockedPending(challenge, code, policy, cached, true, started);
        if (result.outcome() != OtpVerificationOutcome.VERIFIED || purpose == CUSTOMER_EMAIL_CHANGE_NEW) {
            return new Transition(result, null);
        }

        access.requireAvailable(binding.newEmail());
        consumer.consumeVerifiedCurrentEmail(challenge, owner.id());
        var second = issue(UUID.randomUUID(), owner, CUSTOMER_EMAIL_CHANGE_NEW, binding, policy, issuer.currentTime());
        return new Transition(result, second);
    }

    OtpChallengeIssuer.IssuedChallenge resendAdmitted(AuthenticatedIdentity actor, OtpChallenge hint,
                                                      OtpRequestContext context) {
        UUID reference = hint.getChallengeReference();
        OtpPurpose purpose = hint.getPurpose();
        UUID ownerId = customerActor(actor).filter(id -> hasOwner(hint, id)).orElse(null);
        if (ownerId == null) {
            abuse.throttleInvalidResend(reference, context);
            throw invalidChallenge();
        }
        abuse.resendOwned(ownerId, reference, context);
        OtpPolicy policy = policies.resolve();
        var result = transaction.execute(status -> {
            var owner = access.lockCustomer(ownerId);
            var challenge = access.lockChallenge(owner, reference, purpose);
            var binding = access.requireBinding(owner, challenge);
            Instant now = issuer.currentTime();
            if (challenge.isExpiredAt(now)) {
                throw OtpVerificationContract.rejected(OtpVerificationOutcome.CHALLENGE_EXPIRED);
            }
            if (challenge.getStatus() != OtpChallengeStatus.PENDING) {
                throw invalidChallenge();
            }
            requireAttemptsRemaining(challenge, policy);
            return rotator.reuseOrRotateRealChallenge(challenge, binding.destination(purpose), policy, now, reference);
        });
        return completeDelivery(ownerId, result);
    }

    private OtpChallengeIssuer.IssuedChallenge completeDelivery(UUID ownerId, IssuanceResult result) {
        return delivery.complete(result.issued(), result.snapshot(), () -> transaction.executeWithoutResult(status -> {
            var owner = access.lockCustomer(ownerId);
            var challenge = challenges.findOwnedChallengeForUpdate(result.issued().challengeReference(), ownerId)
                    .orElseThrow(EmailChangeAccountAccess::invalidChallenge);
            access.requireBinding(owner, challenge);
            if (challenge.getStatus() != OtpChallengeStatus.PENDING || challenge.isExpiredAt(issuer.currentTime())
                    || !result.snapshot().equals(OtpActiveCache.Snapshot.from(challenge))) {
                throw invalidChallenge();
            }
        }));
    }

    private IssuanceResult issue(UUID reference, Owner owner, OtpPurpose purpose,
            EmailChangeChallengeState binding, OtpPolicy policy, Instant now) {
        return issuer.createRealChallengeWithContext(reference, owner.account(), purpose, binding.destination(purpose),
                binding.signedPayload(reference, owner.id(), purpose, signer), policy, now);
    }

    private static void requireAttemptsRemaining(OtpChallenge challenge, OtpPolicy policy) {
        if (challenge.getAttemptCount() >= policy.maxAttempts()) {
            throw OtpVerificationContract.rejected(OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED);
        }
    }

    private static boolean hasOwner(OtpChallenge challenge, UUID ownerId) {
        return challenge.getUserAccount() != null && ownerId.equals(challenge.getUserAccount().getId());
    }

    private static VerificationResponse response(OtpChallengeIssuer.IssuedChallenge issued, OtpPurpose purpose, String status) {
        return new VerificationResponse(issued.challengeReference(), purpose.name(), status, issued.expiresAt(), issued.timing());
    }

    private record StartResult(IssuanceResult issuance, OtpPurpose purpose, String status, UUID removedReference) {}
    private record Transition(OtpChallengeVerifier.VerificationResult verification, IssuanceResult next) {}
}
