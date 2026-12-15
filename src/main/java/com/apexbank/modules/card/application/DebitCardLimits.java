package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.card.application.DebitCardAccess.LockedCard;
import com.apexbank.modules.card.domain.CardLimitRequest;
import com.apexbank.modules.card.domain.CardLimitRequest.Status;
import com.apexbank.modules.card.domain.DebitCard;
import com.apexbank.modules.card.domain.Limits.Type;
import com.apexbank.modules.card.infrastructure.persistence.CardLimitRequestRepository;
import com.apexbank.modules.card.infrastructure.persistence.DebitCardRepository;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.domain.DebitCardPolicy;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.auth.application.otp.CustomerAccountOtp.CardAction.CHANGE_LIMIT;

@Service
public class DebitCardLimits {
    private static final Duration RETENTION = Duration.ofDays(1);
    private static final String CHANGE = "DEBIT_CARD_LIMIT_CHANGE";
    private static final String DECISION = "DEBIT_CARD_LIMIT_DECISION";

    private final DebitCardAccess access;
    private final AccountAccess accounts;
    private final DebitCardRepository cards;
    private final CardLimitRequestRepository requests;
    private final ManagerBranchAccess branches;
    private final BankConfigurationService configuration;
    private final AuditRecorder audit;
    private final IdempotencyService idempotency;
    private final ObjectProvider<CustomerAccountOtp> otp;
    private final JsonMapper json;
    private final TransactionTemplate transaction;

    DebitCardLimits(DebitCardAccess access, AccountAccess accounts, DebitCardRepository cards,
                    CardLimitRequestRepository requests, ManagerBranchAccess branches,
                    BankConfigurationService configuration, AuditRecorder audit, IdempotencyService idempotency,
                    ObjectProvider<CustomerAccountOtp> otp, JsonMapper json, PlatformTransactionManager transactions) {
        this.access = access;
        this.accounts = accounts;
        this.cards = cards;
        this.requests = requests;
        this.branches = branches;
        this.configuration = configuration;
        this.audit = audit;
        this.idempotency = idempotency;
        this.otp = otp;
        this.json = json;
        this.transaction = new TransactionTemplate(transactions);
    }

    public Submission submit(AuthenticatedIdentity actor, UUID cardId, Type type, BigDecimal amount,
                             UUID proof, String key, String ip) {
        var requested = amount(amount);
        String keyDigest = IdempotencyService.digestKey(key);
        var fingerprint = RequestFingerprint.builder(CHANGE).uuid("cardId", cardId)
                .text("limitType", type.name()).decimal("requestedLimit", requested.value()).build();
        var binding = RequestFingerprint.builder("DebitCardLimitChangeProof")
                .text("change", fingerprint.digest()).text("submission", keyDigest).build();
        var scope = Scope.authenticated(actor.userId(), CHANGE);
        Attempt attempt = transaction.execute(tx -> {
            var locked = access.lock(actor, cardId);
            if (proof == null) {
                var replay = idempotency.replaySnapshot(scope, key, fingerprint);
                if (replay.isPresent()) {
                    return readSubmission(replay.get());
                }
                var policy = configuration.getDebitCardPolicy();
                validateCard(locked, policy, access.now());
                validateInitiation(locked.card(), policy, type, requested);
                return new AwaitingVerification(generation(locked));
            }
            return readSubmission(idempotency.executeWithSnapshot(scope, key,
                    fingerprint, RETENTION, () -> {
                        var policy = configuration.getDebitCardPolicy();
                        validateCard(locked, policy, access.now());
                        validateInitiation(locked.card(), policy, type, requested);
                        verification().consumeCardAction(actor, cardId, CHANGE_LIMIT, binding, generation(locked), proof);
                        return apply(actor, locked, policy, type, requested, access.now());
                    }));
        });
        return switch (attempt) {
            case Submitted submitted -> submitted;
            case AwaitingVerification pending -> new VerificationRequired(verification().startCardAction(actor, cardId,
                    CHANGE_LIMIT, binding, ip, () -> {
                        var current = currentGeneration(actor, cardId);
                        if (!current.equals(pending.generation())) {
                            throw conflict("CARD_STATE_CHANGED", "The debit card changed. Retry the operation.");
                        }
                        return current;
                    }));
        };
    }

    public Challenge verify(AuthenticatedIdentity actor, UUID cardId, UUID challengeId, String code, String ip) {
        return verification().verifyCardAction(actor, cardId, CHANGE_LIMIT, challengeId, code, ip,
                () -> currentGeneration(actor, cardId));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Results list(AuthenticatedIdentity actor, UUID branchId, UUID customerId, UUID cardId,
                        Status status, Instant from, Instant until, Pageable page) {
        branches.requireAuthorizedBranch(actor, branchId);
        Instant now = access.now();
        var result = requests.list(branchId, customerId, cardId, from, until, status == null ? null : status.name(),
                now, page).map(request -> Details.of(request, branchId, now));
        return new Results(result.getContent(), result.getNumber(), result.getSize(),
                result.getTotalElements(), result.getTotalPages());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Details details(AuthenticatedIdentity actor, UUID branchId, UUID requestId) {
        branches.requireAuthorizedBranch(actor, branchId);
        return Details.of(requests.findAtBranch(requestId, branchId).orElseThrow(DebitCardLimits::notFound),
                branchId, access.now());
    }

    @Transactional
    public Details decide(AuthenticatedIdentity actor, UUID branchId, UUID requestId, Decision decision,
                          BigDecimal approved, String reason, String key) {
        UUID manager = branches.lockAuthorizedBranch(actor, branchId);
        UUID accountId = requests.findAccountAtBranch(requestId, branchId).orElseThrow(DebitCardLimits::notFound);
        var account = accounts.lockBranchDebitCardAccount(branchId, accountId);
        var request = requests.findAtBranch(requestId, branchId).orElseThrow(DebitCardLimits::notFound);
        var card = cards.lockById(request.getDebitCardId()).orElseThrow(DebitCardAccess::notFound);
        var approvedAmount = decision == Decision.APPROVE ? amount(approved) : null;
        if (decision == Decision.REJECT && approved != null) {
            throw invalidLimit();
        }
        String note = normalizeReason(reason);
        var fingerprint = RequestFingerprint.builder(DECISION).uuid("branchId", branchId)
                .uuid("requestId", requestId).text("decision", decision.name());
        if (approvedAmount != null) {
            fingerprint.decimal("approvedLimit", approvedAmount.value());
        }
        if (note != null) {
            fingerprint.text("reason", note);
        }

        var snapshot = idempotency.executeWithSnapshot(Scope.authenticated(actor.userId(), DECISION), key,
                fingerprint.build(), RETENTION, () -> {
                    Instant now = access.now();
                    if (request.statusAt(now) == Status.EXPIRED) {
                        throw conflict("REQUEST_ALREADY_EXPIRED", "The card limit request has expired.");
                    }
                    if (request.getStatus() != Status.PENDING) {
                        throw conflict("REQUEST_ALREADY_RESOLVED", "The card limit request has already been resolved.");
                    }
                    var policy = configuration.getDebitCardPolicy();
                    validateCard(new LockedCard(card, account), policy, now);
                    Type type = request.getLimitType();
                    var requested = new Money(request.getRequestedLimit());
                    if (approvedAmount != null) {
                        Money current = card.limits().get(type);
                        if (current.value().compareTo(request.getPreviousLimit()) != 0) {
                            throw conflict("CARD_STATE_CHANGED", "The effective limit changed since submission.");
                        }
                        validateLimit(card, policy, type, requested);
                        validateLimit(card, policy, type, approvedAmount);
                        if (approvedAmount.value().compareTo(current.value()) <= 0
                                || approvedAmount.value().compareTo(requested.value()) > 0) {
                            throw invalidLimit();
                        }
                        card.changeLimit(type, approvedAmount, now);
                    }
                    request.decide(manager, branchId, approvedAmount, note, now);
                    if (approvedAmount != null) {
                        invalidateIncompatible(actor, card, branchId, type, now);
                    }
                    record(actor, branchId, request, request.getStatus() == Status.APPROVED
                            ? "DEBIT_CARD_LIMIT_REQUEST_APPROVED" : "DEBIT_CARD_LIMIT_REQUEST_REJECTED",
                            state(card, type, "PENDING", requested),
                            state(card, type, request.getStatus().name(), approvedAmount == null ? requested : approvedAmount),
                            note);
                    return new Snapshot(requestId, json.writeValueAsString(Details.of(request, branchId, now)));
                });
        return json.readValue(snapshot.payload(), Details.class);
    }

    private Snapshot apply(AuthenticatedIdentity actor, LockedCard locked, DebitCardPolicy policy, Type type,
                           Money requested, Instant now) {
        validateCard(locked, policy, now);
        var card = locked.card();
        var branch = locked.account().branchId();
        var current = card.limits().get(type);
        int change = requested.value().compareTo(current.value());
        if (change == 0) {
            return submitted(card.getId(), new Submitted("UNCHANGED", DebitCardView.of(card, now), null));
        }

        if (change > 0) {
            var pending = requests.findPending(card.getId(), type);
            if (pending.isPresent()) {
                var previous = pending.get();
                if (previous.statusAt(now) == Status.PENDING) {
                    throw conflict("ACTIVE_LIMIT_REQUEST_EXISTS", "A limit request is already pending for this limit.");
                }
                previous.invalidate(now);
                requests.saveAndFlush(previous);
            }
            if (policy.requireManagerApprovalForLimitIncrease()) {
                var request = requests.saveAndFlush(CardLimitRequest.pending(card, locked.account().customerId(), branch,
                        type, requested, now, now.plus(Duration.ofHours(policy.limitRequestValidityHours()))));
                record(actor, branch, request, "DEBIT_CARD_LIMIT_REQUESTED", state(card, type, "EFFECTIVE", current),
                        state(card, type, "PENDING", requested), null);
                return submitted(request.getId(), new Submitted("PENDING_MANAGER_REVIEW", DebitCardView.of(card, now),
                        Details.of(request, branch, now)));
            }
        }

        card.changeLimit(type, requested, now);
        invalidateIncompatible(actor, card, branch, type, now);
        audit.recordActorEvent(actor.userId(), actor.role(), branch, "DEBIT_CARD_LIMIT_CHANGED", "DEBIT_CARD",
                card.getId().toString(), state(card, type, "EFFECTIVE", current),
                state(card, type, "EFFECTIVE", requested), null);
        return submitted(card.getId(), new Submitted("APPLIED", DebitCardView.of(card, now), null));
    }

    private void invalidateIncompatible(AuthenticatedIdentity actor, DebitCard card, UUID branchId, Type changed,
                                        Instant now) {
        for (var other : requests.findPending(card.getId())) {
            if (other.getLimitType() == changed || !fits(card, other.getLimitType(), new Money(other.getRequestedLimit()))) {
                var requested = new Money(other.getRequestedLimit());
                other.invalidate(now);
                if (other.getStatus() == Status.INVALIDATED) {
                    record(actor, branchId, other, "DEBIT_CARD_LIMIT_REQUEST_INVALIDATED",
                            state(card, other.getLimitType(), "PENDING", requested),
                            state(card, other.getLimitType(), "INVALIDATED", requested), null);
                }
            }
        }
    }

    private void validateInitiation(DebitCard card, DebitCardPolicy policy, Type type, Money amount) {
        if (!amount.equals(card.limits().get(type))) {
            validateLimit(card, policy, type, amount);
        }
        if (policy.requireManagerApprovalForLimitIncrease() && policy.limitRequestValidityHours() == null
                && amount.value().compareTo(card.limits().get(type).value()) > 0) {
            throw new ApexBankException("DEBIT_CARD_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Set the debit card limit request validity before requesting an increase.");
        }
    }

    private static Money amount(BigDecimal value) {
        if (value == null) {
            throw invalidLimit();
        }
        try {
            return Money.nonnegative(value);
        } catch (IllegalArgumentException invalid) {
            throw invalidLimit();
        }
    }

    private static void validateLimit(DebitCard card, DebitCardPolicy policy, Type type, Money amount) {
        var range = switch (type) {
            case DOMESTIC_PER_TRANSACTION -> policy.domesticTransaction();
            case DOMESTIC_MONTHLY -> policy.domesticMonthly();
            case INTERNATIONAL_PER_TRANSACTION -> policy.internationalTransaction();
            case INTERNATIONAL_MONTHLY -> policy.internationalMonthly();
        };
        if (amount.value().compareTo(range.minimum()) < 0 || amount.value().compareTo(range.maximum()) > 0
                || !fits(card, type, amount)) {
            throw invalidLimit();
        }
    }

    private static boolean fits(DebitCard card, Type type, Money amount) {
        try {
            card.limits().with(type, amount);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static void validateCard(LockedCard locked, DebitCardPolicy policy, Instant now) {
        var status = locked.card().statusAt(now);
        DebitCardAccess.requireUsable(status);
        if (status != DebitCard.Status.ACTIVE) {
            throw conflict("CARD_NOT_ACTIVE", "Activate the debit card first.");
        }
        DebitCardAccess.requireEligible(locked.account(), policy);
    }

    private String currentGeneration(AuthenticatedIdentity actor, UUID cardId) {
        var locked = access.lock(actor, cardId);
        validateCard(locked, configuration.getDebitCardPolicy(), access.now());
        return generation(locked);
    }

    private static String generation(LockedCard locked) {
        return CHANGE_LIMIT.name() + ":" + locked.activationGeneration() + ":" + locked.card().stateRevision();
    }

    private Snapshot submitted(UUID reference, Submitted result) {
        return new Snapshot(reference, json.writeValueAsString(result));
    }

    private Submitted readSubmission(Snapshot snapshot) {
        return json.readValue(snapshot.payload(), Submitted.class);
    }

    private CustomerAccountOtp verification() {
        var service = otp.getIfAvailable();
        if (service == null) {
            throw new ApexBankException("OTP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Debit card verification is temporarily unavailable.");
        }
        return service;
    }

    private void record(AuthenticatedIdentity actor, UUID branchId, CardLimitRequest request, String event,
                        AuditState before, AuditState after, String reason) {
        audit.recordActorEvent(actor.userId(), actor.role(), branchId, event, "CARD_LIMIT_REQUEST",
                request.getId().toString(), before, after, reason);
    }

    private static AuditState state(DebitCard card, Type type, String status, Money amount) {
        return AuditState.debitCardLimit(card.getId(), type.name(), status, amount);
    }

    private static String normalizeReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return null;
        }
        if (reason.length() > 500 || reason.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid limit decision reason.");
        }
        return reason.strip();
    }

    private static ApexBankException invalidLimit() {
        return new ApexBankException("INVALID_CARD_LIMIT", HttpStatus.UNPROCESSABLE_CONTENT,
                "The amount does not satisfy the applicable debit card limit rules.");
    }

    private static ApexBankException notFound() {
        return new ApexBankException("CARD_LIMIT_REQUEST_NOT_FOUND", HttpStatus.NOT_FOUND, "Card limit request not found.");
    }

    private static ApexBankException conflict(String code, String message) {
        return new ApexBankException(code, HttpStatus.CONFLICT, message);
    }

    public enum Decision { APPROVE, REJECT }

    public sealed interface Submission permits Submitted, VerificationRequired {}
    public record Submitted(String status, DebitCardView card, Details request) implements Submission, Attempt {}
    public record VerificationRequired(Challenge challenge) implements Submission {}
    private sealed interface Attempt permits Submitted, AwaitingVerification {}
    private record AwaitingVerification(String generation) implements Attempt {}
    public record Results(List<Details> items, int page, int pageSize, long totalElements, int totalPages) {}

    public record Details(UUID requestId, UUID cardId, UUID accountId, UUID customerId, UUID branchId,
                          UUID submittedBranchId, Type limitType, BigDecimal previousLimit, BigDecimal requestedLimit,
                          BigDecimal approvedLimit, Status status, Instant createdAt, Instant validTill,
                          UUID reviewedBy, UUID reviewedBranchId, Instant reviewedAt, String reviewReason) {
        static Details of(CardLimitRequest request, UUID branchId, Instant now) {
            return new Details(request.getId(), request.getDebitCardId(), request.getAccountId(), request.getCustomerId(),
                    branchId, request.getSubmittedBranchId(), request.getLimitType(), request.getPreviousLimit(),
                    request.getRequestedLimit(), request.getApprovedLimit(), request.statusAt(now), request.getCreatedAt(),
                    request.getValidTill(), request.getReviewedBy(), request.getReviewedBranchId(), request.getReviewedAt(),
                    request.getReviewReason());
        }
    }
}
