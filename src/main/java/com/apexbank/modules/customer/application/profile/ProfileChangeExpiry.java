package com.apexbank.modules.customer.application.profile;

import com.apexbank.modules.audit.application.AuditRecorder;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProfileChangeExpiry {
    private static final int BATCH_SIZE = 100;
    private final JdbcClient jdbc;
    private final AuditRecorder audit;
    private final Clock clock;

    @Transactional
    public int removeExpiredBatch() {
        return removeExpiredBatch(clock.instant().truncatedTo(ChronoUnit.MICROS), BATCH_SIZE);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public int removeExpiredBatch(Instant cutoff, int batchSize) {
        var removed = jdbc.sql("""
                WITH due AS (
                    SELECT id FROM customer_profile_change_request
                    WHERE status = 'PENDING' AND valid_till <= :cutoff
                    ORDER BY valid_till, id LIMIT :batchSize FOR UPDATE SKIP LOCKED
                )
                DELETE FROM customer_profile_change_request r USING due WHERE r.id = due.id RETURNING r.id
                """).param("cutoff", cutoff.atOffset(ZoneOffset.UTC)).param("batchSize", batchSize).query(UUID.class).list();
        for (UUID id : removed) {
            audit.recordSystemEvent("CUSTOMER_PROFILE_CHANGE_EXPIRED", CustomerProfileChanges.ENTITY, id.toString());
        }
        return removed.size();
    }
}
