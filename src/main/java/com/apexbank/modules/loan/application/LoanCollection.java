package com.apexbank.modules.loan.application;

import com.apexbank.modules.account.application.scheduled.LoanCollectionRequested;
import com.apexbank.modules.loan.domain.Loan;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Slf4j
public class LoanCollection {
    private static final int BATCH_SIZE = 64;
    private static final int MIN_REMAINING_MILLIS = 30_000;
    private final LoanServicing servicing;
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public LoanCollection(LoanServicing servicing, JdbcClient jdbc, PlatformTransactionManager manager, Clock clock) {
        this.servicing = servicing;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
        this.clock = clock;
    }

    @EventListener
    public void process(LoanCollectionRequested job) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Loan collection requires independent transactions");
        }
        if (!timeAvailable(job)) {
            throw new IllegalStateException("Insufficient time for loan collection");
        }
        var now = clock.instant().atOffset(ZoneOffset.UTC);
        var date = LocalDate.ofInstant(now.toInstant(), Loan.BUSINESS_ZONE);
        int incomplete = run(job, slots("closes_at > :now", "opens_at", now), this::collect);
        if (timeAvailable(job)) {
            var loans = jdbc.sql("""
                    SELECT loan_id FROM (
                        SELECT loan_id, min(due_date) AS earliest
                        FROM (SELECT loan_id, due_date FROM loan_emi WHERE status = 'PENDING' AND due_date < :date
                            ORDER BY due_date, id LIMIT :limit) eligible
                        GROUP BY loan_id
                    ) batch ORDER BY earliest, loan_id
                    """).param("date", date).param("limit", BATCH_SIZE).query(UUID.class).list();
            incomplete += run(job, loans, servicing::assess);
        }
        if (timeAvailable(job)) {
            incomplete += run(job, slots("closes_at <= :now", "closes_at", now), this::collect);
        }
        if (incomplete != 0 || !timeAvailable(job)) {
            throw new IllegalStateException("Loan collection did not complete all selected operations");
        }
    }

    private List<SlotWork> slots(String window, String order, java.time.OffsetDateTime now) {
        return jdbc.sql("""
                SELECT loan_id, installment_id, slot FROM loan_collection_slot
                WHERE outcome IS NULL AND opens_at <= :now AND %s
                ORDER BY %s, installment_id, slot LIMIT :limit
                """.formatted(window, order)).param("now", now).param("limit", BATCH_SIZE)
                .query((row, index) -> new SlotWork(row.getObject("loan_id", UUID.class), row.getObject("installment_id", UUID.class),
                        row.getInt("slot"))).list();
    }

    private void collect(SlotWork work) {
        servicing.collect(work.loan(), work.emi(), work.slot());
    }

    private <T> int run(LoanCollectionRequested job, List<T> batch, Consumer<T> process) {
        int failures = 0;
        for (T item : batch) {
            if (!timeAvailable(job)) {
                return failures + 1;
            }
            try {
                transactions.executeWithoutResult(tx -> {
                    jdbc.sql("SET LOCAL lock_timeout = '2s'").update();
                    process.accept(item);
                });
            } catch (RuntimeException failure) {
                failures++;
                log.warn("event=LOAN_COLLECTION_TRANSACTION_FAILED failureType={}", failure.getClass().getSimpleName());
            }
        }
        return failures;
    }

    private static boolean timeAvailable(LoanCollectionRequested job) {
        return job.remainingMillis().getAsInt() > MIN_REMAINING_MILLIS;
    }

    private record SlotWork(UUID loan, UUID emi, int slot) {}
}
