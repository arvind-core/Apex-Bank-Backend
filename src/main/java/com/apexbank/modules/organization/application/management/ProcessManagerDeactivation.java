package com.apexbank.modules.organization.application.management;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.ManagerIdentityService;
import com.apexbank.modules.auth.domain.identity.EmployeeStatus;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.organization.infrastructure.persistence.BranchLifecycleStore;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProcessManagerDeactivation {
    private final ManagerIdentityService managers;
    private final BranchLifecycleStore branches;
    private final AuditRecorder audit;

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 3)
    public boolean process(UUID managerId, UUID scheduleId, Instant expectedDeadline) {
        if (managerId == null || scheduleId == null || expectedDeadline == null) {
            return false;
        }
        var manager = managers.lockManager(managerId).orElse(null);
        if (manager == null || manager.employeeStatus() != EmployeeStatus.DEACTIVATION_SCHEDULED
                || !scheduleId.equals(manager.deactivationScheduleId())
                || !expectedDeadline.equals(manager.deactivationDeadline())
                || branches.hasActiveAssignments(managerId)
                || !managers.deactivateDueManager(managerId, scheduleId, expectedDeadline)) {
            return false;
        }
        String accountStatus = manager.accountStatus() == UserAccountStatus.LOCKED ? "LOCKED" : "INACTIVE";
        audit.recordSystemEvent("MANAGER_DEACTIVATED", "EMPLOYEE", managerId.toString(),
                AuditState.managerDeactivationSchedule(scheduleId, expectedDeadline),
                AuditState.managerDeactivated(accountStatus), null);
        return true;
    }
}
