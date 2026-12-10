package com.apexbank.modules.organization.application.management;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.auth.application.identity.ManagerIdentityService;
import com.apexbank.modules.auth.application.identity.ManagerIdentityService.ManagerSummary;
import com.apexbank.modules.organization.domain.branch.Branch;
import com.apexbank.modules.organization.infrastructure.persistence.BranchLifecycleStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ReplaceBranchManager {
    private static final int MAX_ATTEMPTS = 5;

    private final CurrentIdentityService identities;
    private final ManagerIdentityService managers;
    private final BranchLifecycleStore branches;
    private final ManagerDeactivation deactivation;
    private final AuditRecorder audit;
    private final Clock clock;
    private final TransactionTemplate transaction;

    ReplaceBranchManager(CurrentIdentityService identities, ManagerIdentityService managers,
                         BranchLifecycleStore branches, ManagerDeactivation deactivation,
                         AuditRecorder audit, Clock clock, PlatformTransactionManager transactions) {
        this.identities = identities;
        this.managers = managers;
        this.branches = branches;
        this.deactivation = deactivation;
        this.audit = audit;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Result replace(AuthenticatedIdentity identity, UUID branchId, UUID managerId, String reason) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException("Manager replacement owns the transaction boundary");
        }
        String normalized = ManagerChangeReason.normalize(reason);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return transaction.execute(tx -> replaceOnce(identity, branchId, managerId, normalized));
            } catch (AssignmentChanged e) {
                // Restart with a fresh observation and acquire the new set of locks in order.
            } catch (TransientDataAccessException e) {
                throw new ApexBankException("MANAGER_REPLACEMENT_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                        "Manager replacement is temporarily unavailable.");
            }
        }
        throw new ApexBankException("BRANCH_ASSIGNMENT_CHANGED", HttpStatus.CONFLICT,
                "The branch assignment changed concurrently. Retry the replacement.");
    }

    private Result replaceOnce(AuthenticatedIdentity identity, UUID branchId, UUID managerId, String reason) {
        UUID actor = identities.lockEligibleAdmin(identity);
        var observed = branches.observeCurrentAssignment(branchId).orElseThrow(ReplaceBranchManager::notFound);
        requireActive(observed.branchStatus());
        var affected = lockManagers(observed.managerId(), managerId);
        var branch = branches.lockBranch(branchId).orElseThrow(ReplaceBranchManager::notFound);
        requireActive(branch.getStatus());
        var outgoing = branches.lockCurrentAssignment(branchId).orElseThrow(AssignmentChanged::new);
        if (!observed.managerId().equals(branch.getCurrentManagerId())
                || !observed.assignmentId().equals(outgoing.getId())
                || !observed.managerId().equals(outgoing.getManagerId())) {
            throw new AssignmentChanged();
        }

        if (managerId.equals(outgoing.getManagerId())) {
            return new Result(branchId, managerId, outgoing.getId(), outgoing.getAssignedAt(), false);
        }

        Instant at = latest(clock.instant().truncatedTo(ChronoUnit.MICROS),
                latest(branch.getUpdatedAt(), outgoing.getAssignedAt()));
        UUID assignmentId = branches.replace(branch, outgoing, managerId, at);
        managers.cancelDeactivationForAssignment(managerId).orElseThrow(ReplaceBranchManager::ineligible);
        if (affected.incoming().deactivationScheduleId() != null) {
            audit.recordActorEvent(actor, "ADMIN", branchId, "MANAGER_DEACTIVATION_CANCELLED", "EMPLOYEE",
                    managerId.toString(), AuditState.managerDeactivationSchedule(affected.incoming().deactivationScheduleId(),
                            affected.incoming().deactivationDeadline()), AuditState.status("ACTIVE"), reason);
        }
        if (!branches.hasActiveAssignments(outgoing.getManagerId())) {
            deactivation.scheduleUnassigned(actor, branchId, affected.outgoing(), reason);
        }
        audit.recordActorEvent(actor, "ADMIN", branchId, "BRANCH_MANAGER_REPLACED", "BRANCH", branchId.toString(),
                AuditState.branchManagerAssignment(outgoing.getManagerId(), outgoing.getId()),
                AuditState.branchManagerAssignment(managerId, assignmentId), reason);
        return new Result(branchId, managerId, assignmentId, at, true);
    }

    private AffectedManagers lockManagers(UUID outgoingId, UUID incomingId) {
        if (outgoingId.equals(incomingId)) {
            ManagerSummary current = lockEligible(incomingId);
            return new AffectedManagers(current, current);
        }
        UUID outgoingAccount = managers.findManagerAccountId(outgoingId).orElseThrow(AssignmentChanged::new);
        UUID incomingAccount = managers.findManagerAccountId(incomingId).orElseThrow(ReplaceBranchManager::ineligible);
        if (outgoingAccount.toString().compareTo(incomingAccount.toString()) < 0) {
            return new AffectedManagers(lockOutgoing(outgoingId), lockEligible(incomingId));
        }
        ManagerSummary incoming = lockEligible(incomingId);
        return new AffectedManagers(lockOutgoing(outgoingId), incoming);
    }

    private ManagerSummary lockOutgoing(UUID managerId) {
        return managers.lockManager(managerId).orElseThrow(AssignmentChanged::new);
    }

    private ManagerSummary lockEligible(UUID managerId) {
        return managers.lockAssignmentEligibleManager(managerId).orElseThrow(ReplaceBranchManager::ineligible);
    }

    private static Instant latest(Instant first, Instant second) {
        return first.isBefore(second) ? second : first;
    }

    private static void requireActive(Branch.Status status) {
        if (status != Branch.Status.ACTIVE) {
            throw new ApexBankException("BRANCH_NOT_ACTIVE", HttpStatus.CONFLICT, "The branch is not active.");
        }
    }

    private static ApexBankException notFound() {
        return new ApexBankException("BRANCH_NOT_FOUND", HttpStatus.NOT_FOUND, "Branch not found.");
    }

    private static ApexBankException ineligible() {
        return new ApexBankException("MANAGER_NOT_ELIGIBLE", HttpStatus.UNPROCESSABLE_CONTENT,
                "The selected Manager is unavailable for assignment.");
    }

    private static final class AssignmentChanged extends RuntimeException {}

    private record AffectedManagers(ManagerSummary outgoing, ManagerSummary incoming) {}

    public record Result(UUID branchId, UUID managerId, UUID assignmentId, Instant assignedAt, boolean changed) {}
}
