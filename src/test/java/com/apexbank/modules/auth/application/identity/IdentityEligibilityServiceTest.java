package com.apexbank.modules.auth.application.identity;

import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.EmployeeStatus;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class IdentityEligibilityServiceTest {

    private static final Instant NOW =
            Instant.parse("2026-12-08T10:00:00Z");

    private static final UUID ACCOUNT_ID =
            UUID.randomUUID();

    private static final UUID CUSTOMER_ID =
            UUID.randomUUID();

    private CustomerIdentityService customerIdentityService;
    private EmployeeRepository employeeRepository;
    private IdentityEligibilityService service;

    @BeforeEach
    void setUp() {

        customerIdentityService =
                mock(CustomerIdentityService.class);

        employeeRepository =
                mock(EmployeeRepository.class);

        service = new IdentityEligibilityService(
                customerIdentityService,
                employeeRepository,
                Clock.fixed(NOW, ZoneOffset.UTC)
        );
    }

    @Test
    void rejectsNullAccount() {

        assertThat(service.isEligible(null)).isFalse();

        verifyNoInteractions(
                customerIdentityService,
                employeeRepository
        );
    }

    @Test
    void rejectsUnpersistedAccount() {

        UserAccount account = mock(UserAccount.class);

        assertThat(service.isEligible(account)).isFalse();

        verifyNoInteractions(
                customerIdentityService,
                employeeRepository
        );
    }

    @Test
    void rejectsMissingRole() {

        UserAccount account = account(
                null, UserAccountStatus.ACTIVE);

        assertThat(service.isEligible(account)).isFalse();

        verifyNoInteractions(
                customerIdentityService,
                employeeRepository
        );
    }

    @ParameterizedTest
    @EnumSource(
            value = UserAccountStatus.class,
            names = {"LOCKED", "INACTIVE"}
    )
    void rejectsNonActiveAccounts(
            UserAccountStatus status
    ) {

        UserAccount account =
                account(UserRole.CUSTOMER, status);

        assertThat(service.isEligible(account)).isFalse();

        verifyNoInteractions(
                customerIdentityService,
                employeeRepository
        );
    }

    @Test
    void acceptsActiveCustomerWithCustomerIdentity() {

        UserAccount account = active(UserRole.CUSTOMER);

        identities(true, null);

        assertThat(service.isEligible(account)).isTrue();
    }

    @Test
    void rejectsCustomerWithoutCustomerIdentity() {

        UserAccount account = active(UserRole.CUSTOMER);

        identities(false, null);

        assertThat(service.isEligible(account)).isFalse();
    }

    @Test
    void rejectsCustomerWithEmployeeIdentityOnly() {

        UserAccount account = active(UserRole.CUSTOMER);

        identities(false, employee(
                EmployeeStatus.ACTIVE, null));

        assertThat(service.isEligible(account)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void rejectsConflictingRoleSpecificIdentities(
            UserRole role
    ) {

        UserAccount account = active(role);

        identities(true, employee(
                EmployeeStatus.ACTIVE, null));

        assertThat(service.isEligible(account)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(
            value = UserRole.class,
            names = {"MANAGER", "ADMIN"}
    )
    void acceptsActiveEmployeeIdentity(UserRole role) {

        UserAccount account = active(role);

        identities(false, employee(
                EmployeeStatus.ACTIVE, null));

        assertThat(service.isEligible(account)).isTrue();
    }

    @ParameterizedTest
    @EnumSource(
            value = UserRole.class,
            names = {"MANAGER", "ADMIN"}
    )
    void rejectsMissingEmployeeIdentity(UserRole role) {

        UserAccount account = active(role);

        identities(false, null);

        assertThat(service.isEligible(account)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(
            value = UserRole.class,
            names = {"MANAGER", "ADMIN"}
    )
    void rejectsInactiveEmployee(UserRole role) {

        UserAccount account = active(role);

        identities(false, employee(
                EmployeeStatus.INACTIVE, null));

        assertThat(service.isEligible(account)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(
            value = UserRole.class,
            names = {"MANAGER", "ADMIN"}
    )
    void rejectsActiveEmployeeWithUnexpectedDeadline(
            UserRole role
    ) {

        UserAccount account = active(role);

        identities(false, employee(
                EmployeeStatus.ACTIVE,
                NOW.plusSeconds(3600)
        ));

        assertThat(service.isEligible(account)).isFalse();
    }

    @Test
    void acceptsManagerBeforeDeactivationDeadline() {

        UserAccount account = active(UserRole.MANAGER);

        identities(false, employee(
                EmployeeStatus.DEACTIVATION_SCHEDULED,
                NOW.plusNanos(1000)
        ));

        assertThat(service.isEligible(account)).isTrue();
    }

    @Test
    void rejectsManagerAtDeactivationDeadline() {

        UserAccount account = active(UserRole.MANAGER);

        identities(false, employee(
                EmployeeStatus.DEACTIVATION_SCHEDULED,
                NOW
        ));

        assertThat(service.isEligible(account)).isFalse();
    }

    @Test
    void rejectsManagerAfterDeactivationDeadline() {

        UserAccount account = active(UserRole.MANAGER);

        identities(false, employee(
                EmployeeStatus.DEACTIVATION_SCHEDULED,
                NOW.minusSeconds(1)
        ));

        assertThat(service.isEligible(account)).isFalse();
    }

    @Test
    void rejectsScheduledManagerWithoutDeadline() {

        UserAccount account = active(UserRole.MANAGER);

        identities(false, employee(
                EmployeeStatus.DEACTIVATION_SCHEDULED,
                null
        ));

        assertThat(service.isEligible(account)).isFalse();
    }

    @Test
    void rejectsScheduledAdmin() {

        UserAccount account = active(UserRole.ADMIN);

        identities(false, employee(
                EmployeeStatus.DEACTIVATION_SCHEDULED,
                NOW.plusSeconds(3600)
        ));

        assertThat(service.isEligible(account)).isFalse();
    }

    @Test
    void rejectsEmployeeWithMissingStatus() {

        UserAccount account = active(UserRole.MANAGER);

        identities(false, employee(null, null));

        assertThat(service.isEligible(account)).isFalse();
    }

    private void identities(
            boolean customerExists,
            Employee employee
    ) {

        when(customerIdentityService
                .findCustomerIdByUserAccountId(ACCOUNT_ID))
                .thenReturn(
                        customerExists
                                ? Optional.of(CUSTOMER_ID)
                                : Optional.empty()
                );

        when(employeeRepository
                .findByUserAccountId(ACCOUNT_ID))
                .thenReturn(Optional.ofNullable(employee));
    }

    private static UserAccount active(UserRole role) {

        return account(role, UserAccountStatus.ACTIVE);
    }

    private static UserAccount account(
            UserRole role,
            UserAccountStatus status
    ) {

        UserAccount account = mock(UserAccount.class);

        when(account.getId()).thenReturn(ACCOUNT_ID);
        when(account.getRole()).thenReturn(role);
        when(account.getStatus()).thenReturn(status);

        return account;
    }

    private static Employee employee(
            EmployeeStatus status,
            Instant deadline
    ) {

        Employee employee = mock(Employee.class);

        when(employee.getStatus()).thenReturn(status);

        when(employee.getDeactivationScheduledAt())
                .thenReturn(deadline);

        return employee;
    }
}
