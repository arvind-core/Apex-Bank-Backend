package com.apexbank.modules.loan.application;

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
public class LoanApplicationExpiry {
    private static final int BATCH_SIZE = 100;
    private final JdbcClient jdbc;
    private final AuditRecorder audit;
    private final Clock clock;

    @Transactional
    public int removeExpiredBatch() {
        var cutoff = clock.instant().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
        var expired = jdbc.sql("""
                WITH due AS (
                    SELECT id FROM loan_application
                    WHERE status IN ('PENDING_REVIEW', 'OFFER_PENDING') AND COALESCE(offer_valid_till, valid_till) <= :cutoff
                    ORDER BY COALESCE(offer_valid_till, valid_till), id LIMIT :batchSize FOR UPDATE SKIP LOCKED
                )
                DELETE FROM loan_application a USING due WHERE a.id = due.id RETURNING a.id
                """).param("cutoff", cutoff).param("batchSize", BATCH_SIZE).query(UUID.class).list();
        for (UUID id : expired) {
            audit.recordSystemEvent("LOAN_APPLICATION_EXPIRED", "LOAN_APPLICATION", id.toString());
        }
        return expired.size();
    }
}
