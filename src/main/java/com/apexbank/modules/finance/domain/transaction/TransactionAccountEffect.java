package com.apexbank.modules.finance.domain.transaction;

import com.apexbank.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Table(name = "transaction_account_effect")
public class TransactionAccountEffect {
    public enum Direction { DEBIT, CREDIT }

    @Id
    private UUID id;

    @Column(nullable = false)
    private UUID financialTransactionId;

    @Column(nullable = false)
    private UUID accountId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Direction direction;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal previousBalance;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal resultingBalance;

    protected TransactionAccountEffect() {}

    public static TransactionAccountEffect openingCredit(UUID eventId, UUID accountId, Money amount) {
        return transfer(eventId, accountId, Money.ZERO, amount);
    }

    public static TransactionAccountEffect transfer(UUID eventId, UUID accountId, Money before, Money after) {
        var effect = new TransactionAccountEffect();
        effect.id = UUID.randomUUID();
        effect.financialTransactionId = Objects.requireNonNull(eventId);
        effect.accountId = Objects.requireNonNull(accountId);
        var change = after.subtract(before).value();
        effect.direction = change.signum() < 0 ? Direction.DEBIT : Direction.CREDIT;
        effect.amount = Money.positive(change.abs()).value();
        effect.previousBalance = Money.nonnegative(before.value()).value();
        effect.resultingBalance = Money.nonnegative(after.value()).value();
        return effect;
    }
}
