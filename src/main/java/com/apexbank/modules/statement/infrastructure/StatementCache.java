package com.apexbank.modules.statement.infrastructure;

import com.apexbank.shared.scheduling.Production;
import com.apexbank.modules.statement.domain.StatementObject;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore.ReadyCache;
import com.apexbank.shared.redis.RedisStringStore;
import java.time.Clock;
import lombok.RequiredArgsConstructor;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@RequiredArgsConstructor
public class StatementCache {
    private final RedisStringStore redis;
    private final Environment environment;
    private final Clock clock;

    public StatementObject resolve(ReadyCache record) {
        var object = record.object();
        if (!enabled(record)) {
            return object;
        }
        String prefix = record.expiresAt().toEpochMilli() + "|";
        try {
            return redis.get("statement:file:" + object.requestId())
                    .filter(value -> value.equals(prefix + object.key()))
                    .map(value -> new StatementObject(object.id(), object.requestId(), object.format(),
                            value.substring(prefix.length()), object.size(), object.destination(), object.checksum()))
                    .orElse(object);
        } catch (DataAccessException unavailable) {
            return object;
        }
    }

    public void repair(ReadyCache record) {
        if (enabled(record)) {
            update("statement:file:" + record.object().requestId(), record.object().key(), record);
            update("statement:cooldown:" + record.customerId(), record.object().requestId().toString(), record);
        }
    }

    private boolean enabled(ReadyCache record) {
        if ((!Production.enabled(environment) && !environment.matchesProfiles("local & !prod", "test & !prod"))
                || !clock.instant().isBefore(record.expiresAt())) {
            return false;
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Statement cache access requires a completed database transaction.");
        }
        return true;
    }

    private void update(String key, String value, ReadyCache record) {
        try {
            redis.setUntilIfCurrent(key, value, record.expiresAt());
        } catch (DataAccessException unavailable) {
            // PostgreSQL remains authoritative. Cache failures never affect statement availability.
        }
    }
}
