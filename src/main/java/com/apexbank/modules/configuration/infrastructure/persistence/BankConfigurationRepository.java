package com.apexbank.modules.configuration.infrastructure.persistence;

import com.apexbank.modules.configuration.domain.BankConfiguration;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

public interface BankConfigurationRepository
        extends Repository<BankConfiguration, Short> {

    @Transactional(readOnly = true)
    Optional<BankConfiguration> findById(Short id);
}
