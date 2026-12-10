package com.apexbank.modules.customer.infrastructure.persistence.identity;

import com.apexbank.modules.customer.domain.identity.Customer;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CustomerRepository extends JpaRepository<Customer, UUID> {

    Optional<Customer> findByUserAccountId(UUID userAccountId);

    @Query("SELECT c.email FROM Customer c WHERE c.userAccountId = :userAccountId")
    Optional<String> findPrimaryEmailByUserAccountId(@Param("userAccountId") UUID userAccountId);

    @Query("SELECT c.id FROM Customer c WHERE c.userAccountId = :userAccountId")
    Optional<UUID> findCustomerIdByUserAccountId(@Param("userAccountId") UUID userAccountId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM Customer c WHERE c.userAccountId = :userAccountId")
    Optional<Customer> findByUserAccountIdForUpdate(@Param("userAccountId") UUID userAccountId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT c
            FROM Customer c
            WHERE c.id = :customerId
            """)
    Optional<Customer> findByIdForUpdate(
            @Param("customerId") UUID customerId
    );

    @Query(
            value = """
                    SELECT EXISTS (
                        SELECT 1
                        FROM customer
                        WHERE LOWER(email) = LOWER(:email)
                    )
                    """,
            nativeQuery = true
    )
    boolean existsByEmailIgnoreCase(
            @Param("email") String email
    );

    @Query("SELECT c.userAccountId FROM Customer c WHERE LOWER(c.email) = LOWER(:email)")
    Optional<UUID> findUserAccountIdByEmail(@Param("email") String email);

    boolean existsByPhoneNumber(String phoneNumber);
}