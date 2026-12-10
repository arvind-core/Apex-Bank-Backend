package com.apexbank.modules.finance.domain.ledger;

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
@Table(name = "branch_financial_movement")
public class BranchFinancialMovement {
    public enum PositionType { BRANCH_FUNDS, CUSTOMER_DEPOSIT_POSITION }
    public enum Direction { INCREASE, DECREASE }

    @Id
    private UUID id;

    @Column(nullable = false)
    private UUID financialTransactionId;

    @Column(nullable = false)
    private UUID branchId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private PositionType positionType;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Direction direction;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal previousPosition;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal resultingPosition;

    protected BranchFinancialMovement() {
    }

    public BranchFinancialMovement(UUID financialTransactionId, UUID branchId, PositionType positionType,
                                   Money previousPosition, Money resultingPosition) {
        this.id = UUID.randomUUID();
        this.financialTransactionId = Objects.requireNonNull(financialTransactionId);
        this.branchId = Objects.requireNonNull(branchId);
        this.positionType = Objects.requireNonNull(positionType);
        this.previousPosition = Money.nonnegative(previousPosition.value()).value();
        this.resultingPosition = Money.nonnegative(resultingPosition.value()).value();
        BigDecimal change = this.resultingPosition.subtract(this.previousPosition);
        this.amount = Money.positive(change.abs()).value();
        this.direction = change.signum() > 0 ? Direction.INCREASE : Direction.DECREASE;
    }
}
