package com.apexbank.modules.auth.application.identity;

import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.EmployeeStatus;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ManagerIdentityService {
    private final UserAccountRepository accounts;
    private final EmployeeRepository employees;
    private final IdentityEligibilityService eligibility;
    private final Clock clock;

    @Transactional(readOnly = true)
    public Optional<ManagerSummary> findManager(UUID employeeId) {
        return employees.findWithAccountByEmployeeIdAndRole(employeeId, UserRole.MANAGER)
                .map(employee -> new ManagerIdentity(employee, employee.getUserAccount()).summary());
    }

    @Transactional(readOnly = true)
    public Optional<UUID> findManagerAccountId(UUID employeeId) {
        return employees.findAccountIdByEmployeeIdAndRole(employeeId, UserRole.MANAGER);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ManagerSummary> lockManager(UUID employeeId) {
        return lockIdentity(employeeId).map(ManagerIdentity::summary);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ManagerSummary> lockAssignmentEligibleManager(UUID employeeId) {
        return lockIdentity(employeeId)
                .filter(manager -> eligibility.isEligibleManager(manager.account(), manager.employee(), clock.instant()))
                .map(ManagerIdentity::summary);
    }

    /** The caller verifies there are no active assignments in the same transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ManagerSummary> scheduleDeactivation(UUID employeeId, Instant deadline) {
        return lockIdentity(employeeId)
                .filter(manager -> manager.employee().getStatus() != EmployeeStatus.INACTIVE)
                .map(manager -> {
                    if (manager.employee().getStatus() == EmployeeStatus.ACTIVE) {
                        Instant now = clock.instant();
                        Instant storedDeadline = deadline.truncatedTo(ChronoUnit.MICROS);
                        if (!now.isBefore(storedDeadline)) {
                            throw new IllegalArgumentException("Manager deactivation deadline must be in the future");
                        }
                        manager.employee().scheduleDeactivation(storedDeadline, now);
                    }
                    return manager.summary();
                });
    }

    /** The caller makes the assignment in the same transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ManagerSummary> cancelDeactivationForAssignment(UUID employeeId) {
        return lockIdentity(employeeId).flatMap(manager -> {
            Instant now = clock.instant();
            if (!eligibility.isEligibleManager(manager.account(), manager.employee(), now)) {
                return Optional.empty();
            }
            if (manager.employee().getStatus() == EmployeeStatus.DEACTIVATION_SCHEDULED) {
                manager.employee().activate(now);
            }
            return Optional.of(manager.summary());
        });
    }

    /**
     * The caller verifies there are no active assignments and checks the scheduling
     * instance in the same transaction before applying the identity transition.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean deactivateDueManager(UUID employeeId, Instant expectedDeadline) {
        var manager = lockIdentity(employeeId).orElse(null);
        if (manager == null || expectedDeadline == null
                || manager.employee().getStatus() != EmployeeStatus.DEACTIVATION_SCHEDULED
                || !expectedDeadline.equals(manager.employee().getDeactivationScheduledAt())) {
            return false;
        }
        Instant now = clock.instant();
        if (now.isBefore(expectedDeadline)) {
            return false;
        }
        manager.employee().deactivate(now);
        if (manager.account().getStatus() == UserAccountStatus.ACTIVE) {
            manager.account().deactivate(now);
        }
        return true;
    }

    private Optional<ManagerIdentity> lockIdentity(UUID employeeId) {
        return findManagerAccountId(employeeId)
                .flatMap(accounts::findByIdForUpdate)
                .filter(account -> account.getRole() == UserRole.MANAGER)
                .flatMap(account -> employees.findLockedByUserAccountId(account.getId())
                        .filter(employee -> employeeId.equals(employee.getId())
                                && employee.getUserAccountRole() == UserRole.MANAGER)
                        .map(employee -> new ManagerIdentity(employee, account)));
    }

    private record ManagerIdentity(Employee employee, UserAccount account) {
        ManagerSummary summary() {
            return new ManagerSummary(employee.getId(), account.getId(), account.getLoginId(),
                    employee.getEmployeeNumber(), employee.getFullName(), employee.getEmail(),
                    employee.getStatus(), account.getStatus(), employee.getDeactivationScheduledAt(),
                    employee.getCreatedAt(), employee.getUpdatedAt());
        }
    }

    public record ManagerSummary(
            UUID employeeId,
            UUID userAccountId,
            String loginId,
            String employeeNumber,
            String fullName,
            String email,
            EmployeeStatus employeeStatus,
            UserAccountStatus accountStatus,
            Instant deactivationDeadline,
            Instant createdAt,
            Instant updatedAt
    ) {
        @Override
        public String toString() {
            return "ManagerSummary[REDACTED]";
        }
    }
}
