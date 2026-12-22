package com.apexbank.modules.account.application.closure;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.account.application.branchtransfer.BranchTransferExpiry;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.application.lifecycle.AccountPaymentSourceCheck;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentLifecycle;
import com.apexbank.modules.account.domain.AccountClosureRequest;
import com.apexbank.modules.account.domain.AccountClosureRequest.Status;
import com.apexbank.modules.account.infrastructure.persistence.AccountClosureRequestRepository;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.apexbank.shared.notification.NotificationType;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AccountClosures {
    private static final String REQUESTED = "ACCOUNT_CLOSURE_REQUESTED";
    private static final String DECISION = "ACCOUNT_CLOSURE_DECISION";
    private static final Duration RETENTION = Duration.ofDays(1);

    private final AccountAccess access;
    private final AccountExpiry expiry;
    private final BranchTransferExpiry branchTransfers;
    private final AccountClosureRequestRepository requests;
    private final ManagerBranchAccess branches;
    private final BankConfigurationService configuration;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final ScheduledPaymentLifecycle schedules;
    private final org.springframework.context.ApplicationEventPublisher events;

    @Transactional
    public Details create(AuthenticatedIdentity actor, UUID accountId, String reason, String key) {
        var account = access.lockOwnedAccount(actor, accountId);
        String note = normalizeReason(reason);
        var fingerprint = RequestFingerprint.builder(REQUESTED).uuid("accountId", accountId);
        addReason(fingerprint, note);
        var result = idempotency.execute(IdempotencyService.Scope.authenticated(actor.userId(), REQUESTED),
                key, fingerprint.build(), RETENTION, () -> {
                    Instant now = expiry.now();
                    expiry.reconcile(account, now);
                    requireEligible(account);
                    branchTransfers.requireNoOpenTransfer(accountId, branchTransfers.now());
                    events.publishEvent(new AccountPaymentSourceCheck(accountId, AccountPaymentSourceCheck.Operation.CLOSURE));
                    requests.removeExpiredForAccount(accountId, now);
                    if (requests.existsByAccountIdAndStatus(accountId, Status.PENDING)) {
                        throw conflict("ACTIVE_CLOSURE_REQUEST_EXISTS", "An active closure request already exists.");
                    }
                    var request = requests.saveAndFlush(AccountClosureRequest.request(account, note, now,
                            now.plus(configuration.getAccountClosureRequestValidity())));
                    record(actor, account, request, REQUESTED, null, AuditState.accountClosureRequest(account.getId(), "PENDING"), note);
                    return request.getId();
                });
        return requests.findById(result.resultReference()).filter(request -> !request.expiredAt(expiry.now()))
                .map(Details::from).orElseThrow(() -> conflict("REQUEST_STATE_CONFLICT",
                        "The original closure request is no longer available."));
    }

    @Transactional
    public void cancel(AuthenticatedIdentity actor, UUID requestId) {
        UUID owner = access.lockCustomer(actor);
        UUID accountId = scopedAccount(requestId, owner, null);
        var account = access.lockOwnedAccount(owner, accountId);
        var request = requests.findForUpdate(requestId).orElseThrow(AccountClosures::notFound);
        if (request.expiredAt(expiry.now()) || request.getStatus() != Status.PENDING) {
            throw conflict("CLOSURE_REQUEST_NOT_CANCELLABLE", "The closure request is no longer cancellable.");
        }
        requests.delete(request);
        record(actor, account, request, "ACCOUNT_CLOSURE_REQUEST_CANCELLED", AuditState.accountClosureRequest(account.getId(), "PENDING"),
                AuditState.accountClosureRequest(account.getId(), "CANCELLED"), null);
    }

    @Transactional
    public Details decide(AuthenticatedIdentity actor, UUID branchId, UUID requestId, Decision decision,
                          String reason, String key) {
        UUID manager = branches.lockAuthorizedBranch(actor, branchId);
        UUID accountId = scopedAccount(requestId, null, branchId);
        var account = access.lockAccountAtBranch(branchId, accountId);
        var request = requests.findForUpdate(requestId).orElseThrow(() ->
                conflict("REQUEST_STATE_CONFLICT", "The closure request was removed before the decision."));
        String note = normalizeReason(reason);
        var fingerprint = RequestFingerprint.builder(DECISION).uuid("branchId", branchId)
                .uuid("requestId", requestId).text("decision", decision.name());
        addReason(fingerprint, note);
        idempotency.execute(IdempotencyService.Scope.authenticated(actor.userId(), DECISION),
                key, fingerprint.build(), RETENTION, () -> {
                    Instant now = expiry.now();
                    if (request.expiredAt(now)) {
                        throw conflict("REQUEST_ALREADY_EXPIRED", "The closure request has expired.");
                    }
                    if (request.getStatus() != Status.PENDING) {
                        throw conflict("REQUEST_ALREADY_RESOLVED", "The closure request has already been resolved.");
                    }
                    boolean approve = decision == Decision.APPROVE;
                    if (approve) {
                        expiry.reconcile(account, now);
                        requireEligible(account);
                        branchTransfers.requireNoOpenTransfer(accountId, branchTransfers.now());
                        events.publishEvent(new AccountPaymentSourceCheck(accountId, AccountPaymentSourceCheck.Operation.CLOSURE));
                        var deadline = now.plus(configuration.getAccountClosureCoolingPeriod());
                        schedules.removeForClosureApproval(actor, account);
                        account.beginClosureCooling(now, deadline);
                    }
                    request.decide(approve, manager, note, now);
                    audit.recordActorOutcome(actor.userId(), actor.role(), branchId,
                            approve ? "ACCOUNT_CLOSURE_APPROVED" : "ACCOUNT_CLOSURE_REJECTED",
                            "ACCOUNT_CLOSURE_REQUEST", requestId.toString(), AuditState.accountClosureRequest(account.getId(), "PENDING"),
                            AuditState.accountClosureRequest(account.getId(), request.getStatus().name()), note,
                            AuditCommunication.customer(NotificationType.ACCOUNT_CLOSURE_DECIDED, account.getCustomerId(), requestId));
                    return requestId;
                });
        return Details.from(request);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Results listCustomer(AuthenticatedIdentity actor, UUID accountId, Status status, Pageable page) {
        return list(access.requireReadableCustomer(actor), null, accountId, status, page);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Results listManager(AuthenticatedIdentity actor, UUID branchId, UUID customer, UUID accountId,
                               Status status, Pageable page) {
        branches.requireAuthorizedBranch(actor, branchId);
        return list(customer, branchId, accountId, status, page);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Details customerDetails(AuthenticatedIdentity actor, UUID requestId) {
        scopedAccount(requestId, access.requireReadableCustomer(actor), null);
        return details(requestId);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Details managerDetails(AuthenticatedIdentity actor, UUID branchId, UUID requestId) {
        branches.requireAuthorizedBranch(actor, branchId);
        scopedAccount(requestId, null, branchId);
        return details(requestId);
    }

    @Transactional
    public int removeExpiredBatch() {
        return requests.removeExpiredBatch(expiry.now());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public int removeExpiredBatch(Instant cutoff, int batchSize) {
        return requests.removeExpiredBatch(cutoff, batchSize);
    }

    private Results list(UUID owner, UUID branch, UUID accountId, Status status, Pageable page) {
        var rows = requests.list(owner, branch, accountId, status, expiry.now(), page).map(Details::from);
        return new Results(rows.getContent(), page.getPageNumber(), page.getPageSize(),
                rows.getTotalElements(), rows.getTotalPages());
    }

    private Details details(UUID requestId) {
        Instant now = expiry.now();
        return requests.findById(requestId).filter(request -> !request.expiredAt(now)).map(Details::from)
                .orElseThrow(AccountClosures::notFound);
    }

    private UUID scopedAccount(UUID requestId, UUID owner, UUID branch) {
        return requests.findScopedAccount(requestId, owner, branch).orElseThrow(AccountClosures::notFound);
    }

    private static void requireEligible(Account account) {
        if (account.getStatus() != Account.Status.ACTIVE || account.balance().value().signum() != 0) {
            throw conflict("ACCOUNT_NOT_ELIGIBLE_FOR_CLOSURE", "Closure requires an active account with zero balance.");
        }
    }

    private void record(AuthenticatedIdentity actor, Account account, AccountClosureRequest request, String action,
                        AuditState oldState, AuditState newState, String note) {
        audit.recordActorEvent(actor.userId(), actor.role(), account.getBranchId(), action, "ACCOUNT_CLOSURE_REQUEST",
                request.getId().toString(), oldState, newState, note);
    }

    private static void addReason(RequestFingerprint.Builder fingerprint, String reason) {
        if (reason == null) {
            fingerprint.absent("reason");
        } else {
            fingerprint.text("reason", reason);
        }
    }

    private static String normalizeReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return null;
        }
        if (reason.length() > 500 || reason.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApexBankException("REQUEST_VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid closure request reason.");
        }
        return reason.strip();
    }

    private static ApexBankException notFound() {
        return new ApexBankException("CLOSURE_REQUEST_NOT_FOUND", HttpStatus.NOT_FOUND, "Closure request not found.");
    }

    private static ApexBankException conflict(String code, String message) {
        return new ApexBankException(code, HttpStatus.CONFLICT, message);
    }

    public enum Decision { APPROVE, REJECT }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Details(UUID requestId, UUID accountId, UUID customerId, Status status, Instant createdAt,
                          Instant validTill, String reason, UUID reviewedBy, Instant reviewedAt, String reviewReason) {
        private static Details from(AccountClosureRequest request) {
            return new Details(request.getId(), request.getAccountId(), request.getCustomerId(), request.getStatus(),
                    request.getCreatedAt(), request.getValidTill(), request.getReason(), request.getReviewedBy(),
                    request.getReviewedAt(), request.getReviewReason());
        }
    }

    public record Results(List<Details> items, int page, int pageSize, long totalElements, int totalPages) {}
}
