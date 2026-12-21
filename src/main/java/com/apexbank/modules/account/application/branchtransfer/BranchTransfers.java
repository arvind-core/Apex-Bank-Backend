package com.apexbank.modules.account.application.branchtransfer;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.account.application.branchtransfer.BranchTransferViews.Details;
import com.apexbank.modules.account.application.branchtransfer.BranchTransferViews.Filter;
import com.apexbank.modules.account.application.branchtransfer.BranchTransferViews.Page;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.AccountClosureRequest;
import com.apexbank.modules.account.domain.BranchTransferRequest;
import com.apexbank.modules.account.domain.BranchTransferRequest.Status;
import com.apexbank.modules.account.infrastructure.persistence.AccountClosureRequestRepository;
import com.apexbank.modules.account.infrastructure.persistence.BranchTransferReadStore;
import com.apexbank.modules.account.infrastructure.persistence.BranchTransferRequestRepository;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.notification.NotificationType;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class BranchTransfers {
    private static final String ENTITY = "BRANCH_TRANSFER_REQUEST";
    private static final String CREATE = "BRANCH_TRANSFER_REQUESTED";
    private static final String REVIEW = "BRANCH_TRANSFER_REVIEW";
    private static final String CANCEL = "BRANCH_TRANSFER_CANCELLED";
    private static final Duration RETENTION = Duration.ofDays(1);

    private final AccountAccess accounts;
    private final ManagerBranchAccess branches;
    private final BranchTransferRequestRepository requests;
    private final BranchTransferReadStore reads;
    private final AccountClosureRequestRepository closures;
    private final AccountExpiry accountExpiry;
    private final BranchTransferExpiry expiry;
    private final DebitCardConfiguration configuration;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final JsonMapper json;

    @Transactional
    public Details create(AuthenticatedIdentity actor, UUID accountId, UUID destination, String reason, String key) {
        if (actor == null || !"CUSTOMER".equals(actor.role())) {
            accounts.lockCustomer(actor);
        }
        UUID observedSource = reads.ownedAccountBranch(actor.userId(), accountId).orElse(null);
        var activeBranches = observedSource == null ? java.util.List.<ManagerBranchAccess.ManagedBranch>of()
                : branches.lockActiveBranches(observedSource, destination);
        var account = accounts.lockOwnedAccount(actor, accountId);
        String note = reason(reason, false);
        var fingerprint = RequestFingerprint.builder(CREATE).uuid("accountId", accountId).uuid("destinationBranchId", destination);
        return retain(actor, CREATE, key, withReason(fingerprint, note), () -> {
            if (!account.getBranchId().equals(observedSource)) {
                throw conflict("BRANCH_TRANSFER_STATE_CONFLICT", "The account branch changed. Try again with its current branch.");
            }
            if (destination.equals(observedSource)) {
                throw conflict("BRANCH_TRANSFER_SAME_BRANCH", "Choose a destination other than the current branch.");
            }
            if (activeBranches.size() != 2) {
                throw conflict("BRANCH_TRANSFER_BRANCH_UNAVAILABLE", "Both branches must be active and managed.");
            }
            if (activeBranches.getFirst().managerId().equals(activeBranches.getLast().managerId())) {
                throw conflict("BRANCH_TRANSFER_SHARED_MANAGER", "The two branches must have different Managers.");
            }
            branches.requireAvailableForNewWork(observedSource);
            branches.requireAvailableForNewWork(destination);
            accountExpiry.reconcile(account);
            if (account.getStatus() != Account.Status.ACTIVE) {
                throw conflict("ACCOUNT_NOT_ELIGIBLE_FOR_BRANCH_TRANSFER", "Only an active account can move to another branch.");
            }
            if (closures.existsByAccountIdAndStatusAndValidTillAfter(accountId, AccountClosureRequest.Status.PENDING,
                    accountExpiry.now())) {
                throw conflict("ACTIVE_CLOSURE_REQUEST_EXISTS", "The account has a pending closure request.");
            }
            var policy = configuration.branchTransferValidity();
            var now = expiry.now();
            expiry.requireNoOpenTransfer(accountId, now);
            var request = requests.saveAndFlush(BranchTransferRequest.submit(account, destination, note, now,
                    now.plus(policy.policy().validity()), policy.version()));
            audit.recordActorEvent(actor.userId(), actor.role(), observedSource, CREATE, ENTITY, request.getId().toString());
            return request.getId();
        });
    }

    @Transactional
    public void cancel(AuthenticatedIdentity actor, UUID requestId) {
        UUID owner = accounts.lockCustomer(actor);
        var route = reads.route(requestId).filter(value -> owner.equals(value.customerId())).orElseThrow(BranchTransfers::notFound);
        accounts.lockOwnedAccount(owner, route.accountId());
        var request = requests.findForUpdate(requestId).orElseThrow(BranchTransfers::notFound);
        if (request.getStatus() == Status.CANCELLED) {
            return;
        }
        var now = expiry.now();
        if (!request.cancellableAt(now)) {
            throw conflict("BRANCH_TRANSFER_NOT_CANCELLABLE", "The branch transfer is no longer cancellable.");
        }
        request.cancel(now);
        audit.recordActorEvent(actor.userId(), actor.role(), route.sourceBranch(), CANCEL, ENTITY, requestId.toString());
    }

    @Transactional
    public Details decide(AuthenticatedIdentity actor, UUID branch, UUID requestId, Decision decision, String reason, String key) {
        var assignment = branches.lockAuthorizedAssignment(actor, branch);
        String note = reason(reason, decision == Decision.REJECT);
        var fingerprint = RequestFingerprint.builder(REVIEW).uuid("branchId", branch).uuid("requestId", requestId)
                .uuid("assignmentId", assignment.assignmentId()).text("decision", decision.name());
        return retain(actor, REVIEW, key, withReason(fingerprint, note), () -> {
            var route = reads.route(requestId).orElseThrow(BranchTransfers::notFound);
            if (!branch.equals(route.sourceBranch()) && !branch.equals(route.destinationBranch())) {
                throw notFound();
            }
            var account = accounts.lockOwnedAccount(route.customerId(), route.accountId());
            var request = requests.findForUpdate(requestId).orElseThrow(BranchTransfers::notFound);
            if (!branch.equals(request.reviewBranch())) {
                throw notFound();
            }
            var now = expiry.now();
            if (!request.cancellableAt(now)) {
                throw conflict("BRANCH_TRANSFER_STATE_CONFLICT", "The branch transfer request has expired.");
            }
            if (decision == Decision.APPROVE && (!account.getBranchId().equals(route.sourceBranch())
                    || account.getStatus() != Account.Status.ACTIVE)) {
                throw conflict("BRANCH_TRANSFER_STATE_CONFLICT", "The account is no longer eligible for approval.");
            }
            if (decision == Decision.APPROVE && assignment.managerId().equals(request.getSourceManagerId())) {
                throw conflict("BRANCH_TRANSFER_SHARED_MANAGER", "The destination approval requires a different Manager.");
            }
            request.review(branch, assignment.managerId(), assignment.assignmentId(), decision == Decision.APPROVE, note, now);
            requests.flush();
            var event = switch (request.getStatus()) {
                case REJECTED -> "BRANCH_TRANSFER_REJECTED";
                case SCHEDULED -> "BRANCH_TRANSFER_SCHEDULED";
                default -> "BRANCH_TRANSFER_SOURCE_APPROVED";
            };
            audit.recordActorOutcome(actor.userId(), actor.role(), branch, event, ENTITY, requestId.toString(),
                    AuditCommunication.customer(NotificationType.BRANCH_TRANSFER_DECIDED, route.customerId(), requestId));
            return requestId;
        });
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Details customerDetails(AuthenticatedIdentity actor, UUID id) {
        return reads.get(id, accounts.requireReadableCustomer(actor), false, expiry.now()).orElseThrow(BranchTransfers::notFound);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Details managerDetails(AuthenticatedIdentity actor, UUID branch, UUID id) {
        branches.requireAuthorizedBranch(actor, branch);
        return reads.get(id, branch, true, expiry.now()).orElseThrow(BranchTransfers::notFound);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page listCustomer(AuthenticatedIdentity actor, Filter filter) {
        return reads.list(accounts.requireReadableCustomer(actor), false, filter, expiry.now());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page listManager(AuthenticatedIdentity actor, UUID branch, Filter filter) {
        branches.requireAuthorizedBranch(actor, branch);
        return reads.list(branch, true, filter, expiry.now());
    }

    private Details retain(AuthenticatedIdentity actor, String operation, String key, RequestFingerprint fingerprint,
                           Supplier<UUID> action) {
        var retained = idempotency.executeWithSnapshot(Scope.authenticated(actor.userId(), operation), key, fingerprint,
                RETENTION, () -> {
                    UUID id = action.get();
                    var details = reads.result(id).orElseThrow();
                    return new Snapshot(id, json.writeValueAsString(details));
                });
        return json.readValue(retained.payload(), Details.class);
    }

    private static RequestFingerprint withReason(RequestFingerprint.Builder builder, String note) {
        return (note == null ? builder.absent("reason") : builder.text("reason", note)).build();
    }

    private static String reason(String reason, boolean required) {
        if (reason != null && (reason.length() > 500 || reason.codePoints().anyMatch(Character::isISOControl))
                || required && (reason == null || reason.isBlank())) {
            throw new ApexBankException("REQUEST_VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Provide a valid reason.");
        }
        return reason == null || reason.isBlank() ? null : reason.strip();
    }

    private static ApexBankException notFound() {
        return new ApexBankException("BRANCH_TRANSFER_NOT_FOUND", HttpStatus.NOT_FOUND, "Branch transfer request not found.");
    }

    private static ApexBankException conflict(String code, String message) {
        return new ApexBankException(code, HttpStatus.CONFLICT, message);
    }

    public enum Decision { APPROVE, REJECT }
}
