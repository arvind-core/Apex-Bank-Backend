package com.apexbank.modules.customer.application.profile;

import com.apexbank.modules.audit.application.AuditRecorder;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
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
        var cutoff = clock.instant().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
        var removed = jdbc.sql("""
                WITH due AS (
                    SELECT id FROM customer_profile_change_request
                    WHERE status = 'PENDING' AND valid_till <= :cutoff
                    ORDER BY valid_till, id LIMIT :batchSize FOR UPDATE SKIP LOCKED
                )
                DELETE FROM customer_profile_change_request r USING due WHERE r.id = due.id RETURNING r.id
                """).param("cutoff", cutoff).param("batchSize", BATCH_SIZE).query(UUID.class).list();
        for (UUID id : removed) {
            audit.recordSystemEvent("CUSTOMER_PROFILE_CHANGE_EXPIRED", CustomerProfileChanges.ENTITY, id.toString());
        }
        return removed.size();
    }
}
