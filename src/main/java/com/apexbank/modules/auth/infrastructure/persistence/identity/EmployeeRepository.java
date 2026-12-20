package com.apexbank.modules.auth.infrastructure.persistence.identity;

import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserRole;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface EmployeeRepository extends JpaRepository<Employee, UUID> {

    Optional<Employee> findByUserAccountId(UUID userAccountId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Employee> findLockedByUserAccountId(UUID userAccountId);

    @Query("""
            SELECT e.userAccount.id FROM Employee e
            WHERE e.id = :employeeId AND e.userAccountRole = :role
            """)
    Optional<UUID> findAccountIdByEmployeeIdAndRole(@Param("employeeId") UUID employeeId,
                                                   @Param("role") UserRole role);

    @Query("""
            SELECT e FROM Employee e JOIN FETCH e.userAccount a
            WHERE e.id = :employeeId AND e.userAccountRole = :role AND a.role = :role
            """)
    Optional<Employee> findWithAccountByEmployeeIdAndRole(@Param("employeeId") UUID employeeId,
                                                          @Param("role") UserRole role);

    @Query(value = "SELECT deactivation_schedule_id FROM employee WHERE id = :employeeId", nativeQuery = true)
    Optional<UUID> findDeactivationScheduleId(@Param("employeeId") UUID employeeId);

    Optional<Employee> findByEmployeeNumber(String employeeNumber);

    Optional<Employee> findByEmailIgnoreCase(String email);

    @Query("SELECT e.userAccount.id FROM Employee e WHERE lower(e.email) = :email")
    Optional<UUID> findAccountIdByNormalizedEmail(@Param("email") String email);

    boolean existsByEmployeeNumber(String employeeNumber);

    boolean existsByEmailIgnoreCase(String email);
}
