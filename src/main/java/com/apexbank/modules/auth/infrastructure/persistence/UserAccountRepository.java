package com.apexbank.modules.auth.infrastructure.persistence;

import com.apexbank.modules.auth.domain.UserAccount;
import com.apexbank.modules.auth.domain.UserRole;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface UserAccountRepository extends JpaRepository<UserAccount, UUID> {

    Optional<UserAccount> findByLoginId(String loginId);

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
}