package com.apexbank.modules.configuration.infrastructure.persistence;

import com.apexbank.modules.configuration.domain.BankConfiguration;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

public interface BankConfigurationRepository
        extends Repository<BankConfiguration, Short> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from BankConfiguration c where c.id = 1")
    Optional<BankConfiguration> lockActiveConfiguration();

    @Query("""
            select c.authenticationCleanupHourIst as hourIst, c.authenticationCleanupIntervalDays as intervalDays
            from BankConfiguration c where c.id = 1
            """)
    Optional<AuthenticationCleanupSettings> findAuthenticationCleanupSettings();

    @Transactional(readOnly = true)
    Optional<BankConfiguration> findById(Short id);

    interface AuthenticationCleanupSettings {
        Integer getHourIst();
        Integer getIntervalDays();
    }
}
