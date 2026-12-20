package com.apexbank.modules.auth.infrastructure.persistence.identity;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;

public interface UserAccountRepository extends JpaRepository<UserAccount, UUID> {

    Optional<UserAccount> findByLoginId(String loginId);

    @Query("SELECT u.id FROM UserAccount u WHERE u.loginId = :loginId")
    Optional<UUID> findAccountIdByLoginId(@Param("loginId") String loginId);

    @Query("SELECT u.id FROM UserAccount u WHERE u.loginId = :loginId AND u.role IN (MANAGER, ADMIN)")
    Optional<UUID> findEmployeeAccountIdByLoginId(@Param("loginId") String loginId);

    boolean existsByLoginId(String loginId);

    boolean existsByRole(UserRole role);

    @Transactional(propagation = Propagation.MANDATORY)
    @Query(
            value = """
                    SELECT 1
                    FROM pg_advisory_xact_lock(CAST(:lockKey AS bigint))
                    """,
            nativeQuery = true
    )
    int acquireFirstAdminBootstrapLock(@Param("lockKey") long lockKey);

    @Transactional(propagation = Propagation.MANDATORY)
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT u
        FROM UserAccount u
        WHERE u.id = :ownerId
        """)
    Optional<UserAccount> findByIdForUpdate(
            @Param("ownerId") UUID ownerId
    );
}
