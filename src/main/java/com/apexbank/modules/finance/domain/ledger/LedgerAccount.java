package com.apexbank.modules.finance.domain.ledger;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import com.apexbank.shared.money.Money;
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
    public static final String ACCOUNT_OPENING_EXPENSE = "ACCOUNT_OPENING_EXPENSE";
    public static final String TRANSFER_FEE_BACKING = "TRANSFER_FEE_BACKING";
    public static final String LOAN_RECEIVABLES = "LOAN_RECEIVABLES";
    public static final String LOAN_FEE_BACKING = "LOAN_FEE_BACKING";
    public static final String LOAN_INTEREST_INCOME = "LOAN_INTEREST_INCOME";
    public static final String FEE_INCOME = "FEE_INCOME";
    public static final String CREDIT_CARD_REPAYMENT_BACKING = "CREDIT_CARD_REPAYMENT_BACKING";
    public static final String INTEREST_INCOME = "INTEREST_INCOME";
    public static final String REWARDS_EXPENSE = "REWARDS_EXPENSE";
    public static final String REWARDS_LIABILITY = "REWARDS_LIABILITY";
    public static final String CREDIT_CARD_RECEIVABLES = "CREDIT_CARD_RECEIVABLES";
    public static final String CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY = "CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY";
    public static final String CARD_PURCHASE_BACKING = "CARD_PURCHASE_BACKING";
    public static final String MERCHANT_SETTLEMENT_CLEARING = "MERCHANT_SETTLEMENT_CLEARING";
    private static final String BRANCH_FUNDS_PREFIX = "BRANCH_FUNDS:";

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

    @Column(updatable = false)
    private UUID branchId;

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

    public static LedgerAccount openBranchFunds(UUID branchId, Instant now) {
        return openBranchPosition(branchId, branchFundsCode(branchId), "Branch Funds", Type.ASSET, now);
    }

    public static String branchFundsCode(UUID branchId) {
        return BRANCH_FUNDS_PREFIX + branchId;
    }

    public static String depositBackingCode(UUID branchId) {
        return "CUSTOMER_DEPOSIT_BACKING:" + branchId;
    }

    public static String depositLiabilityCode(UUID branchId) {
        return "CUSTOMER_DEPOSIT_LIABILITY:" + branchId;
    }

    public static LedgerAccount openDepositBacking(UUID branchId, Instant now) {
        return openBranchPosition(branchId, depositBackingCode(branchId), "Customer Deposit Backing", Type.ASSET, now);
    }

    public static LedgerAccount openDepositLiability(UUID branchId, Instant now) {
        return openBranchPosition(branchId, depositLiabilityCode(branchId), "Customer Deposit Liability", Type.LIABILITY, now);
    }

    private static LedgerAccount openBranchPosition(UUID branchId, String code, String name, Type type, Instant now) {
        LedgerAccount account = new LedgerAccount();
        account.id = UUID.randomUUID();
        account.branchId = Objects.requireNonNull(branchId, "Branch is required");
        account.accountCode = code;
        account.accountName = name;
        account.accountType = type;
        account.status = Status.ACTIVE;
        account.balance = Money.ZERO.value();
        account.createdAt = Objects.requireNonNull(now, "Creation time is required");
        account.updatedAt = now;
        return account;
    }

    UUID branchId() {
        return branchId;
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
        return requiresNonnegativeBalance() ? Money.nonnegative(balance) : new Money(balance);
    }

    public void applyPosting(EntrySide side, Money amount, Instant timestamp) {
        Money result = accountType.apply(balance(), side, amount);
        this.balance = requiresNonnegativeBalance() ? Money.nonnegative(result.value()).value() : result.value();
        this.updatedAt = timestamp;
    }

    private boolean requiresNonnegativeBalance() {
        return branchId != null || CENTRAL_FUNDING.equals(accountCode) || ACCOUNT_OPENING_EXPENSE.equals(accountCode)
                || LOAN_RECEIVABLES.equals(accountCode) || LOAN_FEE_BACKING.equals(accountCode)
                || LOAN_INTEREST_INCOME.equals(accountCode)
                || TRANSFER_FEE_BACKING.equals(accountCode) || FEE_INCOME.equals(accountCode)
                || CREDIT_CARD_RECEIVABLES.equals(accountCode) || CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY.equals(accountCode)
                || CREDIT_CARD_REPAYMENT_BACKING.equals(accountCode) || INTEREST_INCOME.equals(accountCode)
                || REWARDS_EXPENSE.equals(accountCode) || REWARDS_LIABILITY.equals(accountCode);
    }
}
