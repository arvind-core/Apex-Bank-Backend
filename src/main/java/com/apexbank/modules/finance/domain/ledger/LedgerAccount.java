package com.apexbank.modules.finance.domain.ledger;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import com.apexbank.modules.finance.domain.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "ledger_account")
public class LedgerAccount {
    public static final String CENTRAL_FUNDING = "CENTRAL_FUNDING";
    public static final String SYSTEM_CAPITAL = "SYSTEM_CAPITAL";

    public enum Type {
        ASSET(EntrySide.DEBIT), LIABILITY(EntrySide.CREDIT), EQUITY(EntrySide.CREDIT),
        INCOME(EntrySide.CREDIT), EXPENSE(EntrySide.DEBIT);

        private final EntrySide normalSide;

        Type(EntrySide normalSide) {
            this.normalSide = normalSide;
        }

        public Money apply(Money balance, EntrySide side, Money amount) {
            Objects.requireNonNull(side);
            Money positive = Money.positive(amount.value());
            return side == normalSide ? balance.add(positive) : balance.subtract(positive);
        }
    }

    public enum Status { ACTIVE, INACTIVE }

    @Id
    private UUID id;

    @Column(nullable = false, updatable = false, length = 64)
    private String accountCode;

    @Column(nullable = false, length = 160)
    private String accountName;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private Type accountType;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal balance;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    protected LedgerAccount() {
    }

    public UUID id() {
        return id;
    }

    public String code() {
        return accountCode;
    }

    public String name() {
        return accountName;
    }

    public Instant updatedAt() {
        return updatedAt;
    }

    public boolean canPost(Type expectedType) {
        return status == Status.ACTIVE && accountType == expectedType;
    }

    public Money balance() {
        return CENTRAL_FUNDING.equals(accountCode) ? Money.nonnegative(balance) : new Money(balance);
    }

    public void applyPosting(EntrySide side, Money amount, Instant timestamp) {
        Money result = accountType.apply(balance(), side, amount);
        this.balance = CENTRAL_FUNDING.equals(accountCode) ? Money.nonnegative(result.value()).value() : result.value();
        this.updatedAt = timestamp;
    }
}
