package com.apexbank.modules.customer.infrastructure.persistence.identity;

import com.apexbank.modules.customer.domain.identity.Customer;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CustomerRepository extends JpaRepository<Customer, UUID> {

    Optional<Customer> findByUserAccountId(UUID userAccountId);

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

    boolean existsByPhoneNumber(String phoneNumber);
}