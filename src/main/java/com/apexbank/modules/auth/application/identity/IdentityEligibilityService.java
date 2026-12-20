package com.apexbank.modules.auth.application.identity;

import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class IdentityEligibilityService {

    private final CustomerIdentityService customerIdentityService;
    private final EmployeeRepository employeeRepository;
    private final Clock clock;

    /**
     * Evaluates an authoritative user account loaded by the
     * caller within the current database transaction.
     *
     * Eligibility alone does not establish authentication.
     */
    @Transactional(
            propagation = Propagation.MANDATORY,
            readOnly = true
    )
    public boolean isEligible(UserAccount account) {
        return eligible(account, false);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    boolean isEligibleWithEmployeeLock(UserAccount account) {
        return eligible(account, true);
    }

    boolean isEligibleManager(UserAccount account, Employee employee, Instant now) {
        return account.getRole() == UserRole.MANAGER
                && account.getStatus() == UserAccountStatus.ACTIVE
                && isEmployeeEligible(employee, UserRole.MANAGER, now)
                && hasNoCustomerIdentity(account.getId());
    }

    boolean hasNoCustomerIdentity(UUID accountId) {
        return customerIdentityService.findCustomerIdByUserAccountId(accountId).isEmpty();
    }

    private boolean eligible(UserAccount account, boolean lockEmployee) {

        if (account == null
                || account.getId() == null
                || account.getRole() == null
                || account.getStatus()
                != UserAccountStatus.ACTIVE) {

            return false;
        }

        UUID accountId = account.getId();

        Optional<UUID> customerId =
                customerIdentityService
                        .findCustomerIdByUserAccountId(
                                accountId
                        );

        Optional<Employee> employee = lockEmployee
                ? employeeRepository.findLockedByUserAccountId(accountId)
                : employeeRepository.findByUserAccountId(accountId);

        return switch (account.getRole()) {

            case CUSTOMER ->
                    customerId.isPresent()
                            && employee.isEmpty();

            case MANAGER, ADMIN ->
                    customerId.isEmpty()
                            && employee
                            .map(identity ->
                                    isEmployeeEligible(
                                            identity,
                                            account.getRole(),
                                            clock.instant()
                                    ))
                            .orElse(false);
        };
    }

    private static boolean isEmployeeEligible(
            Employee employee,
            UserRole role,
            Instant now
    ) {

        if (employee.getStatus() == null) {
            return false;
        }

        Instant deadline =
                employee.getDeactivationScheduledAt();

        return switch (employee.getStatus()) {

            case ACTIVE -> deadline == null;

            case INACTIVE -> false;

            case DEACTIVATION_SCHEDULED ->
                    role == UserRole.MANAGER
                            && deadline != null
                            && now.isBefore(deadline);
        };
    }
}
