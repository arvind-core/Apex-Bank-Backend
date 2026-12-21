package com.apexbank.modules.customer.application.preferences;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.customer.application.profile.CustomerProfileIdentity;
import com.apexbank.modules.customer.domain.preferences.CustomerPreferences;
import com.apexbank.modules.customer.infrastructure.persistence.preferences.CustomerPreferencesRepository;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.notification.NotificationType;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Slf4j
public class CustomerPreferencesService {
    private final CustomerProfileIdentity identities;
    private final CustomerIdentityService customers;
    private final CustomerPreferencesRepository preferences;
    private final Clock clock;
    private final AuditRecorder audit;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Preferences read(AuthenticatedIdentity identity) {
        identities.requireEligibleCustomer(identity);
        return snapshot(preferences.findById(customerId(identity)).orElseThrow(this::missingPreferences));
    }

    @Transactional
    public Preferences update(AuthenticatedIdentity identity, Boolean marketingEmailEnabled,
            Boolean nonCriticalTelegramEnabled) {
        identities.lockEligibleCustomer(identity);
        UUID customer = customerId(identity);
        var current = preferences.findByIdForUpdate(customer).orElseThrow(this::missingPreferences);
        var previous = snapshot(current);
        current.update(
                marketingEmailEnabled == null ? current.isMarketingEmailEnabled() : marketingEmailEnabled,
                nonCriticalTelegramEnabled == null ? current.isNonCriticalTelegramEnabled() : nonCriticalTelegramEnabled,
                clock.instant().truncatedTo(ChronoUnit.MICROS));
        var updated = snapshot(current);
        if (!previous.equals(updated)) {
            audit.recordActorOutcome(identity.userId(), identity.role(), null, "CUSTOMER_PREFERENCES_CHANGED", "CUSTOMER",
                    customer.toString(), AuditCommunication.user(NotificationType.PROFILE_CHANGED, identity.userId(), customer));
        }
        return updated;
    }

    private UUID customerId(AuthenticatedIdentity identity) {
        return customers.findCustomerIdByUserAccountId(identity.userId())
                .orElseThrow(() -> new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED,
                        "Authentication failed."));
    }

    private ApexBankException missingPreferences() {
        log.atError().addKeyValue("event", "CUSTOMER_PREFERENCES_MISSING")
                .addKeyValue("operation", "CUSTOMER_PREFERENCES")
                .addKeyValue("outcome", "FAILED")
                .addKeyValue("errorCode", "INTERNAL_SERVER_ERROR")
                .log("Customer preferences row is missing");
        return new ApexBankException("INTERNAL_SERVER_ERROR", HttpStatus.INTERNAL_SERVER_ERROR,
                "An unexpected error occurred. Please try again later.");
    }

    private static Preferences snapshot(CustomerPreferences preferences) {
        return new Preferences(preferences.isMarketingEmailEnabled(), preferences.isNonCriticalTelegramEnabled());
    }

    public record Preferences(boolean marketingEmailEnabled, boolean nonCriticalTelegramEnabled) {
        @Override
        public String toString() {
            return "CustomerPreferences[REDACTED]";
        }
    }
}
