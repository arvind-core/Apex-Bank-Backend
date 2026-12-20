package com.apexbank.modules.auth.application.identity;

import com.apexbank.modules.auth.domain.identity.AuthenticationPasswordHash;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.EmployeeStatus;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.ManagerReactivationStore;
import com.apexbank.modules.auth.infrastructure.persistence.identity.PendingEmployeeProvisioningStore;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ManagerIdentityService {
    private final UserAccountRepository accounts;
    private final EmployeeRepository employees;
    private final IdentityEligibilityService eligibility;
    private final PendingEmployeeProvisioningStore pending;
    private final ManagerReactivationStore reactivation;
    private final EntityManager entityManager;
    private final Clock clock;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<ManagerSummary> findManager(UUID employeeId) {
        return employees.findWithAccountByEmployeeIdAndRole(employeeId, UserRole.MANAGER)
                .map(employee -> summary(new ManagerIdentity(employee, employee.getUserAccount())));
    }

    @Transactional(readOnly = true)
    public Optional<UUID> findManagerAccountId(UUID employeeId) {
        return employees.findAccountIdByEmployeeIdAndRole(employeeId, UserRole.MANAGER);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ManagerSummary> lockManager(UUID employeeId) {
        return lockIdentity(employeeId).map(this::summary);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ManagerSummary> lockAssignmentEligibleManager(UUID employeeId) {
        return lockIdentity(employeeId)
                .filter(manager -> eligibility.isEligibleManager(manager.account(), manager.employee(), clock.instant()))
                .map(this::summary);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID lockEligibleCurrentManager(AuthenticatedIdentity identity) {
        return requireEligibleManager(identity, requireManagerUserId(identity).flatMap(this::lockManagerAccount));
    }

    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public UUID requireEligibleCurrentManager(AuthenticatedIdentity identity) {
        return requireEligibleManager(identity, requireManagerUserId(identity).flatMap(accounts::findById)
                .filter(account -> account.getRole() == UserRole.MANAGER)
                .flatMap(account -> employees.findByUserAccountId(account.getId())
                        .filter(employee -> employee.getUserAccountRole() == UserRole.MANAGER)
                        .map(employee -> new ManagerIdentity(employee, account))));
    }

    private static Optional<UUID> requireManagerUserId(AuthenticatedIdentity identity) {
        if (identity == null) {
            throw new ApexBankException("AUTHENTICATION_REQUIRED", HttpStatus.UNAUTHORIZED,
                    "Authentication is required.");
        }
        if (!UserRole.MANAGER.name().equals(identity.role())) {
            throw new ApexBankException("ACCESS_DENIED", HttpStatus.FORBIDDEN, "Access denied.");
        }
        return Optional.ofNullable(identity.userId());
    }

    private UUID requireEligibleManager(AuthenticatedIdentity actor, Optional<ManagerIdentity> identity) {
        return identity
                .filter(manager -> reactivation.matchesAccessGeneration(manager.account(), actor.managerAccessGeneration()))
                .filter(manager -> eligibility.isEligibleManager(manager.account(), manager.employee(), clock.instant()))
                .map(manager -> manager.employee().getId())
                .orElseThrow(() -> new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED,
                        "Authentication failed."));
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
                        employees.flush();
                    }
                    return summary(manager);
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
                employees.flush();
            }
            return Optional.of(summary(manager));
        });
    }

    /**
     * The caller verifies there are no active assignments and checks the scheduling
     * instance in the same transaction before applying the identity transition.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean deactivateDueManager(UUID employeeId, UUID scheduleId, Instant expectedDeadline) {
        var manager = lockIdentity(employeeId).orElse(null);
        if (manager == null || scheduleId == null || expectedDeadline == null
                || manager.employee().getStatus() != EmployeeStatus.DEACTIVATION_SCHEDULED
                || employees.findDeactivationScheduleId(employeeId).filter(scheduleId::equals).isEmpty()
                || !expectedDeadline.equals(manager.employee().getDeactivationScheduledAt())) {
            return false;
        }
        Instant now = clock.instant();
        if (now.isBefore(expectedDeadline)) {
            return false;
        }
        boolean active = manager.account().getStatus() == UserAccountStatus.ACTIVE;
        boolean established = active && eligibility.hasNoCustomerIdentity(manager.account().getId())
                && !pending.exists(employeeId) && AuthenticationPasswordHash.supports(manager.account().getPasswordHash());
        manager.employee().deactivate(now);
        if (active) {
            manager.account().deactivate(now);
        }
        if (established) {
            entityManager.flush();
            entityManager.refresh(manager.account());
            reactivation.record(employeeId, scheduleId, manager.account().getAuthRevision());
        }
        return true;
    }

    private Optional<ManagerIdentity> lockIdentity(UUID employeeId) {
        return findManagerAccountId(employeeId)
                .flatMap(this::lockManagerAccount)
                .filter(manager -> employeeId.equals(manager.employee().getId()));
    }

    private Optional<ManagerIdentity> lockManagerAccount(UUID accountId) {
        return accounts.findByIdForUpdate(accountId)
                .filter(account -> account.getRole() == UserRole.MANAGER)
                .flatMap(account -> employees.findLockedByUserAccountId(account.getId())
                        .filter(employee -> employee.getUserAccountRole() == UserRole.MANAGER)
                        .map(employee -> new ManagerIdentity(employee, account)));
    }

    private ManagerSummary summary(ManagerIdentity manager) {
        var employee = manager.employee();
        var account = manager.account();
        UUID scheduleId = employee.getStatus() == EmployeeStatus.DEACTIVATION_SCHEDULED
                ? employees.findDeactivationScheduleId(employee.getId()).orElseThrow()
                : null;
        return new ManagerSummary(employee.getId(), account.getId(), account.getLoginId(),
                employee.getEmployeeNumber(), employee.getFullName(), employee.getEmail(),
                employee.getStatus(), account.getStatus(), employee.getDeactivationScheduledAt(), scheduleId,
                employee.getCreatedAt(), employee.getUpdatedAt());
    }

    private record ManagerIdentity(Employee employee, UserAccount account) {}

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
            UUID deactivationScheduleId,
            Instant createdAt,
            Instant updatedAt
    ) {
        @Override
        public String toString() {
            return "ManagerSummary[REDACTED]";
        }
    }
}
