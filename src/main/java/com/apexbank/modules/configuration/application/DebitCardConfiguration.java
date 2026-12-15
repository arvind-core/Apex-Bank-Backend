package com.apexbank.modules.configuration.application;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.configuration.domain.BankConfiguration;
import com.apexbank.modules.configuration.domain.DebitCardPolicy;
import com.apexbank.modules.configuration.infrastructure.persistence.BankConfigurationRepository;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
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

    private final BankConfigurationRepository repository;
    private final AuditRecorder audit;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public Setting current() {
        return setting(repository.findById(BankConfiguration.SINGLETON_ID).orElseThrow(DebitCardConfiguration::unavailable));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Setting update(UUID adminId, DebitCardPolicy policy, Long expectedVersion, String reason) {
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
        var previous = configuration.getDebitCardPolicy();
        var now = clock.instant();
        configuration.updateDebitCardPolicy(policy, now);
        long version = configuration.getConfigurationVersion();

        jdbc.sql("""
                INSERT INTO configuration_history
                    (version, setting_key, actor_id, previous_value, value, reason, changed_at)
                VALUES (:version, :key, :actor, CAST(:previous AS jsonb), CAST(:value AS jsonb), :reason, :changedAt)
                """).param("version", version).param("key", KEY).param("actor", adminId)
                .param("previous", previous == null ? null : json.writeValueAsString(previous))
                .param("value", json.writeValueAsString(policy)).param("reason", reason.strip())
                .param("changedAt", now.atOffset(ZoneOffset.UTC)).update();
        audit.recordActorEvent(adminId, "ADMIN", null, "BANK_CONFIGURATION_UPDATED",
                "BANK_CONFIGURATION", Long.toString(version));
        return setting(configuration);
    }

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public List<History> history(UUID actorId, OffsetDateTime from, OffsetDateTime to, Long version, long beforeVersion) {
        return jdbc.sql("""
                SELECT version, actor_id, previous_value, value, reason, changed_at
                  FROM configuration_history
                 WHERE setting_key = :key AND version < :beforeVersion
                   AND (CAST(:version AS bigint) IS NULL OR version = :version)
                   AND (CAST(:actor AS uuid) IS NULL OR actor_id = :actor)
                   AND (CAST(:fromTime AS timestamptz) IS NULL OR changed_at >= :fromTime)
                   AND (CAST(:toTime AS timestamptz) IS NULL OR changed_at < :toTime)
                 ORDER BY version DESC
                 LIMIT 100
                """).param("key", KEY).param("beforeVersion", beforeVersion).param("version", version)
                .param("actor", actorId).param("fromTime", from).param("toTime", to)
                .query((row, index) -> new History(KEY, row.getLong("version"), row.getObject("actor_id", UUID.class),
                        readPolicy(row.getString("previous_value")), readPolicy(row.getString("value")),
                        row.getString("reason"), row.getObject("changed_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    private DebitCardPolicy readPolicy(String value) {
        return value == null ? null : json.readValue(value, DebitCardPolicy.class);
    }

    private static Setting setting(BankConfiguration configuration) {
        return new Setting(KEY, "Debit card policy",
                "Eligibility, issuance defaults, limit approval, PIN policy, purchase verification and fees.",
                "OBJECT", true, true, configuration.getConfigurationVersion(), configuration.getDebitCardPolicy());
    }

    private static ApexBankException unavailable() {
        return new ApexBankException("DEBIT_CARD_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Initialize the bank configuration before managing debit card policy.");
    }

    public record Setting(String settingKey, String displayName, String description, String inputType,
                          boolean configurable, boolean affectsFutureOperationsOnly, long version, DebitCardPolicy value) {}
    public record History(String settingKey, long version, UUID actorId, DebitCardPolicy previousValue,
                          DebitCardPolicy value, String reason, Instant changedAt) {}
}
