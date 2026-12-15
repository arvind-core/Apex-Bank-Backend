package com.apexbank.modules.organization.application.configuration;

import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.configuration.domain.DebitCardPolicy;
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
        return List.of(new Category(DebitCardConfiguration.CATEGORY, "Debit Cards"));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DebitCardConfiguration.Setting current(AuthenticatedIdentity identity, String key) {
        identities.requireEligibleAdmin(identity);
        requireKey(DebitCardConfiguration.KEY, key);
        return configuration.current();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<DebitCardConfiguration.Setting> settings(AuthenticatedIdentity identity, String category) {
        identities.requireEligibleAdmin(identity);
        requireKey(DebitCardConfiguration.CATEGORY, category);
        return List.of(configuration.current());
    }

    @Transactional
    public DebitCardConfiguration.Setting update(AuthenticatedIdentity identity, String key, DebitCardPolicy policy,
                                                 Long expectedVersion, String reason) {
        UUID admin = identities.lockEligibleAdmin(identity);
        requireKey(DebitCardConfiguration.KEY, key);
        return configuration.update(admin, policy, expectedVersion, reason);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<DebitCardConfiguration.History> history(AuthenticatedIdentity identity, String key, String category,
                                                       UUID actor, OffsetDateTime from, OffsetDateTime to,
                                                       Long version, Long beforeVersion) {
        identities.requireEligibleAdmin(identity);
        if (key != null) {
            requireKey(DebitCardConfiguration.KEY, key);
        }
        if (category != null) {
            requireKey(DebitCardConfiguration.CATEGORY, category);
        }
        if (from != null && to != null && !from.isBefore(to)
                || version != null && version < 1 || beforeVersion != null && beforeVersion < 1) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST,
                    "Invalid configuration history filter.");
        }
        return configuration.history(actor, from, to, version, beforeVersion == null ? Long.MAX_VALUE : beforeVersion);
    }

    private static void requireKey(String expected, String requested) {
        if (!expected.equals(requested)) {
            throw new ApexBankException("CONFIGURATION_NOT_FOUND", HttpStatus.NOT_FOUND,
                    "Configuration was not found.");
        }
    }

    public record Category(String category, String displayName) {}
}
