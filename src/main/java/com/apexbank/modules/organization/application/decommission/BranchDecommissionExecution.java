package com.apexbank.modules.organization.application.decommission;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.auth.application.identity.ManagerIdentityService;
import com.apexbank.modules.auth.application.identity.ManagerIdentityService.ManagerSummary;
import com.apexbank.modules.customer.application.profile.RouteProfileChangeReviews;
import com.apexbank.modules.organization.application.management.ManagerDeactivation;
import com.apexbank.modules.organization.domain.branch.Branch;
import com.apexbank.modules.organization.infrastructure.persistence.BranchDecommissionStore;
import com.apexbank.modules.organization.infrastructure.persistence.BranchDecommissionStore.Operation;
import com.apexbank.modules.organization.infrastructure.persistence.BranchLifecycleStore;
import com.apexbank.modules.organization.infrastructure.persistence.BranchServicingStore;
import com.apexbank.shared.exception.ApexBankException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntSupplier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class BranchDecommissionExecution {
    private static final int BATCH = 10;
    private static final int ATTEMPT_LIMIT = 3;
    private static final int REMAINING_MILLIS = 12_000;
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final Duration SLOT_LIMIT = Duration.ofHours(24);
    private static final Set<String> RETRYABLE = Set.of("55P03", "40P01", "40001", "57014");
    private static final String ENTITY = BranchDecommissioning.ENTITY;

    private final BranchDecommissionStore operations;
    private final BranchLifecycleStore branches;
    private final BranchServicingStore servicing;
    private final RouteProfileChangeReviews profileReviews;
    private final BranchDecommissioning requests;
    private final CurrentIdentityService identities;
    private final ManagerIdentityService managers;
    private final ManagerDeactivation deactivation;
    private final BranchAccountsSettlement relocation;
    private final ApplicationEventPublisher events;
    private final AuditRecorder audit;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final TransactionTemplate transactions;

    BranchDecommissionExecution(BranchDecommissionStore operations, BranchLifecycleStore branches, BranchServicingStore servicing,
                                BranchDecommissioning requests, RouteProfileChangeReviews profileReviews,
                                CurrentIdentityService identities, ManagerIdentityService managers,
                                ManagerDeactivation deactivation, BranchAccountsSettlement relocation, ApplicationEventPublisher events,
                                AuditRecorder audit, JdbcClient jdbc, Clock clock, PlatformTransactionManager manager) {
        this.operations = operations;
        this.branches = branches;
        this.servicing = servicing;
        this.profileReviews = profileReviews;
        this.requests = requests;
        this.identities = identities;
        this.managers = managers;
        this.deactivation = deactivation;
        this.relocation = relocation;
        this.events = events;
        this.audit = audit;
        this.jdbc = jdbc;
        this.clock = clock;
        this.transactions = new TransactionTemplate(manager);
        this.transactions.setTimeout(8);
    }

    public void process(Instant plannedSlot, IntSupplier remaining) {
        Instant observed = now();
        if (plannedSlot != null && (!DecommissionWindow.isOpening(plannedSlot) || observed.isBefore(plannedSlot))) {
            return;
        }
        for (UUID id : operations.due(observed, BATCH)) {
            if (remaining.getAsInt() < REMAINING_MILLIS) {
                return;
            }
            var attempt = transactions.execute(tx -> claim(id, plannedSlot));
            if (attempt == null) {
                continue;
            }
            try {
                transactions.executeWithoutResult(tx -> move(attempt, remaining));
            } catch (Precondition blocked) {
                terminal(attempt, "BLOCKED", blocked.getMessage());
            } catch (ApexBankException blocked) {
                terminal(attempt, "BLOCKED", blocked.getErrorCode());
            } catch (WindowElapsed elapsed) {
                transactions.executeWithoutResult(tx -> operations.lock(attempt.id()).filter(attempt::holds)
                        .ifPresent(this::missedWindow));
            } catch (RuntimeException failure) {
                if (!(failure instanceof AssignmentChanged) && !retryable(failure)) {
                    // Keep the durable claim so delivery can recover with a fresh transaction after its lease.
                    throw failure;
                }
                transactions.executeWithoutResult(tx -> operations.lock(attempt.id()).filter(attempt::holds)
                        .ifPresent(row -> audit.recordSystemEvent("BRANCH_DECOMMISSION_ATTEMPT_CONTENDED", ENTITY,
                                row.id().toString())));
            }
        }
    }

    private Attempt claim(UUID id, Instant plannedSlot) {
        var row = operations.lock(id).orElse(null);
        Instant at = now();
        if (row == null || row.scheduledAt().isAfter(at) || !unclaimed(row, at)) {
            return null;
        }
        if (plannedSlot != null && row.scheduledAt().isAfter(plannedSlot)) {
            return null;
        }
        if (row.attempts() >= ATTEMPT_LIMIT && "PROCESSING".equals(row.status())) {
            finish(row, "FAILED", "MANUAL_REVIEW_REQUIRED", null, null);
            return null;
        }
        if (!at.isBefore(DecommissionWindow.end(row.scheduledAt()))) {
            missedWindow(row);
            return null;
        }
        if (plannedSlot != null && (!plannedSlot.equals(row.scheduledAt()) || !at.isBefore(plannedSlot.plus(SLOT_LIMIT)))) {
            return null;
        }
        if ("PROCESSING".equals(row.status())) {
            audit.recordSystemEvent("BRANCH_DECOMMISSION_LEASE_RECOVERED", ENTITY, id.toString());
            operations.defer(id, row.scheduledAt(), at);
        }
        operations.claim(id, at, at.plus(LEASE));
        audit.recordSystemEvent("BRANCH_DECOMMISSION_ATTEMPT_STARTED", ENTITY, id.toString(),
                null, AuditState.status("PROCESSING"), null);
        return new Attempt(id, row.source(), row.destination(), row.actor(), row.attempts() + 1);
    }

    private void move(Attempt attempt, IntSupplier remaining) {
        jdbc.sql("SET LOCAL lock_timeout = '500ms'").update();
        jdbc.sql("SET LOCAL statement_timeout = '6s'").update();
        if (!identities.lockEligibleRecordedAdmin(attempt.actor())) {
            throw new Precondition("REQUESTING_ADMIN_INELIGIBLE");
        }
        var observedSource = assignment(attempt.source());
        var observedDestination = assignment(attempt.destination());
        var lockedManagers = lockManagers(observedSource.managerId(), observedDestination.managerId());

        List<Branch> locked = branches.lockBranchesForChange(attempt.source(), attempt.destination());
        var source = match(locked, attempt.source(), observedSource);
        var destination = match(locked, attempt.destination(), observedDestination);
        var activeAssignment = branches.lockCurrentAssignment(source.getId())
                .filter(assignment -> assignment.getId().equals(observedSource.assignmentId()))
                .orElseThrow(AssignmentChanged::new);
        var row = operations.lock(attempt.id()).filter(attempt::holds).orElse(null);
        if (row == null) {
            return;
        }
        Instant started = now();
        requireWindow(row, started, remaining);
        requests.validatePendingWork(source.getId(), started);
        servicing.lockOwners(source.getId(), started);
        var accounts = relocation.lockForConsolidation(source.getId());
        var work = servicing.lockWork(source.getId(), started);

        var settled = accounts.settle(row.id(), source.getName(), destination.getId(), destination.getName());
        profileReviews.consolidate(work.profileReviews(), source.getId(), destination.getId(), row.id());
        events.publishEvent(new BranchServicingRelocated(row.id(), source.getId(), destination.getId(), work.loans(),
                work.loanReviews(), work.cards(), work.cardReviews(), work.limitReviews()));
        jdbc.sql("SET CONSTRAINTS reconcile_branch_decommission_settlement IMMEDIATE").update();
        Instant closedAt = now();
        requireWindow(row, closedAt, remaining);
        if (!assignment(source.getId()).equals(observedSource) || !assignment(destination.getId()).equals(observedDestination)) {
            throw new AssignmentChanged();
        }
        Instant ended = latest(closedAt, latest(source.getUpdatedAt(), activeAssignment.getAssignedAt()));
        branches.close(source, activeAssignment, ended);
        deactivation.scheduleAfterClosure(lockedManagers.stream()
                .filter(manager -> manager.employeeId().equals(observedSource.managerId())).findFirst().orElseThrow());
        finish(row, "COMPLETED", null, settled.fundsEventId(), settled.depositsEventId());
    }

    private List<ManagerSummary> lockManagers(UUID source, UUID destination) {
        return java.util.stream.Stream.of(source, destination).distinct()
                .map(manager -> new ManagerLock(manager, managers.findManagerAccountId(manager)
                        .orElseThrow(() -> new Precondition("MANAGER_NOT_ELIGIBLE"))))
                .sorted(Comparator.comparing(lock -> lock.account().toString()))
                .map(lock -> (lock.manager().equals(destination) ? managers.lockAssignmentEligibleManager(lock.manager())
                        : managers.lockManager(lock.manager())).orElseThrow(() -> new Precondition("MANAGER_NOT_ELIGIBLE")))
                .toList();
    }

    private BranchLifecycleStore.CurrentAssignment assignment(UUID id) {
        return branches.observeCurrentAssignment(id)
                .filter(branch -> branch.branchStatus() == Branch.Status.ACTIVE
                        && branch.managerId() != null && branch.assignmentId() != null)
                .orElseThrow(() -> new Precondition("BRANCH_NOT_ACTIVE"));
    }

    private Branch match(List<Branch> locked, UUID id, BranchLifecycleStore.CurrentAssignment observation) {
        var branch = locked.stream().filter(candidate -> candidate.getId().equals(id)).findFirst()
                .orElseThrow(() -> new Precondition("BRANCH_NOT_ACTIVE"));
        if (!assignment(id).equals(observation)) {
            throw new AssignmentChanged();
        }
        return branch;
    }

    private void missedWindow(Operation row) {
        if ("PROCESSING".equals(row.status()) && row.attempts() >= ATTEMPT_LIMIT) {
            finish(row, "FAILED", "MANUAL_REVIEW_REQUIRED", null, null);
            return;
        }
        Instant at = now();
        Instant next = DecommissionWindow.nextOpening(at);
        operations.defer(row.id(), next, at);
        audit.recordSystemEvent("BRANCH_DECOMMISSION_WINDOW_MISSED", ENTITY, row.id().toString(),
                AuditState.branchTransferSlot(row.scheduledAt()), AuditState.branchTransferSlot(next), null);
    }

    private void terminal(Attempt attempt, String state, String outcome) {
        transactions.executeWithoutResult(tx -> operations.lock(attempt.id()).filter(attempt::holds)
                .ifPresent(row -> finish(row, state, outcome, null, null)));
    }

    private void finish(Operation row, String state, String outcome, UUID funds, UUID deposits) {
        operations.finish(row.id(), now(), state, outcome, funds, deposits);
        audit.recordSystemEvent("BRANCH_DECOMMISSION_" + state, ENTITY, row.id().toString(),
                AuditState.status("PROCESSING"), AuditState.status(state), outcome);
    }

    private static boolean unclaimed(Operation row, Instant at) {
        return "SCHEDULED".equals(row.status())
                || "PROCESSING".equals(row.status()) && !at.isBefore(row.leaseUntil());
    }

    private static void requireWindow(Operation row, Instant at, IntSupplier remaining) {
        if (!at.isBefore(DecommissionWindow.end(row.scheduledAt()))) {
            throw new WindowElapsed();
        }
        if (!at.isBefore(row.leaseUntil()) || remaining.getAsInt() < 2_000) {
            throw new Precondition("MANUAL_REVIEW_REQUIRED");
        }
    }

    private static boolean retryable(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && RETRYABLE.contains(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static Instant latest(Instant left, Instant right) {
        return left.isAfter(right) ? left : right;
    }

    private record Attempt(UUID id, UUID source, UUID destination, UUID actor, int sequence) {
        boolean holds(Operation row) { return "PROCESSING".equals(row.status()) && row.attempts() == sequence; }
    }

    private record ManagerLock(UUID manager, UUID account) {}
    private static final class AssignmentChanged extends RuntimeException {}
    private static final class WindowElapsed extends RuntimeException {}
    private static final class Precondition extends RuntimeException {
        Precondition(String reason) { super(reason); }
    }
}
