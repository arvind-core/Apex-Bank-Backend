package com.apexbank.modules.account.infrastructure.persistence;

import com.apexbank.modules.account.domain.ScheduledPayment;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface ScheduledPaymentRepository extends Repository<ScheduledPayment, UUID> {
    ScheduledPayment saveAndFlush(ScheduledPayment payment);

    void flush();

    void delete(ScheduledPayment payment);

    @Query("""
            select p.id as id, p.sourceAccountId as sourceAccountId from ScheduledPayment p
            where p.sourceCustomerId = :customer and p.sourceUpiId = :upi and p.status in (SCHEDULED, PROCESSING)
            order by p.id
            """)
    List<SourceInstruction> observeSourceInstructions(UUID customer, UUID upi);

    interface SourceInstruction {
        UUID getId();
        UUID getSourceAccountId();
    }

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from ScheduledPayment p where p.id = :id")
    Optional<ScheduledPayment> lock(UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from ScheduledPayment p where p.id = :id and p.sourceCustomerId = :customer")
    Optional<ScheduledPayment> lockOwned(UUID id, UUID customer);

    @Query("""
            select count(p) from ScheduledPayment p where p.sourceCustomerId = :customer
                and p.status in (SCHEDULED, PROCESSING) and p.executionDeadline >= :now
            """)
    long countOutstanding(UUID customer, Instant now);

    @Query("""
            select count(p) > 0 from ScheduledPayment p
            where p.status = SCHEDULED and p.executionDeadline >= :now and p.scheduledAt < :until
                and (p.sourceAccountId = :account or p.receiverAccountId = :account)
            """)
    boolean conflictsWithSuspension(UUID account, Instant now, Instant until);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select p from ScheduledPayment p
            where p.sourceUpiId = :upi or p.receiverUpiId = :upi order by p.id
            """)
    List<ScheduledPayment> lockUpiDeletionRows(UUID upi);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select p from ScheduledPayment p
            where p.sourceAccountId = :account and p.status = SCHEDULED
                and p.executionDeadline >= :now and p.scheduledAt < :until order by p.id
            """)
    List<ScheduledPayment> lockSuspensionSources(UUID account, Instant now, Instant until);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from ScheduledPayment p where p.sourceAccountId = :account order by p.id")
    List<ScheduledPayment> lockAccountSources(UUID account);

    // Include FK targets of the impending UPI deletes, even when owned by a different sender.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select p from ScheduledPayment p where p.sourceAccountId = :account
                or p.sourceUpiId in :customUpis or p.receiverUpiId in :customUpis order by p.id
            """)
    List<ScheduledPayment> lockClosureRows(UUID account, List<UUID> customUpis);
}
