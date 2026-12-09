package com.apexbank.modules.idempotency.application.cleanup;

import com.apexbank.modules.idempotency.infrastructure.persistence.IdempotencyRecordRepository;
import java.time.Instant;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class IdempotencyRetentionCleanup {
    public static final int MAX_BATCH_SIZE = 100;

    private final IdempotencyRecordRepository records;

    @Transactional(propagation = Propagation.MANDATORY)
    public int deleteExpiredBatch(Instant cutoff, int batchSize) {
        Objects.requireNonNull(cutoff, "Expiry cutoff is required");
        if (batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("Invalid cleanup batch size");
        }
        return records.deleteExpiredBatch(cutoff, batchSize);
    }
}
