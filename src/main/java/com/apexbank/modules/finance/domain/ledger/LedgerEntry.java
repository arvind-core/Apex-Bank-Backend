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
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Table(name = "ledger_entry")
public class LedgerEntry {
    @Id
    private UUID id;

    @Column(nullable = false)
    private UUID financialTransactionId;

    @Column(nullable = false)
    private UUID ledgerAccountId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private EntrySide entryType;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false)
    private Instant entryAt;

    protected LedgerEntry() {
    }

    public LedgerEntry(UUID financialTransactionId, UUID ledgerAccountId, EntrySide entryType,
                       Money amount, Instant entryAt) {
        this.id = UUID.randomUUID();
        this.financialTransactionId = Objects.requireNonNull(financialTransactionId);
        this.ledgerAccountId = Objects.requireNonNull(ledgerAccountId);
        this.entryType = Objects.requireNonNull(entryType);
        this.amount = Money.positive(amount.value()).value();
        this.entryAt = Objects.requireNonNull(entryAt);
    }
}
