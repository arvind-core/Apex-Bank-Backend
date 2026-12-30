package com.apexbank.modules.auth.application.otp;

import com.apexbank.shared.scheduling.ProviderCondition;
import org.springframework.context.annotation.Conditional;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.telegram.TelegramLinkStore;
import com.apexbank.modules.auth.infrastructure.persistence.telegram.TelegramLinkStore.Linkage;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.apexbank.modules.auth.application.otp.EmailChangeAccountAccess.invalidChallenge;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(ProviderCondition.class)
@ConditionalOnProperty(name = {"apexbank.auth.otp.enabled", "apexbank.auth.telegram.http-enabled"}, havingValue = "true")
class TelegramOtp {
    private static final List<OtpChallengeStatus> ACTIVE = List.of(OtpChallengeStatus.PENDING, OtpChallengeStatus.VERIFIED);
    private final CurrentIdentityService identities;
    private final EmailChangeAccountAccess access;
    private final TelegramLinkStore store;
    private final OtpChallengeRepository challenges;
    private final OtpPolicyResolver policies;
    private final OtpAbuseProtection abuse;
    private final OtpChallengeIssuer issuer;
    private final OtpChallengeVerifier verifier;
    private final OtpChallengeConsumer consumer;
    private final OtpChallengeRotator rotator;
    private final OtpIssuanceDelivery delivery;
    private final OtpActiveCache cache;
    private final TransactionTemplate transaction;

    TelegramOtp(CurrentIdentityService identities, EmailChangeAccountAccess access, TelegramLinkStore store,
            OtpChallengeRepository challenges, OtpPolicyResolver policies, OtpAbuseProtection abuse,
            OtpChallengeIssuer issuer, OtpChallengeVerifier verifier, OtpChallengeConsumer consumer,
            OtpChallengeRotator rotator, OtpIssuanceDelivery delivery, OtpActiveCache cache,
            PlatformTransactionManager transactions) {
        this.identities = identities;
        this.access = access;
        this.store = store;
        this.challenges = challenges;
        this.policies = policies;
        this.abuse = abuse;
        this.issuer = issuer;
        this.verifier = verifier;
        this.consumer = consumer;
        this.rotator = rotator;
        this.delivery = delivery;
        this.cache = cache;
        transaction = new TransactionTemplate(transactions);
        transaction.setTimeout(5);
    }

    OtpChallengeIssuer.IssuedChallenge start(AuthenticatedIdentity actor, OtpPurpose purpose, OtpRequestContext context) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        UUID id = EmailChangeAccountAccess.customerActor(actor).orElseThrow(EmailChangeAccountAccess::accessDenied);
        abuse.admitIssue(false, context);
        abuse.issueOwned(id, null, context);
        OtpPolicy policy = policies.resolve();
        var result = transaction.execute(status -> {
            var owner = lock(actor);
            var linkage = store.lockCustomer(owner.customerId());
            CustomerTelegramLink.requireAction(purpose, linkage);
            var now = issuer.currentTime();
            for (var candidate : challenges.findByOwnerAndPurposeForUpdate(id, purpose, ACTIVE)) {
                if (!candidate.isExpiredAt(now) && matches(candidate, owner, linkage)) {
                    if (candidate.getStatus() == OtpChallengeStatus.PENDING) {
                        requireAttempts(candidate, policy);
                    }
                    return OtpChallengeIssuer.IssuanceResult.reused(candidate, policy, now);
                }
            }
            return issuer.createRealChallengeWithContext(owner.account(), purpose, owner.email(),
                    Map.of("telegramCustomer", owner.customerId().toString(), "telegramAction", purpose.name(),
                            "authRevision", owner.account().getAuthRevision(),
                            "telegramRevision", linkage.revision().toString()), policy, now);
        });
        return deliver(actor, purpose, result);
    }

    OtpChallengeApplicationService.VerificationResponse verifyAdmitted(AuthenticatedIdentity actor, OtpChallenge hint,
            String code, OtpRequestContext context) {
        UUID reference = hint.getChallengeReference();
        OtpPurpose purpose = hint.getPurpose();
        UUID id = owner(actor, hint);
        if (id == null) {
            abuse.throttleInvalidVerification(reference, context);
            throw invalidChallenge();
        }
        abuse.verifyOwned(id, reference, context);
        long started = System.nanoTime();
        var cached = cache.evaluate(reference, purpose, code);
        var policy = policies.resolve();
        var result = transaction.execute(status -> {
            var owner = lock(actor);
            var row = requireBound(owner, store.lockCustomer(owner.customerId()), reference, purpose);
            if (row.getStatus() != OtpChallengeStatus.PENDING) {
                return OtpChallengeVerifier.VerificationResult.remove(OtpVerificationOutcome.INVALID_CHALLENGE);
            }
            return verifier.verifyLockedPending(row, code, policy, cached, true, started);
        });
        verifier.afterVerification(result, reference, started);
        if (result.outcome() != OtpVerificationOutcome.VERIFIED) {
            throw OtpVerificationContract.rejected(result.outcome());
        }
        return new OtpChallengeApplicationService.VerificationResponse(reference, purpose.name(), "VERIFIED",
                result.verifiedChallenge().expiresAt(), result.verifiedChallenge().timing());
    }

    OtpChallengeIssuer.IssuedChallenge resendAdmitted(AuthenticatedIdentity actor, OtpChallenge hint,
            OtpRequestContext context) {
        UUID reference = hint.getChallengeReference();
        OtpPurpose purpose = hint.getPurpose();
        UUID id = owner(actor, hint);
        if (id == null) {
            abuse.throttleInvalidResend(reference, context);
            throw invalidChallenge();
        }
        abuse.resendOwned(id, reference, context);
        var policy = policies.resolve();
        var result = transaction.execute(status -> {
            var owner = lock(actor);
            var row = requireBound(owner, store.lockCustomer(owner.customerId()), reference, purpose);
            var now = issuer.currentTime();
            if (row.isExpiredAt(now)) {
                throw OtpVerificationContract.rejected(OtpVerificationOutcome.CHALLENGE_EXPIRED);
            }
            if (row.getStatus() != OtpChallengeStatus.PENDING) {
                throw invalidChallenge();
            }
            requireAttempts(row, policy);
            return rotator.reuseOrRotateRealChallenge(row, owner.email(), policy, now, reference);
        });
        return deliver(actor, purpose, result);
    }

    void admitCompletion(UUID owner, UUID proof, OtpRequestContext context) {
        abuse.admitTelegramCompletion(owner, proof, context);
    }

    void consume(EmailChangeAccountAccess.Owner owner, Linkage linkage, OtpPurpose purpose, UUID reference) {
        var challenge = requireBound(owner, linkage, reference, purpose);
        try {
            consumer.consumeVerifiedTelegram(challenge, owner.id(), purpose);
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw OtpVerificationContract.rejected(rejected.reason() == OtpChallengeConsumer.Rejection.CHALLENGE_EXPIRED
                    ? OtpVerificationOutcome.CHALLENGE_EXPIRED : OtpVerificationOutcome.INVALID_CHALLENGE);
        }
    }

    EmailChangeAccountAccess.Owner lock(AuthenticatedIdentity actor) {
        identities.lockEligibleCustomer(actor);
        return access.lockCustomer(actor.userId());
    }

    private OtpChallengeIssuer.IssuedChallenge deliver(AuthenticatedIdentity actor, OtpPurpose purpose,
            OtpChallengeIssuer.IssuanceResult result) {
        return delivery.complete(result.issued(), result.snapshot(), () -> transaction.executeWithoutResult(status -> {
            var owner = lock(actor);
            var row = requireBound(owner, store.lockCustomer(owner.customerId()), result.issued().challengeReference(), purpose);
            if (row.getStatus() != OtpChallengeStatus.PENDING || row.isExpiredAt(issuer.currentTime())
                    || !result.snapshot().equals(OtpActiveCache.Snapshot.from(row))) {
                throw invalidChallenge();
            }
        }));
    }

    private OtpChallenge requireBound(EmailChangeAccountAccess.Owner owner, Linkage linkage, UUID reference,
            OtpPurpose purpose) {
        var challenge = access.lockChallenge(owner, reference, purpose);
        if (!matches(challenge, owner, linkage)) {
            throw invalidChallenge();
        }
        return challenge;
    }

    private static boolean matches(OtpChallenge challenge, EmailChangeAccountAccess.Owner owner, Linkage linkage) {
        var state = challenge.getContextPayload();
        return state != null && owner.email().equals(challenge.getTargetEmail())
                && owner.customerId().toString().equals(state.get("telegramCustomer"))
                && challenge.getPurpose().name().equals(state.get("telegramAction"))
                && linkage.revision().toString().equals(state.get("telegramRevision"))
                && state.get("authRevision") instanceof Number revision
                && revision.longValue() == owner.account().getAuthRevision();
    }

    private static UUID owner(AuthenticatedIdentity actor, OtpChallenge hint) {
        return EmailChangeAccountAccess.customerActor(actor)
                .filter(id -> hint.getUserAccount() != null && Objects.equals(id, hint.getUserAccount().getId()))
                .orElse(null);
    }

    private static void requireAttempts(OtpChallenge row, OtpPolicy policy) {
        if (row.getAttemptCount() >= policy.maxAttempts()) {
            throw OtpVerificationContract.rejected(OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED);
        }
    }
}
