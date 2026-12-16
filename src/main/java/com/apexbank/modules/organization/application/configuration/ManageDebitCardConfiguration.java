package com.apexbank.modules.organization.application.configuration;

import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ManageDebitCardConfiguration {
    private final CurrentIdentityService identities;
    private final DebitCardConfiguration configuration;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Category> categories(AuthenticatedIdentity identity) {
        identities.requireEligibleAdmin(identity);
        return List.of(new Category(DebitCardConfiguration.CATEGORY, "Debit Cards"),
                new Category(DebitCardConfiguration.CREDIT_CATEGORY, "Credit Cards"));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DebitCardConfiguration.Setting current(AuthenticatedIdentity identity, String key) {
        identities.requireEligibleAdmin(identity);
        return configuration.current(requireKey(key));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<DebitCardConfiguration.Setting> settings(AuthenticatedIdentity identity, String category) {
        identities.requireEligibleAdmin(identity);
        return List.of(configuration.current(categoryKey(category)));
    }

    @Transactional
    public DebitCardConfiguration.Setting update(AuthenticatedIdentity identity, String key, Object policy,
                                                 Long expectedVersion, String reason) {
        UUID admin = identities.lockEligibleAdmin(identity);
        return configuration.update(admin, requireKey(key), policy, expectedVersion, reason);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<DebitCardConfiguration.History> history(AuthenticatedIdentity identity, String key, String category,
                                                       UUID actor, OffsetDateTime from, OffsetDateTime to,
                                                       Long version, Long beforeVersion) {
        identities.requireEligibleAdmin(identity);
        String requestedKey = key == null ? null : requireKey(key);
        String categorySetting = category == null ? null : categoryKey(category);
        if (from != null && to != null && !from.isBefore(to)
                || version != null && version < 1 || beforeVersion != null && beforeVersion < 1) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST,
                    "Invalid configuration history filter.");
        }
        if (requestedKey != null && categorySetting != null && !requestedKey.equals(categorySetting)) {
            return List.of();
        }
        return configuration.history(requestedKey == null ? categorySetting : requestedKey,
                actor, from, to, version, beforeVersion == null ? Long.MAX_VALUE : beforeVersion);
    }

    private static String requireKey(String key) {
        return switch (key) {
            case DebitCardConfiguration.KEY, DebitCardConfiguration.CREDIT_KEY -> key;
            default -> throw notFound();
        };
    }

    private static String categoryKey(String category) {
        return switch (category) {
            case DebitCardConfiguration.CATEGORY -> DebitCardConfiguration.KEY;
            case DebitCardConfiguration.CREDIT_CATEGORY -> DebitCardConfiguration.CREDIT_KEY;
            default -> throw notFound();
        };
    }

    private static ApexBankException notFound() {
        return new ApexBankException("CONFIGURATION_NOT_FOUND", HttpStatus.NOT_FOUND, "Configuration was not found.");
    }

    public record Category(String category, String displayName) {}
}
