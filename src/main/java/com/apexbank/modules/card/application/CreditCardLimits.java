package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.card.domain.CardLimitRequest;
import com.apexbank.modules.card.domain.CardLimitRequest.Status;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.card.infrastructure.persistence.CardLimitRequestRepository;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.domain.CreditCardPolicy;
import com.apexbank.modules.customer.domain.identity.Customer;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.card.application.CreditCards.Action.LIMIT;

@Service
@RequiredArgsConstructor
public class CreditCardLimits {
    private static final Duration RETENTION = Duration.ofDays(1);
    private static final String CHANGE = "CREDIT_CARD_LIMIT_CHANGE";
    private static final String REVIEW = "CREDIT_CARD_LIMIT_DECISION";

    private final CreditCards cards;
    private final AccountAccess accounts;
    private final ManagerBranchAccess branches;
    private final CardLimitRequestRepository requests;
    private final BankConfigurationService configuration;
    private final AuditRecorder audit;
    private final IdempotencyService idempotency;
    private final EntityManager records;
    private final JsonMapper json;
    private final PlatformTransactionManager transactions;

    public Result submit(AuthenticatedIdentity actor, UUID cardId, Money amount, String reason, UUID proof,
                         String key, String ip) {
        var fingerprint = fingerprint(CHANGE, cardId, amount, reason);
        var scope = Scope.authenticated(actor.userId(), CHANGE);
        String keyDigest = IdempotencyService.digestKey(key);
        UUID branch = cards.readSnapshot(() -> cards.read(actor, cardId).reviewBranchForLimit());
        var transaction = new TransactionTemplate(transactions);
        var checked = transaction.execute(tx -> {
            branches.requireActiveBranchForApplication(branch);
            CreditCard card = cards.lock(actor, cardId);
            requireReviewBranch(card, branch);
            var replay = idempotency.replaySnapshot(scope, key, fingerprint);
            if (replay.isPresent()) {
                return new Retained(outcome(replay.get()));
            }
            var policy = configuration.getCreditCardPolicy();
            validate(card, amount, policy, cards.now());
            var binding = RequestFingerprint.builder("CreditCardLimitProof").text("request", fingerprint.digest())
                    .text("submission", keyDigest).build();
            return new NeedsChange(binding, CreditCards.generation(card, LIMIT));
        });
        if (checked instanceof Retained retained) {
            return retained.outcome();
        }
        var pending = (NeedsChange) checked;
        if (proof == null) {
            return new Pending(cards.otp().startCardAction(actor, cardId, LIMIT.proofAction, pending.binding(), ip, () -> {
                var card = cards.lock(actor, cardId);
                validate(card, amount, configuration.getCreditCardPolicy(), cards.now());
                return CreditCards.requireGeneration(card, LIMIT, pending.generation());
            }));
        }
        return transaction.execute(tx -> {
            branches.requireActiveBranchForApplication(branch);
            UUID owner = accounts.lockCustomer(actor);
            boolean eligible = accounts.hasActiveAccountInBranch(owner, branch);
            CreditCard card = cards.lock(actor, cardId);
            requireReviewBranch(card, branch);
            return outcome(idempotency.executeWithSnapshot(scope, key, fingerprint, RETENTION, () ->
                    change(actor, card, amount, reason, proof, pending, eligible)));
        });
    }

    private Snapshot change(AuthenticatedIdentity actor, CreditCard card, Money amount, String reason, UUID proof,
                            NeedsChange pending, boolean eligible) {
        var policy = configuration.getCreditCardPolicy();
        var now = cards.now();
        validate(card, amount, policy, now);
        CreditCards.requireGeneration(card, LIMIT, pending.generation());
        boolean increase = amount.value().compareTo(card.getCreditLimit()) > 0;
        if (increase && !eligible) {
            throw CreditCards.conflict("CARD_NOT_ELIGIBLE", "An active account in the review branch is required.");
        }
        var existing = requests.findByCreditCardIdAndStatus(card.getId(), Status.PENDING);
        existing.ifPresent(request -> {
            if (increase && request.statusAt(now) == Status.PENDING) {
                throw CreditCards.conflict("ACTIVE_LIMIT_REQUEST_EXISTS", "A credit card limit request is already pending.");
            }
            request.invalidate(now);
            records.flush();
        });
        cards.otp().consumeCardAction(actor, card.getId(), LIMIT.proofAction, pending.binding(), pending.generation(), proof);
        CardLimitRequest request = null;
        if (increase && policy.requireManagerApprovalForLimitIncrease()) {
            request = CardLimitRequest.pending(card, amount, reason, now, now.plus(Duration.ofHours(policy.limitRequestValidityHours())));
            requests.saveAndFlush(request);
        } else {
            card.changeLimit(amount, now);
        }
        audit.recordActorEvent(actor.userId(), actor.role(), card.reviewBranchForLimit(),
                request == null ? "CREDIT_CARD_LIMIT_CHANGED" : "CREDIT_CARD_LIMIT_REQUESTED", "CREDIT_CARD",
                card.getId().toString(), null, null, reason);
        var changed = new Outcome(card.getCreditLimit(), request == null ? null : details(request, now));
        return new Snapshot(request == null ? card.getId() : request.getId(), json.writeValueAsString(changed));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(AuthenticatedIdentity actor, UUID cardId, Filter filter) {
        var card = cards.read(actor, cardId);
        return list(null, card.getCustomerId(), cardId, filter);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail get(AuthenticatedIdentity actor, UUID cardId, UUID requestId) {
        cards.read(actor, cardId);
        return details(requests.findByIdAndCreditCardId(requestId, cardId).orElseThrow(CreditCardLimits::notFound), cards.now());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page managerList(AuthenticatedIdentity actor, UUID branchId, UUID customerId, UUID cardId, Filter filter) {
        branches.requireAuthorizedBranch(actor, branchId);
        return list(branchId, customerId, cardId, filter);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail managerGet(AuthenticatedIdentity actor, UUID branchId, UUID requestId) {
        branches.requireAuthorizedBranch(actor, branchId);
        return details(requests.findCreditAtBranch(requestId, branchId).orElseThrow(CreditCardLimits::notFound), cards.now());
    }

    @Transactional
    public Detail decide(AuthenticatedIdentity actor, UUID branchId, UUID requestId, CreditCardApplications.Decision decision,
                         Money approved, String reason, String key) {
        UUID managerId = branches.lockAuthorizedBranch(actor, branchId);
        var scope = requests.findCreditReviewTarget(requestId, branchId).orElseThrow(CreditCardLimits::notFound);
        records.find(Customer.class, scope.getCustomerId(), LockModeType.PESSIMISTIC_WRITE);
        requests.findCreditAtBranch(requestId, branchId).orElseThrow(CreditCardLimits::notFound);
        var fingerprint = RequestFingerprint.builder(REVIEW).uuid("branchId", branchId).uuid("requestId", requestId)
                .text("decision", decision.name()).text("terms", fingerprint(REVIEW, requestId, approved, reason).digest()).build();
        var result = idempotency.executeWithSnapshot(Scope.authenticated(actor.userId(), REVIEW), key, fingerprint,
                RETENTION, () -> review(actor, branchId, managerId, requestId, decision, approved, reason));
        return json.readValue(result.payload(), Detail.class);
    }

    private Snapshot review(AuthenticatedIdentity actor, UUID branchId, UUID managerId, UUID requestId,
                            CreditCardApplications.Decision decision, Money approved, String reason) {
        var target = requests.findCreditReviewTarget(requestId, branchId).orElseThrow(CreditCardLimits::notFound);
        records.find(Customer.class, target.getCustomerId(), LockModeType.PESSIMISTIC_WRITE);
        boolean eligible = decision == CreditCardApplications.Decision.REJECT
                || accounts.hasActiveAccountInBranch(target.getCustomerId(), branchId);
        var card = records.find(CreditCard.class, target.getCreditCardId(), LockModeType.PESSIMISTIC_WRITE);
        var request = requests.lockCreditAtBranch(requestId, branchId).orElseThrow(CreditCardLimits::notFound);
        if (request.getStatus() == Status.PENDING) {
            requireReviewBranch(card, branchId);
        }
        var now = cards.now();
        if (request.statusAt(now) == Status.EXPIRED) {
            throw CreditCards.conflict("REQUEST_ALREADY_EXPIRED", "The limit request has expired.");
        }
        if (request.statusAt(now) != Status.PENDING) {
            throw CreditCards.conflict("REQUEST_ALREADY_RESOLVED", "The limit request is already resolved.");
        }
        if (decision == CreditCardApplications.Decision.APPROVE) {
            if (!eligible) {
                throw CreditCards.conflict("CARD_NOT_ELIGIBLE", "An active account in the review branch is required.");
            }
            var policy = configuration.getCreditCardPolicy();
            validate(card, new Money(request.getRequestedLimit()), policy, now);
            if (approved == null || approved.value().compareTo(card.getCreditLimit()) <= 0
                    || approved.value().compareTo(request.getRequestedLimit()) > 0
                    || approved.value().compareTo(request.getPreviousLimit()) <= 0) {
                throw invalidLimit();
            }
            validate(card, approved, policy, now);
            card.changeLimit(approved, now);
        } else if (approved != null) {
            throw invalidLimit();
        }
        request.decide(managerId, branchId, approved, reason, now);
        audit.recordActorEvent(actor.userId(), actor.role(), branchId,
                approved == null ? "CREDIT_CARD_LIMIT_REQUEST_REJECTED" : "CREDIT_CARD_LIMIT_REQUEST_APPROVED",
                "CARD_LIMIT_REQUEST", requestId.toString(), null, null, reason);
        return new Snapshot(requestId, json.writeValueAsString(details(request, now)));
    }

    private Page list(UUID branch, UUID owner, UUID card, Filter filter) {
        var now = cards.now();
        var page = requests.listCredit(branch, owner, card, filter.from(), filter.until(), filter.status(), now, filter.page());
        return new Page(page.map(row -> details(row, now)).getContent(), page.getNumber(), page.getSize(), page.getTotalElements(),
                page.getTotalPages());
    }

    private static Detail details(CardLimitRequest request, Instant now) {
        return new Detail(request.getId(), request.getCreditCardId(), request.getCustomerId(), request.getSubmittedBranchId(), request.reviewBranch(),
                request.getPreviousLimit(), request.getRequestedLimit(), request.getRequestReason(), request.getApprovedLimit(),
                request.statusAt(now).name(),
                request.getValidTill(), request.getCreatedAt(), request.getReviewedAt(), request.getReviewReason());
    }

    private static void requireReviewBranch(CreditCard card, UUID branch) {
        if (!card.reviewBranchForLimit().equals(branch)) {
            throw CreditCards.conflict("CARD_STATE_CHANGED", "The card limit review branch changed. Retry this action.");
        }
    }

    private static void validate(CreditCard card, Money limit, CreditCardPolicy policy, Instant now) {
        CreditCards.requireActionState(card, LIMIT, now);
        if (limit.value().compareTo(policy.creditLimit().minimum()) < 0 || limit.value().compareTo(policy.creditLimit().maximum()) > 0
                || limit.value().compareTo(card.getOutstandingAmount()) < 0 || limit.value().compareTo(card.getCreditLimit()) == 0) {
            throw invalidLimit();
        }
    }

    private static RequestFingerprint fingerprint(String operation, UUID id, Money limit, String reason) {
        var builder = RequestFingerprint.builder(operation).uuid("id", id);
        if (limit == null) {
            builder.absent("limit");
        } else {
            builder.decimal("limit", limit.value());
        }
        return (reason == null ? builder.absent("reason") : builder.text("reason", reason)).build();
    }

    private Outcome outcome(Snapshot snapshot) {
        return json.readValue(snapshot.payload(), Outcome.class);
    }

    private static ApexBankException invalidLimit() {
        return new ApexBankException("INVALID_CARD_LIMIT", HttpStatus.UNPROCESSABLE_CONTENT, "The credit limit is not permitted.");
    }

    private static ApexBankException notFound() {
        return new ApexBankException("CARD_LIMIT_REQUEST_NOT_FOUND", HttpStatus.NOT_FOUND, "Credit card limit request not found.");
    }

    private sealed interface Attempt permits Retained, NeedsChange {}
    private record Retained(Outcome outcome) implements Attempt {}
    private record NeedsChange(RequestFingerprint binding, String generation) implements Attempt {}

    public sealed interface Result permits Outcome, Pending {}
    public record Outcome(BigDecimal creditLimit, Detail request) implements Result {}
    public record Pending(Challenge verification) implements Result {}
    public record Detail(UUID requestId, UUID cardId, UUID customerId, UUID submittedBranchId, UUID reviewBranchId, BigDecimal previousLimit,
                         BigDecimal requestedLimit, String requestReason, BigDecimal approvedLimit, String status, Instant validTill,
                         Instant createdAt, Instant reviewedAt, String reviewReason) {}
    public record Page(List<Detail> items, int page, int pageSize, long totalElements, int totalPages) {}
    public record Filter(Instant from, Instant until, String status, Pageable page) {}
}
