package com.apexbank.modules.auth.application.cleanup;

import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeInvitationStore;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.recovery.RecoveredLoginIdDeliveryRepository;
import com.apexbank.modules.idempotency.application.cleanup.IdempotencyRetentionCleanup;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
public class AuthenticationDataCleanup {
    private final Clock clock;
    private final OtpChallengeRepository challenges;
    private final RecoveredLoginIdDeliveryRepository deliveries;
    private final IdempotencyRetentionCleanup idempotency;
    private final EmployeeInvitationStore invitations;
    private final TransactionTemplate transaction;

    AuthenticationDataCleanup(Clock clock, OtpChallengeRepository challenges,
                              RecoveredLoginIdDeliveryRepository deliveries, IdempotencyRetentionCleanup idempotency,
                              EmployeeInvitationStore invitations, PlatformTransactionManager transactions) {
        this.clock = clock;
        this.challenges = challenges;
        this.deliveries = deliveries;
        this.idempotency = idempotency;
        this.invitations = invitations;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * Deletes at most the requested number of expired rows from each store in one transaction.
     * A later invocation can reclaim rows skipped because another transaction held their locks.
     */
    public Result runBatch(int batchSize) {
        if (batchSize < 1 || batchSize > IdempotencyRetentionCleanup.MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("Invalid cleanup batch size");
        }
        requireStandaloneInvocation();
        Instant cutoff = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Result result = transaction.execute(status -> deleteBatch(cutoff, batchSize));
        logCommitted(result);
        return result;
    }

    static void requireStandaloneInvocation() {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalTransactionStateException("Authentication cleanup requires a standalone invocation");
        }
    }

    Result deleteBatch(Instant cutoff, int batchSize) {
        // Registration locks idempotency before the OTP. Delete delivery intents explicitly
        // so the OTP delete never waits for a live worker or exceeds the delivery batch limit.
        int records = idempotency.deleteExpiredBatch(cutoff, batchSize);
        int intents = deliveries.deleteExpiredBatch(cutoff, batchSize);
        int otp = challenges.deleteExpiredBatch(cutoff, batchSize);
        int expiredInvitations = invitations.deleteExpiredBatch(cutoff, batchSize);
        return new Result(otp, records, intents, expiredInvitations);
    }

    static void logCommitted(Result result) {
        log.atInfo().addKeyValue("event", "AUTHENTICATION_CLEANUP_COMMITTED")
                .addKeyValue("operation", "AUTHENTICATION_CLEANUP").addKeyValue("outcome", "SUCCEEDED")
                .addKeyValue("otpChallenges", result.otpChallenges())
                .addKeyValue("idempotencyRecords", result.idempotencyRecords())
                .addKeyValue("recoveryDeliveryIntents", result.recoveryDeliveryIntents())
                .addKeyValue("employeeInvitations", result.employeeInvitations())
                .log("Authentication cleanup batch committed");
    }

    public record Result(int otpChallenges, int idempotencyRecords, int recoveryDeliveryIntents, int employeeInvitations) { }
}
