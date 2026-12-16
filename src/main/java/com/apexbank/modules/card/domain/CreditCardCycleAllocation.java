package com.apexbank.modules.card.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Table(name = "credit_card_cycle_payment_allocation")
public class CreditCardCycleAllocation {
    @Id
    private UUID id;
    private UUID financialTransactionId;
    private UUID creditCardId;
    private UUID creditCardBillingCycleId;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal principalAmount;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal chargeAmount;
    private Instant allocatedAt;

    protected CreditCardCycleAllocation() {}

    public CreditCardCycleAllocation(UUID eventId, CreditCardBillingCycle cycle, CreditCardBillingCycle.Reduction reduction,
                                     Instant allocatedAt) {
        id = UUID.randomUUID();
        financialTransactionId = eventId;
        creditCardId = cycle.getCreditCardId();
        creditCardBillingCycleId = cycle.getId();
        principalAmount = reduction.principal();
        chargeAmount = reduction.charges();
        this.allocatedAt = allocatedAt;
    }
}
