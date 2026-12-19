package com.apexbank.modules.organization.application.management;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.auth.application.identity.ManagerIdentityService;
import com.apexbank.modules.auth.application.identity.ManagerIdentityService.ManagerSummary;
import com.apexbank.modules.auth.domain.identity.EmployeeStatus;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.organization.infrastructure.persistence.BranchLifecycleStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ManagerDeactivation {
    private final CurrentIdentityService identities;
    private final ManagerIdentityService managers;
    private final BranchLifecycleStore branches;
    private final BankConfigurationService configuration;
    private final AuditRecorder audit;
    private final Clock clock;

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Scheduled schedule(AuthenticatedIdentity identity, UUID managerId, String reason) {
        String normalized = ManagerChangeReason.normalize(reason);
        UUID adminId = identities.lockEligibleAdmin(identity);
        var manager = managers.lockManager(managerId).orElseThrow(() ->
                new ApexBankException("MANAGER_NOT_FOUND", HttpStatus.NOT_FOUND, "Manager not found."));
        if (branches.hasActiveAssignments(managerId)) {
            throw new ApexBankException("MANAGER_HAS_ACTIVE_BRANCHES", HttpStatus.CONFLICT,
                    "The Manager still has active branch assignments.");
        }
        return scheduleUnassigned(adminId, null, manager, normalized);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void scheduleAfterClosure(ManagerSummary manager) {
        if (!branches.hasActiveAssignments(manager.employeeId()) && manager.employeeStatus() == EmployeeStatus.ACTIVE) {
            var updated = startDeadline(manager);
            audit.recordSystemEvent("MANAGER_DEACTIVATION_SCHEDULED", "EMPLOYEE", manager.employeeId().toString(),
                    AuditState.status("ACTIVE"), AuditState.managerDeactivationSchedule(
                            updated.deactivationScheduleId(), updated.deactivationDeadline()), null);
        }
    }

    /** The caller holds the Manager locks and has verified the absence of active assignments. */
    @Transactional(propagation = Propagation.MANDATORY)
    Scheduled scheduleUnassigned(UUID adminId, UUID branchId, ManagerSummary manager, String reason) {
        if (manager.employeeStatus() == EmployeeStatus.DEACTIVATION_SCHEDULED) {
            return scheduled(manager);
        }
        if (manager.employeeStatus() != EmployeeStatus.ACTIVE) {
            throw new ApexBankException("MANAGER_ALREADY_INACTIVE", HttpStatus.CONFLICT,
                    "The Manager is already inactive.");
        }
        var updated = startDeadline(manager);
        audit.recordActorEvent(adminId, "ADMIN", branchId, "MANAGER_DEACTIVATION_SCHEDULED", "EMPLOYEE",
                manager.employeeId().toString(), AuditState.status("ACTIVE"),
                AuditState.managerDeactivationSchedule(updated.deactivationScheduleId(), updated.deactivationDeadline()),
                reason);
        return scheduled(updated);
    }

    private ManagerSummary startDeadline(ManagerSummary manager) {
        var grace = configuration.getManagerDeactivationGracePeriod();
        return managers.scheduleDeactivation(manager.employeeId(), clock.instant().plus(grace)).orElseThrow();
    }

    private static Scheduled scheduled(ManagerSummary manager) {
        return new Scheduled(manager.employeeId(), manager.employeeStatus(), manager.deactivationDeadline());
    }

    public record Scheduled(UUID managerId, EmployeeStatus status, Instant deactivationDeadline) {}
}
