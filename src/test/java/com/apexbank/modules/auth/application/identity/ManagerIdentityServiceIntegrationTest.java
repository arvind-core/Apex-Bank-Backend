package com.apexbank.modules.auth.application.identity;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.EmployeeStatus;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.ManagerReactivationStore;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@Transactional
class ManagerIdentityServiceIntegrationTest {
    @Autowired private ManagerIdentityService managers;
    @Autowired private EntityManager entityManager;
    @Autowired private JdbcClient jdbc;
    @Autowired private Clock clock;
    @Autowired private PasswordEncoder encoder;
    @Autowired private ManagerReactivationStore reactivation;

    @Test
    void readsOnlyManagerIdentityAndReturnsAConfidentialitySafeSummary() {
        Employee manager = createEmployee(UserRole.MANAGER);
        Employee admin = createEmployee(UserRole.ADMIN);
        UserAccount unassociatedManager = createAccount(UserRole.MANAGER);
        UserAccount customer = createAccount(UserRole.CUSTOMER);
        entityManager.flush();
        entityManager.clear();

        var summary = managers.findManager(manager.getId()).orElseThrow();
        assertThat(summary.employeeId()).isEqualTo(manager.getId());
        assertThat(summary.loginId()).isEqualTo(manager.getUserAccount().getLoginId());
        assertThat(summary.employeeNumber()).isEqualTo(manager.getEmployeeNumber());
        assertThat(summary.fullName()).isEqualTo(manager.getFullName());
        assertThat(summary.email()).isEqualTo(manager.getEmail());
        assertThat(summary.employeeStatus()).isEqualTo(EmployeeStatus.ACTIVE);
        assertThat(summary.accountStatus()).isEqualTo(UserAccountStatus.ACTIVE);
        assertThat(summary.deactivationDeadline()).isNull();
        assertThat(summary.toString()).doesNotContain(summary.email(), summary.loginId());
        assertThat(managers.findManagerAccountId(manager.getId())).contains(summary.userAccountId());
        assertThat(managers.lockAssignmentEligibleManager(manager.getId())).contains(summary);

        for (UUID id : new UUID[]{admin.getId(), unassociatedManager.getId(), customer.getId(), UUID.randomUUID()}) {
            assertThat(managers.findManager(id)).isEmpty();
            assertThat(managers.findManagerAccountId(id)).isEmpty();
            assertThat(managers.lockManager(id)).isEmpty();
        }
    }

    @ParameterizedTest
    @EnumSource(value = UserAccountStatus.class, names = {"LOCKED", "INACTIVE"})
    void separatesSecurityStatusFromEmployeeLifecycle(UserAccountStatus status) {
        Employee manager = createEmployee(UserRole.MANAGER);
        setAccountStatus(manager, status);

        var summary = managers.lockManager(manager.getId()).orElseThrow();
        assertThat(summary.employeeStatus()).isEqualTo(EmployeeStatus.ACTIVE);
        assertThat(summary.accountStatus()).isEqualTo(status);
        assertThat(managers.lockAssignmentEligibleManager(manager.getId())).isEmpty();
        assertThat(managers.cancelDeactivationForAssignment(manager.getId())).isEmpty();
    }

    @Test
    void schedulesOneDeadlineAndCancelsItOnEligibleAssignment() {
        Employee manager = createEmployee(UserRole.MANAGER);
        entityManager.flush();
        long previousRevision = revision(manager);
        UUID employeeId = manager.getId();
        Instant deadline = clock.instant().plus(Duration.ofDays(15)).truncatedTo(ChronoUnit.MICROS);

        var scheduled = managers.scheduleDeactivation(employeeId, deadline).orElseThrow();
        assertThat(scheduled.employeeStatus()).isEqualTo(EmployeeStatus.DEACTIVATION_SCHEDULED);
        assertThat(scheduled.deactivationDeadline()).isEqualTo(deadline);
        assertThat(scheduled.deactivationScheduleId()).isNotNull();
        entityManager.flush();
        assertThat(revision(manager)).isEqualTo(previousRevision + 1);
        assertThat(managers.scheduleDeactivation(employeeId, deadline.plusSeconds(1)).orElseThrow()
                .deactivationDeadline()).isEqualTo(deadline);
        assertThat(managers.deactivateDueManager(employeeId, scheduled.deactivationScheduleId(), deadline)).isFalse();
        assertThat(managers.lockAssignmentEligibleManager(employeeId)).isPresent();

        var assigned = managers.cancelDeactivationForAssignment(employeeId).orElseThrow();
        assertThat(assigned.employeeStatus()).isEqualTo(EmployeeStatus.ACTIVE);
        assertThat(assigned.accountStatus()).isEqualTo(UserAccountStatus.ACTIVE);
        assertThat(assigned.deactivationDeadline()).isNull();
        entityManager.flush();
        assertThat(revision(manager)).isEqualTo(previousRevision + 2);
    }

    @ParameterizedTest
    @EnumSource(value = UserAccountStatus.class, names = {"ACTIVE", "LOCKED"})
    void dueTransitionIsRepeatableAndPreservesAnExistingSecurityLock(UserAccountStatus status) {
        Employee manager = createEmployee(UserRole.MANAGER);
        UUID employeeId = manager.getId();
        Instant due = clock.instant().minusSeconds(1).truncatedTo(ChronoUnit.MICROS);
        manager.scheduleDeactivation(due, clock.instant());
        setAccountStatus(manager, status);
        UUID scheduleId = managers.lockManager(employeeId).orElseThrow().deactivationScheduleId();

        assertThat(managers.lockAssignmentEligibleManager(employeeId)).isEmpty();
        assertThat(managers.cancelDeactivationForAssignment(employeeId)).isEmpty();
        assertThat(managers.deactivateDueManager(employeeId, scheduleId, due.minusSeconds(1))).isFalse();
        assertThat(managers.deactivateDueManager(employeeId, scheduleId, due)).isTrue();
        assertThat(managers.deactivateDueManager(employeeId, scheduleId, due)).isFalse();

        entityManager.flush();
        entityManager.clear();
        var inactive = managers.findManager(employeeId).orElseThrow();
        assertThat(inactive.employeeStatus()).isEqualTo(EmployeeStatus.INACTIVE);
        assertThat(inactive.deactivationDeadline()).isNull();
        assertThat(inactive.accountStatus()).isEqualTo(status == UserAccountStatus.LOCKED
                ? UserAccountStatus.LOCKED : UserAccountStatus.INACTIVE);
        assertThat(managers.lockAssignmentEligibleManager(employeeId)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = UserAccountStatus.class, names = {"ACTIVE", "LOCKED"})
    void recordsCurrentProvenanceOnlyForAnEstablishedUnlockedManager(UserAccountStatus status) {
        Employee manager = createEmployee(UserRole.MANAGER);
        var account = manager.getUserAccount();
        var now = clock.instant();
        var due = now.minusSeconds(1).truncatedTo(ChronoUnit.MICROS);
        account.replaceEmployeePasswordHash(encoder.encode("Synthetic manager password"), now);
        manager.scheduleDeactivation(due, now);
        setAccountStatus(manager, status);
        UUID employeeId = manager.getId();
        UUID schedule = managers.lockManager(employeeId).orElseThrow().deactivationScheduleId();
        assertThat(reactivation.findEligible(employeeId)).isEmpty();
        assertThat(managers.deactivateDueManager(employeeId, schedule, due)).isTrue();
        var eligible = reactivation.findEligible(employeeId);
        if (status == UserAccountStatus.ACTIVE) {
            assertThat(eligible).isPresent().hasValueSatisfying(record -> {
                assertThat(record.generation()).isEqualTo(schedule);
                assertThat(record.revision()).isEqualTo(revision(manager));
            });
            jdbc.sql("UPDATE user_account SET auth_revision = auth_revision + 1 WHERE id = :id")
                    .param("id", account.getId()).update();
            assertThat(reactivation.findEligible(employeeId)).isEmpty();
        } else {
            assertThat(eligible).isEmpty();
        }
    }

    private Employee createEmployee(UserRole role) {
        UserAccount account = createAccount(role);
        Employee employee = Employee.create(account, UUID.randomUUID().toString().substring(0, 24),
                "Test Employee", UUID.randomUUID() + "@example.test", clock.instant());
        entityManager.persist(employee);
        return employee;
    }

    private UserAccount createAccount(UserRole role) {
        UserAccount account = UserAccount.create("test-" + UUID.randomUUID(), "test-only-hash", role, clock.instant());
        entityManager.persist(account);
        return account;
    }

    private void setAccountStatus(Employee employee, UserAccountStatus status) {
        entityManager.flush();
        jdbc.sql("UPDATE user_account SET status = :status WHERE id = :id")
                .param("status", status.name()).param("id", employee.getUserAccount().getId()).update();
        entityManager.clear();
    }

    private long revision(Employee employee) {
        return jdbc.sql("SELECT auth_revision FROM user_account WHERE id = :id")
                .param("id", employee.getUserAccount().getId()).query(Long.class).single();
    }
}
