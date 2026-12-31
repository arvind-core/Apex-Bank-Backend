package com.apexbank.modules.account.application.branchtransfer;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.AccountClosureRequest;
import com.apexbank.modules.account.domain.BranchTransferRequest;
import com.apexbank.modules.account.infrastructure.persistence.AccountClosureRequestRepository;
import com.apexbank.modules.account.infrastructure.persistence.AccountRepository;
import com.apexbank.modules.account.infrastructure.persistence.BranchTransferReadStore;
import com.apexbank.modules.account.infrastructure.persistence.BranchTransferReadStore.Due;
import com.apexbank.modules.account.infrastructure.persistence.BranchTransferRequestRepository;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.customer.application.profile.RouteProfileChangeReviews;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.shared.notification.NotificationType;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntSupplier;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class BranchTransferExecution {
    private static final Duration SLOT_LIMIT = Duration.ofHours(24);
    private static final int PAGE_SIZE = 50;
    private static final int MAX_PAGES = 4;
    private static final int MIN_REMAINING_MILLIS = 8_000;
    private static final String ENTITY = "BRANCH_TRANSFER_REQUEST";
    private static final Set<String> CONTENDED = Set.of("55P03", "40P01", "40001");

    private final BranchTransferExpiry time;
    private final BranchTransferReadStore reads;
    private final BranchTransferRequestRepository requests;
    private final AccountRepository accounts;
    private final AccountClosureRequestRepository closures;
    private final ManagerBranchAccess branches;
    private final RelocateAccount relocation;
    private final RouteProfileChangeReviews profileReviews;
    private final AuditRecorder audit;
    private final ApplicationEventPublisher events;
    private final PlatformTransactionManager transactions;
    private final JdbcClient jdbc;

    public void process(Instant plannedSlot, IntSupplier remaining) {
        process(plannedSlot, remaining, false);
    }

    /** A claimed database wake can defer its original slot even after a long outage. */
    public void processWake(Instant plannedSlot, IntSupplier remaining) {
        process(java.util.Objects.requireNonNull(plannedSlot), remaining, true);
    }

    private void process(Instant plannedSlot, IntSupplier remaining, boolean databaseWake) {
        Instant observed = time.now();
        if (plannedSlot != null && (!plannedSlot.atZone(BranchTransferRequest.BUSINESS_ZONE).toLocalTime()
                .equals(BranchTransferRequest.WINDOW_OPEN) || observed.isBefore(plannedSlot)
                || (!databaseWake && !observed.isBefore(plannedSlot.plus(SLOT_LIMIT))))) {
            return;
        }
        if (plannedSlot != null) {
            time.removeExpiredBatch();
        }
        var transaction = new TransactionTemplate(transactions);
        transaction.setTimeout(5);
        Due cursor = new Due(new UUID(0, 0), Instant.EPOCH);
        for (int page = 0; page < MAX_PAGES && remaining.getAsInt() >= MIN_REMAINING_MILLIS; page++) {
            var candidates = databaseWake ? reads.due(observed, cursor, PAGE_SIZE, plannedSlot)
                    : reads.due(observed, cursor, PAGE_SIZE);
            for (var candidate : candidates) {
                if (remaining.getAsInt() < MIN_REMAINING_MILLIS) {
                    return;
                }
                try {
                    transaction.executeWithoutResult(status -> execute(candidate, plannedSlot));
                } catch (WindowElapsed retryAfterWindow) {
                    // The entire move rolled back. A subsequent poll will reschedule the durable request.
                } catch (RuntimeException failure) {
                    if (!contended(failure)) {
                        throw failure;
                    }
                }
                cursor = candidate;
            }
            if (candidates.size() < PAGE_SIZE) {
                return;
            }
        }
    }

    private void execute(Due candidate, Instant plannedSlot) {
        jdbc.sql("SET LOCAL lock_timeout = '500ms'").update();
        var now = time.now();
        if (!now.isBefore(BranchTransferRequest.windowEnd(candidate.slot()))) {
            defer(candidate, now);
            return;
        }
        if (plannedSlot != null && !plannedSlot.equals(candidate.slot())) {
            return;
        }

        var route = reads.route(candidate.id()).orElse(null);
        if (route == null) {
            return;
        }
        // Branch rows precede the owner and the account cohort, matching branch-scoped reviews.
        boolean activeBranches = branches.lockActiveBranches(route.sourceBranch(), route.destinationBranch()).size() == 2;
        boolean activeOwner = reads.lockRelocationOwner(route.customerId());
        var cohort = activeOwner ? accounts.lockRelocationAccounts(route.customerId(), route.accountId())
                : List.<Account>of();
        var request = requests.findForUpdate(candidate.id()).orElse(null);
        now = time.now();
        if (!matches(request, candidate, now)) {
            return;
        }
        if (!now.isBefore(BranchTransferRequest.windowEnd(candidate.slot()))) {
            defer(request, now);
            return;
        }

        request.beginProcessing(now);
        requests.flush();
        var result = activeBranches && activeOwner
                ? relocation.relocate(request.getId(), route.customerId(), route.accountId(), route.sourceBranch(), route.destinationBranch())
                : new RelocateAccount.Ineligible();
        boolean moved = result instanceof RelocateAccount.Relocated;
        if (result instanceof RelocateAccount.Relocated posted) {
            boolean remainingAtSource = cohort.stream().anyMatch(account -> eligibleAtSource(account, route));
            if (!remainingAtSource) {
                profileReviews.relocateLastAccount(route.customerId(), route.sourceBranch(), route.destinationBranch(),
                        posted.relocationId(), now);
            }
            events.publishEvent(new AccountBranchRelocated(posted.relocationId(), route.customerId(), route.accountId(),
                    route.sourceBranch(), route.destinationBranch(), !remainingAtSource, now));
        }
        Instant finished = time.now();
        if (!finished.isBefore(BranchTransferRequest.windowEnd(candidate.slot()))) {
            throw new WindowElapsed();
        }
        request.finish(moved, finished);
        audit.recordSystemOutcome(moved ? "BRANCH_TRANSFER_COMPLETED" : "BRANCH_TRANSFER_FAILED_INELIGIBLE", ENTITY,
                request.getId().toString(), AuditCommunication.customer(
                        moved ? NotificationType.BRANCH_TRANSFER_COMPLETED : NotificationType.BRANCH_TRANSFER_FAILED,
                        route.customerId(), request.getId()));
    }

    private boolean eligibleAtSource(Account account, BranchTransferReadStore.Route route) {
        return !account.getId().equals(route.accountId()) && account.getBranchId().equals(route.sourceBranch())
                && account.getStatus() == Account.Status.ACTIVE && !closures.existsByAccountIdAndStatusAndValidTillAfter(
                        account.getId(), AccountClosureRequest.Status.PENDING, time.now());
    }

    private void defer(Due candidate, Instant now) {
        var request = requests.findForUpdate(candidate.id()).orElse(null);
        if (matches(request, candidate, now)) {
            defer(request, now);
        }
    }

    private void defer(BranchTransferRequest request, Instant now) {
        Instant missed = request.getScheduledAt();
        request.deferMissedWindow(now);
        audit.recordSystemEvent("BRANCH_TRANSFER_WINDOW_MISSED", ENTITY, request.getId().toString(),
                AuditState.branchTransferSlot(missed), AuditState.branchTransferSlot(request.getScheduledAt()), null);
    }

    private static boolean matches(BranchTransferRequest request, Due candidate, Instant now) {
        return request != null && request.dueAt(now) && candidate.slot().equals(request.getScheduledAt());
    }

    private static boolean contended(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && CONTENDED.contains(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private static final class WindowElapsed extends RuntimeException {}
}
