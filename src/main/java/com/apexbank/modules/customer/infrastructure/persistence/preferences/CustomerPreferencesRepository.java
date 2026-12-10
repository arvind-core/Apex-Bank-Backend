package com.apexbank.modules.customer.infrastructure.persistence.preferences;

import com.apexbank.modules.customer.domain.preferences.CustomerPreferences;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CustomerPreferencesRepository extends JpaRepository<CustomerPreferences, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM CustomerPreferences p WHERE p.customerId = :customerId")
    Optional<CustomerPreferences> findByIdForUpdate(@Param("customerId") UUID customerId);
}