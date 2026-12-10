package com.apexbank.modules.customer.infrastructure.persistence.preferences;

import com.apexbank.modules.customer.domain.preferences.CustomerPreferences;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CustomerPreferencesRepository extends JpaRepository<CustomerPreferences, UUID> {
}