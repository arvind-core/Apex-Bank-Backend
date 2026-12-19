package com.apexbank.modules.organization.application.configuration;

import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.configuration.domain.BranchFundingPolicy;
import com.apexbank.modules.configuration.domain.BranchTransferValidityPolicy;
import com.apexbank.modules.configuration.domain.LoanValidityPolicy;
import com.apexbank.modules.configuration.domain.ProfileChangeValidityPolicy;
import com.apexbank.modules.configuration.domain.TrustScorePolicy;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class ManageDebitCardConfiguration {
    private static final String UPDATE_LOAN_VALIDITY_POLICY = "UPDATE_LOAN_VALIDITY_POLICY";
    private static final String UPDATE_TRUST_SCORE_POLICY = "UPDATE_TRUST_SCORE_POLICY";
    private static final Duration IDEMPOTENCY_RETENTION = Duration.ofDays(1);

    private final IdempotencyService idempotency;
    private final JsonMapper json;
    private final CurrentIdentityService identities;
    private final DebitCardConfiguration configuration;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Category> categories(AuthenticatedIdentity identity) {
        identities.requireEligibleAdmin(identity);
        return List.of(new Category(DebitCardConfiguration.CATEGORY, "Debit Cards"),
                new Category(DebitCardConfiguration.CREDIT_CATEGORY, "Credit Cards"),
                new Category(DebitCardConfiguration.TRUST_SCORE_CATEGORY, "Trust Score"),
                new Category(DebitCardConfiguration.LOAN_CATEGORY, "Loans"),
                new Category(DebitCardConfiguration.BRANCH_TRANSFER_CATEGORY, "Branch Transfers"),
                new Category(DebitCardConfiguration.BRANCH_FUNDING_CATEGORY, "Branch Funding"),
                new Category(DebitCardConfiguration.PROFILE_CHANGE_CATEGORY, "Profile Changes"));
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
        return update(identity, key, policy, expectedVersion, reason, null);
    }

    @Transactional
    public DebitCardConfiguration.Setting update(AuthenticatedIdentity identity, String key, Object policy,
                                                 Long expectedVersion, String reason, String idempotencyKey) {
        UUID admin = identities.lockEligibleAdmin(identity);
        requireKey(key);
        if (DebitCardConfiguration.PROFILE_CHANGE_KEY.equals(key)) {
            if (!(policy instanceof ProfileChangeValidityPolicy validity) || expectedVersion == null || expectedVersion < 1
                    || reason == null || reason.isBlank() || reason.length() > 500
                    || reason.codePoints().anyMatch(Character::isISOControl)) {
                throw new ApexBankException("INVALID_CONFIGURATION_VALUE", HttpStatus.UNPROCESSABLE_CONTENT,
                        "Provide a valid profile change period, the expected version and a reason.");
            }
            var fingerprint = RequestFingerprint.builder("ProfileChangeValidityPolicyUpdate")
                    .longValue("expectedVersion", expectedVersion).text("reason", reason.strip())
                    .longValue("validityDays", validity.validityDays()).build();
            return updateRetained(admin, key, validity, expectedVersion, reason, idempotencyKey, fingerprint,
                    "UPDATE_PROFILE_CHANGE_VALIDITY_POLICY");
        }
        if (DebitCardConfiguration.BRANCH_FUNDING_KEY.equals(key)) {
            if (!(policy instanceof BranchFundingPolicy funding) || expectedVersion == null || expectedVersion < 1
                    || reason == null || reason.isBlank() || reason.length() > 500
                    || reason.codePoints().anyMatch(Character::isISOControl)) {
                throw new ApexBankException("INVALID_CONFIGURATION_VALUE", HttpStatus.UNPROCESSABLE_CONTENT,
                        "Provide valid branch funding limits, the expected version and a reason.");
            }
            var fingerprint = RequestFingerprint.builder("BranchFundingPolicyUpdate")
                    .longValue("expectedVersion", expectedVersion).text("reason", reason.strip())
                    .decimal("minimum", funding.minimum()).decimal("maximum", funding.maximum()).build();
            return updateRetained(admin, key, funding, expectedVersion, reason, idempotencyKey, fingerprint,
                    "UPDATE_BRANCH_FUNDING_POLICY");
        }
        if (DebitCardConfiguration.BRANCH_TRANSFER_KEY.equals(key)) {
            if (!(policy instanceof BranchTransferValidityPolicy validity) || expectedVersion == null || expectedVersion < 1
                    || reason == null || reason.isBlank() || reason.length() > 500
                    || reason.codePoints().anyMatch(Character::isISOControl)) {
                throw new ApexBankException("INVALID_CONFIGURATION_VALUE", HttpStatus.UNPROCESSABLE_CONTENT,
                        "Provide a valid branch transfer period, the expected version and a reason.");
            }
            var fingerprint = RequestFingerprint.builder("BranchTransferValidityPolicyUpdate")
                    .longValue("expectedVersion", expectedVersion).text("reason", reason.strip())
                    .longValue("validityDays", validity.validityDays()).build();
            return updateRetained(admin, key, validity, expectedVersion, reason, idempotencyKey, fingerprint,
                    "UPDATE_BRANCH_TRANSFER_VALIDITY_POLICY");
        }
        if (DebitCardConfiguration.LOAN_VALIDITY_KEY.equals(key)) {
            if (!(policy instanceof LoanValidityPolicy validity) || expectedVersion == null || expectedVersion < 1
                    || reason == null || reason.isBlank() || reason.length() > 500
                    || reason.codePoints().anyMatch(Character::isISOControl)) {
                throw new ApexBankException("INVALID_CONFIGURATION_VALUE", HttpStatus.UNPROCESSABLE_CONTENT,
                        "Provide valid loan validity periods, the expected version and a reason.");
            }
            var fingerprint = RequestFingerprint.builder("LoanValidityPolicyUpdate")
                    .longValue("expectedVersion", expectedVersion).text("reason", reason.strip())
                    .longValue("applicationValidityDays", validity.applicationValidityDays())
                    .longValue("revisedOfferValidityDays", validity.revisedOfferValidityDays()).build();
            return updateRetained(admin, key, validity, expectedVersion, reason, idempotencyKey, fingerprint,
                    UPDATE_LOAN_VALIDITY_POLICY);
        }
        if (!DebitCardConfiguration.TRUST_SCORE_KEY.equals(key)) {
            return configuration.update(admin, key, policy, expectedVersion, reason);
        }
        if (!(policy instanceof TrustScorePolicy weights) || expectedVersion == null || expectedVersion < 0
                || reason == null || reason.isBlank() || reason.length() > 500
                || reason.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApexBankException("INVALID_CONFIGURATION_VALUE", HttpStatus.UNPROCESSABLE_CONTENT,
                    "Provide complete Trust Score weights, the expected version and a reason.");
        }
        String normalizedReason = reason.strip();
        var fingerprint = RequestFingerprint.builder("TrustScorePolicyUpdate")
                .text("settingKey", key).longValue("expectedVersion", expectedVersion).text("reason", normalizedReason)
                .longValue("statementPaidInFull", weights.statementPaidInFull())
                .longValue("statementMinimumMet", weights.statementMinimumMet())
                .longValue("statementMinimumMissed", weights.statementMinimumMissed())
                .longValue("installmentPaidOnTime", weights.installmentPaidOnTime())
                .longValue("installmentMissed", weights.installmentMissed())
                .longValue("loanPaidOffCleanly", weights.loanPaidOffCleanly()).build();
        return updateRetained(admin, key, weights, expectedVersion, normalizedReason, idempotencyKey, fingerprint,
                UPDATE_TRUST_SCORE_POLICY);
    }

    private DebitCardConfiguration.Setting updateRetained(UUID admin, String key, Object policy, long expectedVersion,
                                                          String reason, String idempotencyKey, RequestFingerprint fingerprint,
                                                          String operation) {
        var result = idempotency.executeWithSnapshot(Scope.authenticated(admin, operation),
                idempotencyKey, fingerprint, IDEMPOTENCY_RETENTION, () -> {
                    var updated = configuration.update(admin, key, policy, expectedVersion, reason);
                    return new Snapshot(UUID.randomUUID(), json.writeValueAsString(updated));
                });
        return json.readValue(result.payload(), DebitCardConfiguration.Setting.class);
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
            case DebitCardConfiguration.KEY, DebitCardConfiguration.CREDIT_KEY,
                    DebitCardConfiguration.TRUST_SCORE_KEY, DebitCardConfiguration.LOAN_VALIDITY_KEY,
                    DebitCardConfiguration.BRANCH_TRANSFER_KEY, DebitCardConfiguration.BRANCH_FUNDING_KEY,
                    DebitCardConfiguration.PROFILE_CHANGE_KEY -> key;
            default -> throw notFound();
        };
    }

    private static String categoryKey(String category) {
        return switch (category) {
            case DebitCardConfiguration.CATEGORY -> DebitCardConfiguration.KEY;
            case DebitCardConfiguration.CREDIT_CATEGORY -> DebitCardConfiguration.CREDIT_KEY;
            case DebitCardConfiguration.TRUST_SCORE_CATEGORY -> DebitCardConfiguration.TRUST_SCORE_KEY;
            case DebitCardConfiguration.LOAN_CATEGORY -> DebitCardConfiguration.LOAN_VALIDITY_KEY;
            case DebitCardConfiguration.BRANCH_TRANSFER_CATEGORY -> DebitCardConfiguration.BRANCH_TRANSFER_KEY;
            case DebitCardConfiguration.PROFILE_CHANGE_CATEGORY -> DebitCardConfiguration.PROFILE_CHANGE_KEY;
            case DebitCardConfiguration.BRANCH_FUNDING_CATEGORY -> DebitCardConfiguration.BRANCH_FUNDING_KEY;
            default -> throw notFound();
        };
    }

    private static ApexBankException notFound() {
        return new ApexBankException("CONFIGURATION_NOT_FOUND", HttpStatus.NOT_FOUND, "Configuration was not found.");
    }

    public record Category(String category, String displayName) {}
}
