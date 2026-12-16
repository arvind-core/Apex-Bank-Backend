package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.scheduled.CreditCardMaintenanceRequested;
import com.apexbank.modules.card.domain.CreditCardBillingCycle;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class CreditCardMaintenance {
    private static final int BATCH_SIZE = 100;
    private static final int REQUIRED_REMAINING_MILLIS = 15_000;

    private final CreditCards cards;
    private final CreditCardBilling billing;
    private final CreditCardPayments payments;
    private final CreditCardRewards rewards;
    private final CreditCardExpiry expiry;
    private final JdbcClient jdbc;

    @EventListener
    public void run(CreditCardMaintenanceRequested job) {
        var today = LocalDate.ofInstant(cards.now(), CreditCardBillingCycle.BUSINESS_ZONE);
        for (var card : jdbc.sql("""
                SELECT cy.credit_card_id FROM credit_card_billing_cycle cy
                WHERE cy.status = 'OPEN' AND cy.cycle_end_date <= :today
                ORDER BY cy.cycle_end_date, cy.id LIMIT :batch
                """).param("today", today).param("batch", BATCH_SIZE).query(UUID.class).list()) {
            requireTime(job);
            billing.closeElapsed(card);
        }
        for (var target : cycles("""
                SELECT cy.credit_card_id, cy.id FROM credit_card_billing_cycle cy JOIN credit_card c ON c.id = cy.credit_card_id
                WHERE c.status <> 'CLOSED' AND cy.billed_at IS NOT NULL
                    AND cy.automatic_payment_attempted_at IS NULL AND cy.due_date <= :today
                ORDER BY (cy.due_date = :today) DESC, cy.due_date, cy.id LIMIT :batch
                """, today)) {
            requireTime(job);
            payments.automatic(target.card(), target.item());
        }
        for (var target : cycles("""
                SELECT cy.credit_card_id, cy.id FROM credit_card_billing_cycle cy JOIN credit_card c ON c.id = cy.credit_card_id
                WHERE c.status <> 'CLOSED' AND cy.billed_at IS NOT NULL AND cy.assessed_at IS NULL AND cy.due_date < :today
                ORDER BY cy.due_date, cy.id LIMIT :batch
                """, today)) {
            requireTime(job);
            billing.assess(target.card(), target.item());
        }
        var now = cards.now().atOffset(ZoneOffset.UTC);
        for (var lot : jdbc.sql("""
                SELECT credit_card_id, id FROM credit_card_reward_lot WHERE expires_at <= :now AND remaining_points > 0
                ORDER BY expires_at, id LIMIT :batch
                """).param("now", now).param("batch", BATCH_SIZE).query((row, index) ->
                new Work(row.getObject("credit_card_id", UUID.class), row.getObject("id", UUID.class))).list()) {
            requireTime(job);
            rewards.expire(lot.card(), lot.item());
        }
        requireTime(job);
        expiry.expireBatch();
    }

    private List<Work> cycles(String sql, LocalDate today) {
        return jdbc.sql(sql).param("today", today).param("batch", BATCH_SIZE)
                .query((row, index) -> new Work(row.getObject("credit_card_id", UUID.class), row.getObject("id", UUID.class))).list();
    }

    private static void requireTime(CreditCardMaintenanceRequested job) {
        if (job.remainingMillis().getAsInt() <= REQUIRED_REMAINING_MILLIS) {
            throw new IllegalStateException("Insufficient invocation time for credit card maintenance");
        }
    }

    private record Work(UUID card, UUID item) {}
}
