package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.IssuanceResult;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Verifies and consumes one OTP for one customer banking action. */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.otp.enabled", havingValue = "true")
@RequiredArgsConstructor
public class CustomerAccountOtp {
    private static final List<OtpChallengeStatus> ACTIVE = List.of(OtpChallengeStatus.PENDING, OtpChallengeStatus.VERIFIED);

    private static final OtpPurpose TRANSFER = OtpPurpose.CUSTOMER_TRANSFER_AUTHORIZATION;
    private static final OtpPurpose BENEFICIARY = OtpPurpose.CUSTOMER_BENEFICIARY_CREATION;
    private static final OtpPurpose LOAN_MANDATE = OtpPurpose.CUSTOMER_LOAN_MANDATE;
    private static final Runnable NO_SCOPE_LOCK = () -> {};
    private static final OtpPurpose PIN = OtpPurpose.CUSTOMER_UPI_PIN_MANAGEMENT;
    private static final OtpPurpose PHONE = OtpPurpose.CUSTOMER_PHONE_NUMBER_CHANGE;

    private final CurrentIdentityService identities;
    private final UserAccountRepository users;
    private final AuthenticationEmailResolver emails;
    private final OtpChallengeRepository challenges;
    private final OtpPolicyResolver policies;
    private final OtpAbuseProtection abuse;
    private final OtpChallengeIssuer issuer;
    private final OtpChallengeRotator rotator;
    private final OtpChallengeVerifier verifier;
    private final OtpChallengeConsumer consumer;
    private final OtpActiveCache cache;
    private final OtpIssuanceDelivery delivery;
    private final PlatformTransactionManager transactions;

    public Challenge start(AuthenticatedIdentity identity, UUID accountId, Operation operation, Integer hours,
                           String key, String ip, Supplier<String> lockEligibleAccount) {
        return startBound(identity, accountId, operation.purpose, fingerprint(accountId, operation, hours), key, ip,
                lockEligibleAccount, null);
    }

    public Challenge startTransfer(AuthenticatedIdentity identity, UUID sourceId, RequestFingerprint request,
                                   String key, String ip, TransferIntent intent, Runnable revalidate) {
        return startBound(identity, sourceId, TRANSFER, request.digest(), key, ip, () -> {
            revalidate.run();
            return intent.generation;
        }, intent);
    }

    public Challenge startBeneficiary(AuthenticatedIdentity identity, UUID accountId, String generation, String ip,
                                      Supplier<String> lockRouting) {
        return startBound(identity, accountId, BENEFICIARY, beneficiaryBinding(accountId, generation),
                accountId.toString(), ip, () -> requireBeneficiaryRouting(generation, lockRouting.get()), null);
    }

    Challenge startPin(AuthenticatedIdentity identity, UUID customerId, String fingerprint,
                       String operation, String ip, Supplier<String> lockCredential) {
        return startBound(identity, customerId, PIN, fingerprint, operation, ip, lockCredential, null);
    }

    public Challenge startCardAction(AuthenticatedIdentity identity, UUID cardId, CardAction action,
                                     RequestFingerprint request, String ip, Supplier<String> lockCard) {
        if (action.purpose.isCardReveal()) {
            throw new IllegalArgumentException("A reveal attempt is required");
        }
        return startBound(identity, cardId, action.purpose, request.digest(), action.name(), ip, lockCard, null);
    }

    public Challenge startCardReveal(AuthenticatedIdentity identity, UUID cardId, CardAction action,
                                     UUID attempt, RequestFingerprint request, String ip, Supplier<String> lockCard) {
        requireReveal(action);
        return startBound(identity, cardId, action.purpose, request.digest(), attempt.toString(), ip, lockCard, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public <T> T completeCardReveal(AuthenticatedIdentity identity, UUID cardId, CardAction action, UUID attempt,
                                     RequestFingerprint request, String generation, UUID reference, Supplier<T> prepare) {
        requireReveal(action);
        var owner = lockOwner(identity);
        String digest = IdempotencyService.digestKey(attempt.toString());
        var attempted = challenges.findByUserAccount_IdAndPurposeAndIdempotencyKey(owner.getId(), action.purpose, digest)
                .filter(row -> reference.equals(row.getChallengeReference())
                        && request.digest().equals(row.getRequestFingerprint()))
                .orElseThrow(CustomerAccountOtp::revealRequired);
        if (attempted.getStatus() == OtpChallengeStatus.CONSUMED) {
            throw revealAttemptConflict();
        }
        String email = emails.resolve(owner).orElseThrow(CustomerAccountOtp::revealRequired);
        if (!matches(attempted, cardId, generation, owner, email)) {
            throw revealRequired();
        }
        try {
            consumer.authorizeCustomerAction(attempted, owner.getId(), action.purpose, request.digest(), digest, false);
            T value = prepare.get();
            consumer.authorizeCustomerAction(attempted, owner.getId(), action.purpose, request.digest(), digest, true);
            return value;
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw revealRequired();
        }
    }

    private static void requireReveal(CardAction action) {
        if (!action.purpose.isCardReveal()) {
            throw new IllegalArgumentException("A reveal purpose is required");
        }
    }

    private static ApexBankException revealRequired() {
        return new ApexBankException("CARD_REVEAL_AUTHENTICATION_REQUIRED", HttpStatus.FORBIDDEN,
                "Current verification is required for this card revelation.");
    }

    private static ApexBankException revealAttemptConflict() {
        return new ApexBankException("CARD_REVEAL_NOT_ALLOWED", HttpStatus.CONFLICT,
                "Start a new card revelation attempt.");
    }

    public Challenge startPhoneReplacement(AuthenticatedIdentity identity, RequestFingerprint request, String key,
                                           String ip, Supplier<String> lockBinding) {
        return startBound(identity, identity.userId(), PHONE, request.digest(), key, ip, lockBinding, null);
    }

    public Challenge verifyPhoneReplacement(AuthenticatedIdentity identity, UUID reference, String code, String ip,
                                            Supplier<String> lockBinding) {
        return verifyBound(identity, identity.userId(), reference, code, ip, lockBinding, PHONE::equals);
    }

    public void admitPhoneReplacement(AuthenticatedIdentity identity, UUID reference, String ip) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        if (reference == null) {
            throw required();
        }
        abuse.admitPhoneChangeCompletion(identity.userId(), reference, OtpChallengeApplicationService.requestContext(ip));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void consumePhoneReplacement(AuthenticatedIdentity identity, RequestFingerprint request, String key,
                                        String generation, UUID reference) {
        consumeBoundProof(identity, identity.userId(), request, key, generation, reference, PHONE);
    }

    public Challenge startLoanMandate(AuthenticatedIdentity identity, UUID subject, RequestFingerprint request,
                                       String key, String ip, Runnable lockBranch, Supplier<String> lockTerms) {
        return startBound(identity, subject, LOAN_MANDATE, request.digest(), key, ip, lockTerms, null, lockBranch);
    }

    public Challenge verifyLoanMandate(AuthenticatedIdentity identity, UUID subject, UUID reference, String code,
                                        String ip, Runnable lockBranch, Supplier<String> lockTerms) {
        return verifyBound(identity, subject, reference, code, ip, lockTerms, LOAN_MANDATE::equals, lockBranch);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void consumeLoanMandate(AuthenticatedIdentity identity, UUID subject, RequestFingerprint request,
                                    String key, String terms, UUID reference) {
        consumeBoundProof(identity, subject, request, key, terms, reference, LOAN_MANDATE);
    }

    private void consumeBoundProof(AuthenticatedIdentity identity, UUID subject, RequestFingerprint request,
                                  String key, String terms, UUID reference, OtpPurpose purpose) {
        if (reference == null) {
            throw required();
        }
        var owner = lockOwner(identity);
        var row = lockBound(owner, subject, terms, reference, purpose::equals);
        try {
            consumer.authorizeCustomerAction(row, owner.getId(), purpose, request.digest(),
                    IdempotencyService.digestKey(key), true);
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw required();
        }
    }

    public Challenge startLoanOffer(AuthenticatedIdentity identity, UUID offer, RequestFingerprint request,
                                    String key, String ip, Runnable lockBranch, Supplier<String> lockTerms) {
        return startBound(identity, offer, OtpPurpose.CUSTOMER_LOAN_OFFER_ACCEPTANCE,
                request.digest(), key, ip, lockTerms, null, lockBranch);
    }

    public Challenge verifyLoanOffer(AuthenticatedIdentity identity, UUID offer, UUID reference, String code,
                                     String ip, Runnable lockBranch, Supplier<String> lockTerms) {
        return verifyBound(identity, offer, reference, code, ip, lockTerms,
                OtpPurpose.CUSTOMER_LOAN_OFFER_ACCEPTANCE::equals, lockBranch);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void consumeLoanOffer(AuthenticatedIdentity identity, UUID offer, RequestFingerprint request,
                                 String key, String terms, UUID reference) {
        consumeBoundProof(identity, offer, request, key, terms, reference, OtpPurpose.CUSTOMER_LOAN_OFFER_ACCEPTANCE);
    }

    public Challenge startLoanServicing(AuthenticatedIdentity identity, UUID loan, LoanAction action,
                                       RequestFingerprint request, String key, String ip, Supplier<String> lockTerms) {
        return startBound(identity, loan, action.purpose, request.digest(), key, ip, lockTerms, null);
    }

    public Challenge verifyLoanServicing(AuthenticatedIdentity identity, UUID loan, LoanAction action,
                                        UUID reference, String code, String ip, Supplier<String> lockTerms) {
        return verifyBound(identity, loan, reference, code, ip, lockTerms, action.purpose::equals);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void consumeLoanServicing(AuthenticatedIdentity identity, UUID loan, LoanAction action,
                                     RequestFingerprint request, String key, String terms, UUID reference) {
        consumeBoundProof(identity, loan, request, key, terms, reference, action.purpose);
    }

    private Challenge startBound(AuthenticatedIdentity identity, UUID subjectId, OtpPurpose purpose, String fingerprint,
                                 String key, String ip, Supplier<String> lockSubject, TransferIntent intent) {
        return startBound(identity, subjectId, purpose, fingerprint, key, ip, lockSubject, intent, NO_SCOPE_LOCK);
    }

    private Challenge startBound(AuthenticatedIdentity identity, UUID subjectId, OtpPurpose purpose, String fingerprint,
                                 String key, String ip, Supplier<String> lockSubject, TransferIntent intent,
                                 Runnable lockScope) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        UUID ownerId = identity.userId();
        String digest = IdempotencyService.digestKey(key);
        var context = OtpChallengeApplicationService.requestContext(ip);
        abuse.admitIssue(false, context);
        var policy = policies.resolve();
        var candidates = purpose.isCardReveal()
                ? challenges.findOneByUserAccount_IdAndPurposeAndIdempotencyKey(ownerId, purpose, digest).stream()
                        .filter(row -> row.getStatus() == OtpChallengeStatus.PENDING).toList()
                : challenges.findByOwnerAndPurpose(ownerId, purpose, ACTIVE);
        UUID rotation = issuer.plannedRotation(candidates.stream()
                .filter(row -> inTransferIntent(row, intent)
                        && subjectId.toString().equals(row.getContextPayload().get(subjectKey(purpose)))
                        && fingerprint.equals(row.getRequestFingerprint()) && digest.equals(row.getIdempotencyKey()))
                .toList(), policy);
        abuse.issueOwned(ownerId, rotation, context);
        var issued = new TransactionTemplate(transactions).execute(tx -> {
            lockScope.run();
            UserAccount owner = lockOwner(identity);
            String generation = lockSubject.get();
            String email = emails.resolve(owner).orElseThrow(CustomerAccountOtp::required);
            Instant now = issuer.currentTime();
            OtpChallenge previous;
            if (purpose.isCardReveal()) {
                previous = challenges.findByUserAccount_IdAndPurposeAndIdempotencyKey(ownerId, purpose, digest).orElse(null);
                if (previous != null && (previous.getStatus() == OtpChallengeStatus.CONSUMED || previous.isExpiredAt(now)
                        || !fingerprint.equals(previous.getRequestFingerprint())
                        || !matches(previous, subjectId, generation, owner, email))) {
                    throw revealAttemptConflict();
                }
            } else {
                var active = challenges.findByOwnerAndPurposeForUpdate(ownerId, purpose, ACTIVE).stream()
                        .filter(row -> inTransferIntent(row, intent)).toList();
                if (purpose == TRANSFER && active.stream().anyMatch(row -> !row.isExpiredAt(now)
                        && digest.equals(row.getIdempotencyKey()) && !fingerprint.equals(row.getRequestFingerprint()))) {
                    throw new ApexBankException("IDEMPOTENCY_CONFLICT", HttpStatus.CONFLICT,
                            "This key already identifies a different transfer authorization.");
                }
                previous = OtpChallengeIssuer.singleActiveChallenge(active.stream()
                        .filter(row -> subjectId.toString().equals(row.getContextPayload().get(subjectKey(purpose)))
                                && (intent != TransferIntent.SCHEDULED_PAYMENT && purpose != OtpPurpose.CUSTOMER_DEBIT_CARD_SERVICING
                                    && !purpose.isLoanAction()
                                    || digest.equals(row.getIdempotencyKey())))
                        .toList(), now);
            }
            if (purpose == PHONE && previous != null && digest.equals(previous.getIdempotencyKey())) {
                if (!fingerprint.equals(previous.getRequestFingerprint())) {
                    throw new ApexBankException("IDEMPOTENCY_CONFLICT", HttpStatus.CONFLICT,
                            "This key already identifies a different mobile-number verification.");
                }
                if (!matches(previous, subjectId, null, owner, email)) {
                    throw required();
                }
                requirePhoneGeneration(previous, generation);
            }
            if (previous != null && matches(previous, subjectId, purpose == PHONE ? null : generation, owner, email)
                    && fingerprint.equals(previous.getRequestFingerprint()) && digest.equals(previous.getIdempotencyKey())) {
                if (previous.getStatus() == OtpChallengeStatus.VERIFIED) {
                    return new Issued(IssuanceResult.reused(previous, policy, now), null, "VERIFIED");
                }
                if (previous.getAttemptCount() >= policy.maxAttempts()) {
                    throw OtpVerificationContract.rejected(OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED);
                }
                var result = previous.getChallengeReference().equals(rotation)
                        ? rotator.reuseOrRotateRealChallenge(previous, email, policy, now, rotation)
                        : IssuanceResult.reused(previous, policy, now);
                return new Issued(result, null, "SECOND_FACTOR_REQUIRED");
            }
            UUID stale = null;
            if (previous != null) {
                stale = previous.getChallengeReference();
                challenges.delete(previous);
                challenges.flush();
            }
            var binding = Map.<String, Object>of(subjectKey(purpose), subjectId.toString(), "generation", generation,
                    "authRevision", Long.toString(owner.getAuthRevision()));
            UUID reference = UUID.randomUUID();
            if (purpose.isCardReveal()) {
                abuse.admitCardRevealInitiation(owner.getId(), reference);
            }
            return new Issued(issuer.createBoundRealChallenge(reference, owner, purpose, email,
                    binding, fingerprint, digest, policy, now), stale, "SECOND_FACTOR_REQUIRED");
        });
        if (issued.stale() != null) {
            cache.invalidate(issued.stale());
        }
        try {
            var result = issued.result();
            var sent = delivery.complete(result.issued(), result.snapshot(), () ->
                    new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                        lockScope.run();
                        var row = lockBound(lockOwner(identity), subjectId, lockSubject.get(),
                                result.issued().challengeReference(), purpose::equals);
                        if (row.getStatus() != OtpChallengeStatus.PENDING || row.isExpiredAt(issuer.currentTime())
                                || !result.snapshot().equals(OtpActiveCache.Snapshot.from(row))) {
                            throw required();
                        }
                    }));
            return new Challenge(issued.status(), sent.challengeReference(), sent.expiresAt(), sent.timing());
        } catch (EmailDeliveryException unavailable) {
            throw new ApexBankException("OTP_DELIVERY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Verification code delivery is temporarily unavailable.");
        }
    }

    public Challenge verify(AuthenticatedIdentity identity, UUID accountId, UUID reference, String code, String ip,
                            Supplier<String> lockAccount) {
        return verifyBound(identity, accountId, reference, code, ip, lockAccount, OtpPurpose::isCustomerAccountAction);
    }

    /** The caller holds the sender's user-account lock. Keep outstanding proof required on an in-flight UPI request. */
    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public boolean hasActiveTransferChallenge(UUID owner, String key, TransferIntent intent) {
        String digest = IdempotencyService.digestKey(key);
        Instant now = issuer.currentTime();
        return challenges.findByOwnerAndPurpose(owner, TRANSFER, ACTIVE).stream()
                .anyMatch(row -> inTransferIntent(row, intent)
                        && digest.equals(row.getIdempotencyKey()) && !row.isExpiredAt(now));
    }

    public Challenge verifyTransfer(AuthenticatedIdentity identity, UUID reference, String code, String ip,
                                    TransferIntent intent) {
        return verifyBound(identity, null, reference, code, ip, () -> intent.generation, TRANSFER::equals);
    }

    private static boolean inTransferIntent(OtpChallenge challenge, TransferIntent intent) {
        return intent == null || intent.generation.equals(challenge.getContextPayload().get("generation"));
    }

    public Challenge verifyBeneficiary(AuthenticatedIdentity identity, UUID reference, String code, String ip,
                                        Function<UUID, String> lockRouting) {
        return verifyBound(identity, null, reference, code, ip, () -> {
            var row = challenges.findByChallengeReference(reference)
                    .filter(challenge -> challenge.getPurpose() == BENEFICIARY && challenge.getUserAccount() != null
                            && identity.userId().equals(challenge.getUserAccount().getId())
                            && ACTIVE.contains(challenge.getStatus()))
                    .orElseThrow(CustomerAccountOtp::beneficiaryRequired);
            var context = row.getContextPayload();
            UUID accountId = UUID.fromString((String) context.get("accountId"));
            return requireBeneficiaryRouting((String) context.get("generation"), lockRouting.apply(accountId));
        }, BENEFICIARY::equals);
    }

    private static String requireBeneficiaryRouting(String expected, String current) {
        if (!expected.equals(current)) {
            throw beneficiaryExpired();
        }
        return current;
    }

    Challenge verifyPin(AuthenticatedIdentity identity, UUID reference, String code, String ip,
                        Supplier<String> lockCredential) {
        return verifyBound(identity, null, reference, code, ip, lockCredential, PIN::equals);
    }

    public Challenge verifyCardAction(AuthenticatedIdentity identity, UUID cardId, CardAction action,
                                      UUID reference, String code, String ip, Supplier<String> lockCard) {
        return verifyBound(identity, cardId, reference, code, ip, lockCard, action.purpose::equals);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void consumeCardAction(AuthenticatedIdentity identity, UUID cardId, CardAction action,
                                  RequestFingerprint request, String generation, UUID reference) {
        var owner = lockOwner(identity);
        var row = lockBound(owner, cardId, generation, reference, action.purpose::equals);
        try {
            consumer.authorizeCustomerAction(row, owner.getId(), action.purpose, request.digest(),
                    IdempotencyService.digestKey(action.name()), true);
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw required();
        }
    }

    private Challenge verifyBound(AuthenticatedIdentity identity, UUID accountId, UUID reference, String code, String ip,
                                  Supplier<String> lockAccount, Predicate<OtpPurpose> purposes) {
        return verifyBound(identity, accountId, reference, code, ip, lockAccount, purposes, NO_SCOPE_LOCK);
    }

    private Challenge verifyBound(AuthenticatedIdentity identity, UUID accountId, UUID reference, String code, String ip,
                                  Supplier<String> lockAccount, Predicate<OtpPurpose> purposes, Runnable lockScope) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        OtpVerificationContract.requireReference(reference);
        OtpVerificationContract.validateCode(code);
        var context = OtpChallengeApplicationService.requestContext(ip);
        abuse.admitVerification(context);
        abuse.verifyOwned(identity.userId(), reference, context);
        var policy = policies.resolve();
        var cached = challenges.findByChallengeReference(reference).map(OtpChallenge::getPurpose)
                .filter(purposes).flatMap(purpose -> cache.evaluate(reference, purpose, code));
        long started = System.nanoTime();
        var result = new TransactionTemplate(transactions).execute(tx -> {
            lockScope.run();
            UserAccount owner = lockOwner(identity);
            String generation = lockAccount.get();
            var row = lockBound(owner, accountId, generation, reference, purposes);
            if (row.getStatus() != OtpChallengeStatus.PENDING) {
                return OtpChallengeVerifier.VerificationResult.keep(OtpVerificationOutcome.INVALID_CHALLENGE);
            }
            return verifier.verifyLockedPending(row, code, policy, cached, true, started);
        });
        verifier.afterVerification(result, reference, started);
        if (result.outcome() != OtpVerificationOutcome.VERIFIED) {
            throw OtpVerificationContract.rejected(result.outcome());
        }
        return new Challenge("VERIFIED", reference, result.verifiedChallenge().expiresAt(), result.verifiedChallenge().timing());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void consume(AuthenticatedIdentity identity, UUID accountId, String generation, Operation operation,
                        Integer hours, String key, UUID reference) {
        if (reference == null) {
            throw required();
        }
        UserAccount owner = lockOwner(identity);
        var row = lockBound(owner, accountId, generation, reference, operation.purpose::equals);
        try {
            consumer.consumeVerifiedAccountAction(row, owner.getId(), operation.purpose,
                    fingerprint(accountId, operation, hours), IdempotencyService.digestKey(key));
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw required();
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void authorizeTransfer(AuthenticatedIdentity identity, UUID sourceId, RequestFingerprint request,
                                  String key, UUID reference, boolean consume, TransferIntent intent) {
        UserAccount owner = lockOwner(identity);
        var row = lockBound(owner, sourceId, intent.generation, reference, TRANSFER::equals);
        try {
            consumer.authorizeCustomerAction(row, owner.getId(), TRANSFER, request.digest(),
                    IdempotencyService.digestKey(key), consume);
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw required();
        }
    }

    /** The customer write lock must already be held, before the recipient account is locked. */
    @Transactional(propagation = Propagation.MANDATORY)
    public VerifiedBeneficiary readBeneficiary(AuthenticatedIdentity identity, UUID reference) {
        UserAccount owner = lockOwner(identity);
        var row = challenges.findByChallengeReference(reference)
                .filter(challenge -> challenge.getPurpose() == BENEFICIARY
                        && challenge.getUserAccount() != null && owner.getId().equals(challenge.getUserAccount().getId())
                        && challenge.getStatus() == OtpChallengeStatus.VERIFIED)
                .orElseThrow(CustomerAccountOtp::beneficiaryRequired);
        if (row.isExpiredAt(issuer.currentTime())) {
            throw beneficiaryExpired();
        }
        var context = row.getContextPayload();
        return new VerifiedBeneficiary(UUID.fromString((String) context.get("accountId")), (String) context.get("generation"));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void consumeBeneficiary(AuthenticatedIdentity identity, VerifiedBeneficiary recipient, UUID reference) {
        var owner = lockOwner(identity);
        try {
            var row = lockBound(owner, recipient.accountId(), recipient.generation(), reference, BENEFICIARY::equals);
            consumer.authorizeCustomerAction(row, owner.getId(), BENEFICIARY,
                    beneficiaryBinding(recipient.accountId(), recipient.generation()),
                    IdempotencyService.digestKey(recipient.accountId().toString()), true);
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            if (rejected.reason() == OtpChallengeConsumer.Rejection.CHALLENGE_EXPIRED) {
                throw beneficiaryExpired();
            }
            throw beneficiaryRequired();
        } catch (ApexBankException invalidProof) {
            if ("STRONG_AUTHENTICATION_REQUIRED".equals(invalidProof.getErrorCode())) {
                throw beneficiaryRequired();
            }
            throw invalidProof;
        }
    }

    private static String beneficiaryBinding(UUID accountId, String generation) {
        return RequestFingerprint.builder("BeneficiaryCreation").uuid("recipientAccountId", accountId)
                .text("ifsc", generation).build().digest();
    }

    private static ApexBankException beneficiaryExpired() {
        return new ApexBankException("BENEFICIARY_VERIFICATION_EXPIRED", HttpStatus.CONFLICT,
                "Beneficiary verification has expired.");
    }

    private static ApexBankException beneficiaryRequired() {
        return new ApexBankException("BENEFICIARY_OTP_REQUIRED", HttpStatus.FORBIDDEN,
                "A verified beneficiary challenge is required.");
    }

    public record VerifiedBeneficiary(UUID accountId, String generation) {}

    void consumePin(UserAccount owner, UUID customerId, String generation, String fingerprint,
                    String operation, UUID reference) {
        var row = lockBound(owner, customerId, generation, reference, PIN::equals);
        try {
            consumer.authorizeCustomerAction(row, owner.getId(), PIN, fingerprint,
                    IdempotencyService.digestKey(operation), true);
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw required();
        }
    }

    UserAccount lockOwner(AuthenticatedIdentity identity) {
        identities.lockEligibleCustomer(identity);
        return users.findById(identity.userId()).orElseThrow(CustomerAccountOtp::required);
    }

    private OtpChallenge lockBound(UserAccount owner, UUID subjectId, String generation, UUID reference,
                                   Predicate<OtpPurpose> purposes) {
        String email = emails.resolve(owner).orElseThrow(CustomerAccountOtp::required);
        var challenge = challenges.findOwnedChallengeForUpdate(reference, owner.getId()).filter(row ->
                purposes.test(row.getPurpose())
                        && matches(row, subjectId, row.getPurpose() == PHONE ? null : generation, owner, email))
                .orElseThrow(CustomerAccountOtp::required);
        if (challenge.getPurpose() == PHONE && generation != null) {
            requirePhoneGeneration(challenge, generation);
        }
        return challenge;
    }

    private static void requirePhoneGeneration(OtpChallenge challenge, String generation) {
        Object value = challenge.getContextPayload().get("generation");
        if (!(value instanceof String encoded)) {
            throw required();
        }
        String[] original = encoded.split(":", 2);
        String[] current = generation.split(":", 2);
        if (original.length != 2 || current.length != 2 || !original[0].equals(current[0])) {
            throw new ApexBankException("CONCURRENT_PROFILE_CHANGE", HttpStatus.CONFLICT,
                    "The mobile-number verification no longer matches. Start a fresh verification.");
        }
        var confirmed = scheduleIds(original[1]);
        var affected = scheduleIds(current[1]);
        if (!confirmed.containsAll(affected)) {
            throw new ApexBankException("SCHEDULED_PAYMENT_CONFIRMATION_REQUIRED", HttpStatus.CONFLICT,
                    "Additional outgoing scheduled payments would be removed. Confirm again with a new key and verification.",
                    Map.of("affectedScheduledPaymentCount", affected.size()));
        }
    }

    private static java.util.Set<String> scheduleIds(String value) {
        return value.isEmpty() ? java.util.Set.of() : new HashSet<>(Arrays.asList(value.split(",")));
    }

    private static boolean matches(OtpChallenge row, UUID subjectId, String generation, UserAccount owner, String email) {
        var binding = row.getContextPayload();
        return binding != null && email.equals(row.getTargetEmail())
                && (subjectId == null || subjectId.toString().equals(binding.get(subjectKey(row.getPurpose()))))
                && (generation == null || generation.equals(binding.get("generation")))
                && Long.toString(owner.getAuthRevision()).equals(binding.get("authRevision"));
    }

    private static String subjectKey(OtpPurpose purpose) {
        if (purpose.isLoanAction()) {
            return "loanSubjectId";
        }
        if (purpose.isCardAction()) {
            return "cardId";
        }
        if (purpose == PHONE) {
            return "userAccountId";
        }
        return purpose == PIN ? "customerId" : "accountId";
    }

    private static String fingerprint(UUID accountId, Operation operation, Integer hours) {
        var builder = RequestFingerprint.builder("accountLifecycleOtp").uuid("accountId", accountId)
                .text("operation", operation.name());
        return (hours == null ? builder.absent("durationHours") : builder.longValue("durationHours", hours)).build().digest();
    }

    private static ApexBankException required() {
        return new ApexBankException("STRONG_AUTHENTICATION_REQUIRED", HttpStatus.FORBIDDEN,
                "Current verification is required for this action.");
    }

    public enum TransferIntent {
        IMMEDIATE("TRANSFER"), MONEY_REQUEST("MONEY_REQUEST_ACCEPTANCE"),
        SCHEDULED_PAYMENT("SCHEDULED_PAYMENT_CREATION");

        private final String generation;

        TransferIntent(String generation) {
            this.generation = generation;
        }
    }

    public enum LoanAction {
        PAYMENT_ACCOUNT(OtpPurpose.CUSTOMER_LOAN_PAYMENT_ACCOUNT), EMI_PAYMENT(OtpPurpose.CUSTOMER_LOAN_EMI_PAYMENT),
        EARLY_CLOSURE(OtpPurpose.CUSTOMER_LOAN_EARLY_CLOSURE);

        private final OtpPurpose purpose;

        LoanAction(OtpPurpose purpose) {
            this.purpose = purpose;
        }
    }

    public enum CardAction {
        ACTIVATE(OtpPurpose.CUSTOMER_DEBIT_CARD_ACTIVATION),
        SET_PIN(OtpPurpose.CUSTOMER_DEBIT_CARD_PIN_MANAGEMENT),
        CHANGE_PIN(OtpPurpose.CUSTOMER_DEBIT_CARD_PIN_MANAGEMENT),
        BLOCK(OtpPurpose.CUSTOMER_DEBIT_CARD_SERVICING),
        UNBLOCK(OtpPurpose.CUSTOMER_DEBIT_CARD_SERVICING),
        UPDATE_CONTROLS(OtpPurpose.CUSTOMER_DEBIT_CARD_SERVICING),
        CHANGE_LIMIT(OtpPurpose.CUSTOMER_DEBIT_CARD_SERVICING),
        REPLACE_CARD(OtpPurpose.CUSTOMER_DEBIT_CARD_SERVICING),
        PURCHASE(OtpPurpose.CUSTOMER_DEBIT_CARD_SERVICING),
        CREDIT_ACTIVATE(OtpPurpose.CUSTOMER_CREDIT_CARD_ACTIVATION),
        CREDIT_SET_PIN(OtpPurpose.CUSTOMER_CREDIT_CARD_PIN),
        CREDIT_CHANGE_PIN(OtpPurpose.CUSTOMER_CREDIT_CARD_PIN),
        CREDIT_BLOCK(OtpPurpose.CUSTOMER_CREDIT_CARD_BLOCK),
        CREDIT_UNBLOCK(OtpPurpose.CUSTOMER_CREDIT_CARD_UNBLOCK),
        CREDIT_CONTROLS(OtpPurpose.CUSTOMER_CREDIT_CARD_CONTROLS),
        CREDIT_PURCHASE(OtpPurpose.CUSTOMER_CREDIT_CARD_PURCHASE),
        CREDIT_LIMIT(OtpPurpose.CUSTOMER_CREDIT_CARD_LIMIT),
        CREDIT_AUTOPAY(OtpPurpose.CUSTOMER_CREDIT_CARD_AUTOPAY),
        CREDIT_REPAYMENT(OtpPurpose.CUSTOMER_CREDIT_CARD_REPAYMENT),
        CREDIT_SETTLEMENT(OtpPurpose.CUSTOMER_CREDIT_CARD_CREDIT_SETTLEMENT),
        DEBIT_NUMBER_REVEAL(OtpPurpose.CUSTOMER_DEBIT_CARD_NUMBER_REVEAL),
        DEBIT_CVV_REVEAL(OtpPurpose.CUSTOMER_DEBIT_CARD_CVV_REVEAL),
        CREDIT_NUMBER_REVEAL(OtpPurpose.CUSTOMER_CREDIT_CARD_NUMBER_REVEAL),
        CREDIT_CVV_REVEAL(OtpPurpose.CUSTOMER_CREDIT_CARD_CVV_REVEAL);

        private final OtpPurpose purpose;

        CardAction(OtpPurpose purpose) {
            this.purpose = purpose;
        }
    }

    public enum Operation {
        SUSPEND(OtpPurpose.CUSTOMER_ACCOUNT_SUSPENSION), REACTIVATE(OtpPurpose.CUSTOMER_ACCOUNT_REACTIVATION);

        private final OtpPurpose purpose;

        Operation(OtpPurpose purpose) {
            this.purpose = purpose;
        }
    }

    public record Challenge(String status, UUID challengeId, Instant expiresAt, @JsonUnwrapped OtpChallengeTiming timing) {}

    private record Issued(IssuanceResult result, UUID stale, String status) {}
}
