package com.apexbank.modules.finance.domain.ledger;

import com.apexbank.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "branch_financial_position")
public class BranchFinancialPosition {
    @Id
    @Column(updatable = false)
    private UUID branchId;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "funding_account_id", nullable = false, unique = true, updatable = false)
    private LedgerAccount fundingAccount;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal customerDepositPosition;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    protected BranchFinancialPosition() {
    }

    public static BranchFinancialPosition open(LedgerAccount fundingAccount, Instant now) {
        BranchFinancialPosition position = new BranchFinancialPosition();
        position.fundingAccount = Objects.requireNonNull(fundingAccount, "Funding account is required");
        position.branchId = Objects.requireNonNull(fundingAccount.branchId(), "Funding account must belong to a branch");
        position.customerDepositPosition = Money.ZERO.value();
        position.createdAt = Objects.requireNonNull(now, "Creation time is required");
        position.updatedAt = now;
        return position;
    }

    public UUID fundingAccountId() {
        return fundingAccount.id();
    }

    public Money branchFunds() {
        return fundingAccount.balance();
    }

    public Money customerDepositPosition() {
        return Money.nonnegative(customerDepositPosition);
    }

    public void creditCustomerDeposits(Money amount, Instant timestamp) {
        customerDepositPosition = customerDepositPosition().add(Money.positive(amount.value())).value();
        updatedAt = timestamp;
    }

    public void debitCustomerDeposits(Money amount, Instant timestamp) {
        customerDepositPosition = Money.nonnegative(customerDepositPosition().subtract(Money.positive(amount.value())).value()).value();
        updatedAt = timestamp;
    }

    public Instant depositUpdatedAt() {
        return updatedAt;
    }

    public Instant updatedAt() {
        Instant ledgerUpdatedAt = fundingAccount.updatedAt();
        return ledgerUpdatedAt.isAfter(updatedAt) ? ledgerUpdatedAt : updatedAt;
    }
}
