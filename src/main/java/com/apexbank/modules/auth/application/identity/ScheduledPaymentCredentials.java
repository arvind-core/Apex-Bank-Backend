package com.apexbank.modules.auth.application.identity;

import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Locks authoritative credential revisions without creating an authenticated request or reading a PIN hash. */
@Service
@RequiredArgsConstructor
public class ScheduledPaymentCredentials {
    private final UserAccountRepository accounts;
    private final IdentityEligibilityService eligibility;
    private final CustomerIdentityService customers;
    private final JdbcClient jdbc;

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Revisions> lockCurrent(UUID userId, UUID expectedCustomer) {
        var owner = accounts.findByIdForUpdate(userId).orElse(null);
        if (owner == null || owner.getRole() != UserRole.CUSTOMER || !eligibility.isEligible(owner)
                || customers.lockAccountCustomer(userId).filter(c -> expectedCustomer.equals(c.customerId())).isEmpty()) {
            return Optional.empty();
        }
        return jdbc.sql("SELECT revision FROM customer_upi_pin WHERE customer_id = :customer")
                .param("customer", expectedCustomer).query(UUID.class).optional()
                .map(pin -> new Revisions(pin, owner.getAuthRevision()));
    }

    public record Revisions(UUID pin, long auth) {}
}
