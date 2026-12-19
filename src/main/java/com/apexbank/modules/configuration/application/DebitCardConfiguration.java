package com.apexbank.modules.configuration.application;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.configuration.domain.BankConfiguration;
import com.apexbank.modules.configuration.domain.BranchFundingPolicy;
import com.apexbank.modules.configuration.domain.BranchTransferValidityPolicy;
import com.apexbank.modules.configuration.domain.CreditCardPolicy;
import com.apexbank.modules.configuration.domain.DebitCardPolicy;
import com.apexbank.modules.configuration.domain.LoanValidityPolicy;
import com.apexbank.modules.configuration.domain.ProfileChangeValidityPolicy;
import com.apexbank.modules.configuration.domain.TrustScorePolicy;
import com.apexbank.modules.configuration.infrastructure.persistence.BankConfigurationRepository;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class DebitCardConfiguration {

    public static final String CATEGORY = "debit-cards";
    public static final String KEY = "debitCardPolicy";

    public static final String CREDIT_CATEGORY = "credit-cards";
    public static final String CREDIT_KEY = "creditCardPolicy";

    public static final String TRUST_SCORE_CATEGORY = "trust-score";
    public static final String TRUST_SCORE_KEY = "trustScorePolicy";

    public static final String LOAN_CATEGORY = "loans";
    public static final String LOAN_VALIDITY_KEY = "loanValidityPolicy";

    public static final String BRANCH_TRANSFER_CATEGORY = "branch-transfers";
    public static final String BRANCH_TRANSFER_KEY = "branchTransferValidityPolicy";

    public static final String BRANCH_FUNDING_CATEGORY = "branch-funding";
    public static final String BRANCH_FUNDING_KEY = "branchFundingPolicy";

    public static final String PROFILE_CHANGE_CATEGORY = "profile-changes";
    public static final String PROFILE_CHANGE_KEY = "profileChangeValidityPolicy";

    private final BankConfigurationRepository repository;
    private final AuditRecorder audit;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public Setting current(String key) {
        return setting(key, repository.findById(BankConfiguration.SINGLETON_ID)
                .orElseThrow(DebitCardConfiguration::unavailable));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public CreditCardPolicy.Billing creditBillingAt(Instant effectiveAt) {
        // Wait for any in-flight policy update to publish its history before reading the cutoff.
        boolean initialized = jdbc.sql("SELECT id FROM bank_configuration WHERE id = 1 FOR SHARE")
                .query(Short.class).optional().isPresent();
        if (!initialized) {
            throw creditHistoryUnavailable();
        }
        return jdbc.sql("""
                SELECT value::text FROM configuration_history
                WHERE setting_key = :key AND changed_at <= :effectiveAt
                ORDER BY changed_at DESC, version DESC LIMIT 1
                """).param("key", CREDIT_KEY).param("effectiveAt", effectiveAt.atOffset(ZoneOffset.UTC))
                .query((row, index) -> json.treeToValue(json.readTree(row.getString(1)).required("billing"), CreditCardPolicy.Billing.class))
                .optional().orElseThrow(DebitCardConfiguration::creditHistoryUnavailable);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<EffectiveTrustScorePolicy> trustScoreAt(Instant cutoff) {
        Instant activation = jdbc.sql("""
                SELECT changed_at FROM configuration_history
                WHERE setting_key = 'trustScorePolicy' AND actor_id IS NULL
                """).query(OffsetDateTime.class).optional().orElseThrow(DebitCardConfiguration::trustScoreHistoryUnavailable)
                .toInstant();
        if (cutoff.isBefore(activation)) {
            return Optional.empty();
        }
        // Use the same lock as credit billing to serialize the cutoff read with an in-flight policy update.
        jdbc.sql("SELECT id FROM bank_configuration WHERE id = 1 FOR SHARE").query(Short.class).optional()
                .orElseThrow(DebitCardConfiguration::trustScoreHistoryUnavailable);
        return Optional.of(jdbc.sql("""
                SELECT version, value::text FROM configuration_history
                WHERE setting_key = 'trustScorePolicy' AND changed_at <= :cutoff
                ORDER BY changed_at DESC, version DESC LIMIT 1
                """).param("cutoff", cutoff.atOffset(ZoneOffset.UTC))
                .query((row, index) -> new EffectiveTrustScorePolicy(row.getLong(1),
                        json.readValue(row.getString(2), TrustScorePolicy.class)))
                .optional().orElseThrow(DebitCardConfiguration::trustScoreHistoryUnavailable));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public EffectiveLoanValidityPolicy loanValidity() {
        jdbc.sql("SELECT id FROM bank_configuration WHERE id = 1 FOR SHARE").query(Short.class).optional()
                .orElseThrow(DebitCardConfiguration::loanValidityUnavailable);
        return jdbc.sql("""
                SELECT version, value::text FROM configuration_history WHERE setting_key = 'loanValidityPolicy'
                ORDER BY version DESC LIMIT 1
                """).query((row, index) -> new EffectiveLoanValidityPolicy(row.getLong(1),
                        json.readValue(row.getString(2), LoanValidityPolicy.class)))
                .optional().orElseThrow(DebitCardConfiguration::loanValidityUnavailable);
    }

    private static ApexBankException loanValidityUnavailable() {
        return new ApexBankException("LOAN_VALIDITY_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Loan validity policy is temporarily unavailable.");
    }

    public record EffectiveLoanValidityPolicy(long version, LoanValidityPolicy policy) {}

    @Transactional(propagation = Propagation.MANDATORY)
    public EffectiveProfileChangeValidity profileChangeValidity() {
        jdbc.sql("SELECT id FROM bank_configuration WHERE id = 1 FOR SHARE").query(Short.class).optional()
                .orElseThrow(DebitCardConfiguration::profileChangeValidityUnavailable);
        return jdbc.sql("""
                SELECT version, value::text FROM configuration_history WHERE setting_key = 'profileChangeValidityPolicy'
                ORDER BY version DESC LIMIT 1
                """).query((row, index) -> new EffectiveProfileChangeValidity(row.getLong(1),
                        json.readValue(row.getString(2), ProfileChangeValidityPolicy.class)))
                .optional().orElseThrow(DebitCardConfiguration::profileChangeValidityUnavailable);
    }

    private static ApexBankException profileChangeValidityUnavailable() {
        return new ApexBankException("PROFILE_CHANGE_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Profile change validity is temporarily unavailable.");
    }

    public record EffectiveProfileChangeValidity(long version, ProfileChangeValidityPolicy policy) {}

    @Transactional(propagation = Propagation.MANDATORY)
    public EffectiveBranchTransferValidity branchTransferValidity() {
        jdbc.sql("SELECT id FROM bank_configuration WHERE id = 1 FOR SHARE").query(Short.class).optional()
                .orElseThrow(DebitCardConfiguration::branchTransferValidityUnavailable);
        return jdbc.sql("""
                SELECT version, value::text FROM configuration_history WHERE setting_key = 'branchTransferValidityPolicy'
                ORDER BY version DESC LIMIT 1
                """).query((row, index) -> new EffectiveBranchTransferValidity(row.getLong(1),
                        json.readValue(row.getString(2), BranchTransferValidityPolicy.class)))
                .optional().orElseThrow(DebitCardConfiguration::branchTransferValidityUnavailable);
    }

    private static ApexBankException branchTransferValidityUnavailable() {
        return new ApexBankException("BRANCH_TRANSFER_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Branch transfer validity is temporarily unavailable.");
    }

    public record EffectiveBranchTransferValidity(long version, BranchTransferValidityPolicy policy) {}

    @Transactional(propagation = Propagation.MANDATORY)
    public EffectiveBranchFundingPolicy branchFunding() {
        jdbc.sql("SELECT id FROM bank_configuration WHERE id = 1 FOR SHARE").query(Short.class).optional()
                .orElseThrow(DebitCardConfiguration::branchFundingUnavailable);
        return jdbc.sql("""
                SELECT version, value::text FROM configuration_history WHERE setting_key = 'branchFundingPolicy'
                ORDER BY version DESC LIMIT 1
                """).query((row, index) -> new EffectiveBranchFundingPolicy(row.getLong(1),
                        json.readValue(row.getString(2), BranchFundingPolicy.class)))
                .optional().orElseThrow(DebitCardConfiguration::branchFundingUnavailable);
    }

    private static ApexBankException branchFundingUnavailable() {
        return new ApexBankException("BRANCH_FUNDING_REQUEST_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Branch funding request policy is temporarily unavailable.");
    }

    public record EffectiveBranchFundingPolicy(long version, BranchFundingPolicy policy) {}

    @Transactional(propagation = Propagation.MANDATORY)
    public Setting update(UUID adminId, String key, Object policy, Long expectedVersion, String reason) {
        if (policy == null || expectedVersion == null || expectedVersion < 0 || reason == null
                || reason.isBlank() || reason.length() > 500 || reason.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApexBankException("INVALID_CONFIGURATION_VALUE", HttpStatus.UNPROCESSABLE_CONTENT,
                    "A valid policy, version and reason are required.");
        }

        var configuration = repository.lockActiveConfiguration().orElseThrow(DebitCardConfiguration::unavailable);
        if (configuration.getConfigurationVersion() != expectedVersion) {
            throw new ApexBankException("CONFIGURATION_VERSION_CONFLICT", HttpStatus.CONFLICT,
                    "The configuration changed since it was read.");
        }
        var previous = setting(key, configuration).value();
        var now = clock.instant();
        if (TRUST_SCORE_KEY.equals(key)) {
            var latest = jdbc.sql("""
                    SELECT changed_at FROM configuration_history WHERE setting_key = 'trustScorePolicy'
                    ORDER BY version DESC LIMIT 1
                    """).query(OffsetDateTime.class).optional().orElseThrow(DebitCardConfiguration::trustScoreHistoryUnavailable);
            if (now.isBefore(latest.toInstant())) {
                throw trustScoreHistoryUnavailable();
            }
        }
        switch (policy) {
            case DebitCardPolicy debit when KEY.equals(key) -> configuration.updateDebitCardPolicy(debit, now);
            case CreditCardPolicy credit when CREDIT_KEY.equals(key) -> configuration.updateCreditCardPolicy(credit, now);
            case TrustScorePolicy trust when TRUST_SCORE_KEY.equals(key) -> configuration.updateTrustScorePolicy(trust, now);
            case LoanValidityPolicy validity when LOAN_VALIDITY_KEY.equals(key) -> configuration.updateLoanValidityPolicy(validity, now);
            case BranchTransferValidityPolicy validity when BRANCH_TRANSFER_KEY.equals(key) ->
                    configuration.updateBranchTransferValidityPolicy(validity, now);
            case ProfileChangeValidityPolicy validity when PROFILE_CHANGE_KEY.equals(key) ->
                    configuration.updateProfileChangeValidityPolicy(validity, now);
            case BranchFundingPolicy funding when BRANCH_FUNDING_KEY.equals(key) ->
                    configuration.updateBranchFundingPolicy(funding, now);
            default -> throw new ApexBankException("INVALID_CONFIGURATION_VALUE", HttpStatus.UNPROCESSABLE_CONTENT,
                    "The policy does not match the requested setting.");
        }
        long version = configuration.getConfigurationVersion();

        jdbc.sql("""
                INSERT INTO configuration_history
                    (version, setting_key, actor_id, previous_value, value, reason, changed_at)
                VALUES (:version, :key, :actor, CAST(:previous AS jsonb), CAST(:value AS jsonb), :reason, :changedAt)
                """).param("version", version).param("key", key).param("actor", adminId)
                .param("previous", previous == null ? null : json.writeValueAsString(previous))
                .param("value", json.writeValueAsString(policy)).param("reason", reason.strip())
                .param("changedAt", now.atOffset(ZoneOffset.UTC)).update();
        audit.recordActorEvent(adminId, "ADMIN", null, "BANK_CONFIGURATION_UPDATED",
                "BANK_CONFIGURATION", Long.toString(version));
        return setting(key, configuration);
    }

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public List<History> history(String key, UUID actorId, OffsetDateTime from, OffsetDateTime to, Long version, long beforeVersion) {
        return jdbc.sql("""
                SELECT version, setting_key, actor_id, previous_value, value, reason, changed_at
                  FROM configuration_history
                 WHERE (CAST(:key AS varchar) IS NULL OR setting_key = :key) AND setting_key IN ('debitCardPolicy', 'creditCardPolicy', 'trustScorePolicy', 'loanValidityPolicy', 'branchTransferValidityPolicy', 'branchFundingPolicy', 'profileChangeValidityPolicy')
                   AND version < :beforeVersion
                   AND (CAST(:version AS bigint) IS NULL OR version = :version)
                   AND (CAST(:actor AS uuid) IS NULL OR actor_id = :actor)
                   AND (CAST(:fromTime AS timestamptz) IS NULL OR changed_at >= :fromTime)
                   AND (CAST(:toTime AS timestamptz) IS NULL OR changed_at < :toTime)
                 ORDER BY version DESC
                 LIMIT 100
                """).param("key", key).param("beforeVersion", beforeVersion).param("version", version)
                .param("actor", actorId).param("fromTime", from).param("toTime", to)
                .query((row, index) -> {
                    String settingKey = row.getString("setting_key");
                    return new History(settingKey, row.getLong("version"), row.getObject("actor_id", UUID.class),
                            readPolicy(settingKey, row.getString("previous_value")), readPolicy(settingKey, row.getString("value")),
                            row.getString("reason"), row.getObject("changed_at", OffsetDateTime.class).toInstant());
                })
                .list();
    }

    private Object readPolicy(String key, String value) {
        if (value == null) {
            return null;
        }
        return switch (key) {
            case KEY -> json.readValue(value, DebitCardPolicy.class);
            case CREDIT_KEY -> json.readValue(value, CreditCardPolicy.class);
            case TRUST_SCORE_KEY -> json.readValue(value, TrustScorePolicy.class);
            case LOAN_VALIDITY_KEY -> json.readValue(value, LoanValidityPolicy.class);
            case BRANCH_TRANSFER_KEY -> json.readValue(value, BranchTransferValidityPolicy.class);
            case PROFILE_CHANGE_KEY -> json.readValue(value, ProfileChangeValidityPolicy.class);
            case BRANCH_FUNDING_KEY -> json.readValue(value, BranchFundingPolicy.class);
            default -> throw new IllegalStateException("Unknown policy setting");
        };
    }

    private static Setting setting(String key, BankConfiguration configuration) {
        if (CREDIT_KEY.equals(key)) {
            return new Setting(CREDIT_KEY, "Credit card policy",
                    "Eligibility, issuance, credit limits, security, billing, purchase fees and rewards.",
                    "OBJECT", true, true, configuration.getConfigurationVersion(), configuration.getCreditCardPolicy());
        }
        if (TRUST_SCORE_KEY.equals(key)) {
            return new Setting(TRUST_SCORE_KEY, "Trust Score weights",
                    "Weights for credit-card statement and future loan outcomes.",
                    "OBJECT", true, true, configuration.getConfigurationVersion(), configuration.getTrustScorePolicy());
        }
        if (LOAN_VALIDITY_KEY.equals(key)) {
            return new Setting(LOAN_VALIDITY_KEY, "Loan validity periods",
                    "Validity in days for new loan applications and revised offers.", "OBJECT", true, true,
                    configuration.getConfigurationVersion(), configuration.getLoanValidityPolicy());
        }
        if (BRANCH_TRANSFER_KEY.equals(key)) {
            return new Setting(BRANCH_TRANSFER_KEY, "Branch transfer validity",
                    "Validity in days for new account branch transfer requests.", "OBJECT", true, true,
                    configuration.getConfigurationVersion(), configuration.getBranchTransferValidityPolicy());
        }
        if (PROFILE_CHANGE_KEY.equals(key)) {
            return new Setting(PROFILE_CHANGE_KEY, "Profile change validity",
                    "Validity in days for new profile change requests.", "OBJECT", true, true,
                    configuration.getConfigurationVersion(), configuration.getProfileChangeValidityPolicy());
        }
        if (BRANCH_FUNDING_KEY.equals(key)) {
            return new Setting(BRANCH_FUNDING_KEY, "Branch funding limits",
                    "Minimum and maximum INR amounts for additional branch funding requests and grants.",
                    "OBJECT", true, true, configuration.getConfigurationVersion(), configuration.getBranchFundingPolicy());
        }
        return new Setting(KEY, "Debit card policy",
                "Eligibility, issuance defaults, limit approval, PIN policy, purchase verification and fees.",
                "OBJECT", true, true, configuration.getConfigurationVersion(), configuration.getDebitCardPolicy());
    }

    private static ApexBankException unavailable() {
        return new ApexBankException("DEBIT_CARD_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Initialize the bank configuration before managing debit card policy.");
    }

    private static ApexBankException creditHistoryUnavailable() {
        return new ApexBankException("CREDIT_CARD_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Credit-card billing policy history is unavailable for the effective date.");
    }

    private static ApexBankException trustScoreHistoryUnavailable() {
        return new ApexBankException("TRUST_SCORE_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Trust Score policy history is unavailable for the effective date.");
    }

    public record EffectiveTrustScorePolicy(long version, TrustScorePolicy policy) {}

    public record Setting(String settingKey, String displayName, String description, String inputType,
                          boolean configurable, boolean affectsFutureOperationsOnly, long version, Object value) {}
    public record History(String settingKey, long version, UUID actorId, Object previousValue,
                          Object value, String reason, Instant changedAt) {}
}
