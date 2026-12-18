package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.scheduled.CreditCardMaintenanceRequested;
import com.apexbank.modules.card.domain.CreditCardBillingCycle;
import com.apexbank.shared.exception.ApexBankException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
public class CreditCardMaintenance {
    private static final int BATCH_SIZE = 100;
    // Leave time for pool acquisition, driver timeout, and reporting an incomplete invocation.
    private static final int REQUIRED_REMAINING_MILLIS = 30_000;

    private final CreditCards cards;
    private final CreditCardBilling billing;
    private final CreditCardPayments payments;
    private final CreditCardRewards rewards;
    private final CreditCardExpiry expiry;
    private final JdbcClient jdbc;
    private final TransactionTemplate reads;
    private final TransactionTemplate writes;

    public CreditCardMaintenance(CreditCards cards, CreditCardBilling billing, CreditCardPayments payments,
                                 CreditCardRewards rewards, CreditCardExpiry expiry, JdbcClient jdbc,
                                 PlatformTransactionManager transactions) {
        this.cards = cards;
        this.billing = billing;
        this.payments = payments;
        this.rewards = rewards;
        this.expiry = expiry;
        this.jdbc = jdbc;
        reads = new TransactionTemplate(transactions);
        reads.setReadOnly(true);
        writes = new TransactionTemplate(transactions);
    }

    @EventListener
    public void run(CreditCardMaintenanceRequested job) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Credit card maintenance must run outside a transaction");
        }
        var pass = new Pass(job);
        var now = cards.now();
        var today = LocalDate.ofInstant(now, CreditCardBillingCycle.BUSINESS_ZONE);

        // Protect today's debit window before processing older work.
        automatic(pass, today, true);
        scan(pass, "statement rollover", """
                SELECT cy.credit_card_id, cy.id, cy.cycle_end_date AS eligible_at
                FROM credit_card_billing_cycle cy JOIN credit_card c ON c.id = cy.credit_card_id
                WHERE c.status <> 'CLOSED' AND cy.status = 'OPEN' AND cy.cycle_end_date <= :cutoff
                """, today, LocalDate.class, work -> billing.closeElapsed(work.card()) ? Result.DONE : Result.DEFERRED);
        // Catch statements that the rollover just made eligible, followed by past due dates.
        automatic(pass, today, true);
        automatic(pass, today, false);
        scan(pass, "due-date assessment", """
                SELECT cy.credit_card_id, cy.id, cy.due_date AS eligible_at
                FROM credit_card_billing_cycle cy JOIN credit_card c ON c.id = cy.credit_card_id
                WHERE c.status <> 'CLOSED' AND cy.billed_at IS NOT NULL AND cy.assessed_at IS NULL
                    AND cy.due_date < :cutoff
                """, today, LocalDate.class, work -> {
            billing.assess(work.card(), work.item());
            return Result.DONE;
        });
        scan(pass, "closed statement scoring", """
                SELECT credit_card_id, id, due_date AS eligible_at FROM credit_card_billing_cycle
                WHERE closed_score_pending AND due_date < :cutoff
                """, today, LocalDate.class, work -> {
            billing.scoreClosedStatement(work.card(), work.item());
            return Result.DONE;
        });
        scan(pass, "reward expiry", """
                SELECT credit_card_id, id, expires_at AS eligible_at
                FROM credit_card_reward_lot WHERE expires_at <= :cutoff AND remaining_points > 0
                """, now.atOffset(ZoneOffset.UTC), OffsetDateTime.class, work -> {
            rewards.expire(work.card(), work.item());
            return Result.DONE;
        });
        expireCardsAndRequests(pass);
        boolean timeAvailable = pass.hasTime();
        if (pass.missed != 0) {
            log.warn("event=CREDIT_CARD_AUTOMATIC_PAYMENT_MISSED_WINDOW count={}", pass.missed);
        }
        if (!timeAvailable || pass.incomplete != 0) {
            log.warn("event=CREDIT_CARD_MAINTENANCE_INCOMPLETE deferredOrFailed={} timeAvailable={}",
                    pass.incomplete, timeAvailable);
            throw new IllegalStateException("Credit card maintenance incomplete (" + pass.incomplete
                    + " deferred or failed operations, time available=" + timeAvailable + ")");
        }
    }

    private void automatic(Pass pass, LocalDate today, boolean dueToday) {
        var comparison = dueToday ? "=" : "<";
        scan(pass, dueToday ? "due-day automatic repayment" : "missed automatic repayment", """
                SELECT cy.credit_card_id, cy.id, cy.due_date AS eligible_at
                FROM credit_card_billing_cycle cy JOIN credit_card c ON c.id = cy.credit_card_id
                WHERE c.status <> 'CLOSED' AND cy.billed_at IS NOT NULL AND cy.automatic_payment_attempted_at IS NULL
                    AND cy.due_date %s :cutoff
                """.formatted(comparison), today, LocalDate.class, work -> {
            if (dueToday && !pass.attemptedToday.add(work.item())) {
                return Result.DONE;
            }
            return switch (payments.automatic(work.card(), work.item())) {
                case COMPLETED -> Result.DONE;
                case DEFERRED -> Result.DEFERRED;
                case MISSED_WINDOW -> Result.MISSED_WINDOW;
            };
        });
    }

    private <T> void scan(Pass pass, String step, String candidates, T cutoff, Class<T> type, Execute<T> execute) {
        Work<T> cursor = null;
        while (pass.hasTime()) {
            List<Work<T>> batch;
            try {
                var after = cursor;
                batch = inTransaction(reads, () -> page(candidates, cutoff, type, after));
            } catch (RuntimeException failure) {
                pass.fail(step + " scan", failure);
                return;
            }
            for (var work : batch) {
                if (!pass.hasTime()) {
                    return;
                }
                try {
                    var result = inTransaction(writes, () -> execute.run(work));
                    if (result == Result.DEFERRED) {
                        pass.incomplete++;
                    } else if (result == Result.MISSED_WINDOW) {
                        pass.missed++;
                    }
                } catch (RuntimeException failure) {
                    pass.fail(step, failure);
                }
                cursor = work;
            }
            if (batch.size() < BATCH_SIZE) {
                return;
            }
        }
    }

    private <T> List<Work<T>> page(String candidates, T cutoff, Class<T> type, Work<T> after) {
        var keyset = after == null ? "" : "WHERE (eligible_at, id) > (:lastTime, :lastId)";
        var query = jdbc.sql("SELECT * FROM (" + candidates + ") AS pending " + keyset
                + " ORDER BY eligible_at, id LIMIT :batch").param("cutoff", cutoff).param("batch", BATCH_SIZE);
        if (after != null) {
            query.param("lastTime", after.eligibleAt()).param("lastId", after.item());
        }
        return query.query((row, index) -> new Work<>(row.getObject("credit_card_id", UUID.class),
                row.getObject("id", UUID.class), row.getObject("eligible_at", type))).list();
    }

    private void expireCardsAndRequests(Pass pass) {
        try {
            while (pass.hasTime() && inTransaction(writes, expiry::expireBatch) > 0) {
                // Each expiry batch commits before the next batch starts.
            }
        } catch (RuntimeException failure) {
            pass.fail("card and request expiry", failure);
        }
    }

    private <T> T inTransaction(TransactionTemplate template, Supplier<T> operation) {
        return template.execute(status -> {
            jdbc.sql("SET LOCAL transaction_timeout = '12s'").update();
            jdbc.sql("SET LOCAL lock_timeout = '3s'").update();
            jdbc.sql("SET LOCAL statement_timeout = '8s'").update();
            return operation.get();
        });
    }

    private record Work<T>(UUID card, UUID item, T eligibleAt) {}

    private enum Result { DONE, DEFERRED, MISSED_WINDOW }

    @FunctionalInterface
    private interface Execute<T> {
        Result run(Work<T> work);
    }

    private static final class Pass {
        private final CreditCardMaintenanceRequested job;
        private final Set<UUID> attemptedToday = new HashSet<>();
        private int incomplete;
        private int missed;

        private Pass(CreditCardMaintenanceRequested job) {
            this.job = job;
        }

        private boolean hasTime() {
            return !Thread.currentThread().isInterrupted()
                    && job.remainingMillis().getAsInt() > REQUIRED_REMAINING_MILLIS;
        }

        private void fail(String step, RuntimeException failure) {
            incomplete++;
            String code = failure instanceof ApexBankException business ? business.getErrorCode() : failure.getClass().getSimpleName();
            log.warn("Credit card maintenance {} failed ({})", step, code);
        }
    }
}
