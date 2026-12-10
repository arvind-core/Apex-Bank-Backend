package com.apexbank.modules.finance.domain.ledger;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

import com.apexbank.modules.finance.domain.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Table(name = "central_ledger_movement")
public class CentralLedgerMovement {
    @Id
    private UUID financialTransactionId;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal previousBalance;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal resultingBalance;

    protected CentralLedgerMovement() {
    }

    public CentralLedgerMovement(UUID financialTransactionId, Money previousBalance, Money resultingBalance) {
        this.financialTransactionId = Objects.requireNonNull(financialTransactionId);
        this.previousBalance = Money.nonnegative(previousBalance.value()).value();
        this.resultingBalance = Money.nonnegative(resultingBalance.value()).value();
    }
}
