package com.apexbank.modules.finance.domain.transaction;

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
import org.hibernate.annotations.DynamicInsert;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@DynamicInsert
@Table(name = "financial_transaction")
public class FinancialTransaction {
    public enum Type { CENTRAL_FUND_INJECTION, BRANCH_INITIAL_FUNDING, BRANCH_FUNDING_APPROVAL, ACCOUNT_INITIAL_FUNDING, ACCOUNT_TRANSFER, DEBIT_CARD_PURCHASE, CREDIT_CARD_PURCHASE,
        CREDIT_CARD_PAYMENT, CREDIT_CARD_ASSESSMENT, CREDIT_CARD_REWARD_EARN, CREDIT_CARD_REWARD_REDEEM,
        CREDIT_CARD_REWARD_EXPIRY, CREDIT_CARD_CREDIT_SETTLEMENT, LOAN_DISBURSEMENT, LOAN_PAYMENT, ACCOUNT_BRANCH_RELOCATION,
        BRANCH_FUNDS_RETURN, BRANCH_DEPOSIT_CONSOLIDATION }

    public enum Status { SUCCESS, FAILED }

    @Id
    private UUID id;

    @Column(name = "transaction_reference", nullable = false, length = 64)
    private String reference;

    @Enumerated(EnumType.STRING)
    @Column(name = "transaction_type", nullable = false, length = 40)
    private Type type;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(length = 32)
    private String paymentMethod;

    @Column(columnDefinition = "numeric")
    private BigDecimal feeAmount;

    private UUID debitCardId;

    private UUID creditCardId;

    private UUID creditCardCustomerId;

    private UUID creditCardBillingCycleId;

    private UUID creditCardPaymentSourceId;
    private UUID creditCardSettlementAccountId;
    private UUID originatedLoanId;

    @Column(columnDefinition = "credit_card_money")
    private BigDecimal creditCardDebtReduction;

    @Column(columnDefinition = "credit_card_money")
    private BigDecimal creditCardLateFee;

    @Column(columnDefinition = "credit_card_money")
    private BigDecimal creditBalanceAppliedAmount;

    private UUID purchaseAccountId;

    @Column(length = 40)
    private String merchantCategory;

    @Column(name = "is_international")
    private Boolean international;

    private Boolean onlinePurchase;

    @Column(columnDefinition = "numeric")
    private BigDecimal appliedFeeRate;

    @Column(nullable = false)
    private Instant transactionAt;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(length = 500)
    private String remark;

    @Column(length = 500)
    private String failureReason;

    protected FinancialTransaction() {
    }

    public static FinancialTransaction loanPayment(String method, Money total, Money charges, Instant time,
                                                    String failure) {
        UUID id = UUID.randomUUID();
        Status status = failure == null ? Status.SUCCESS : Status.FAILED;
        var event = new FinancialTransaction(id, "FT-" + id, Type.LOAN_PAYMENT, status, total, time, time, null, failure);
        event.paymentMethod = Objects.requireNonNull(method);
        event.feeAmount = (status == Status.SUCCESS ? charges : Money.ZERO).value();
        return event;
    }

    public FinancialTransaction(UUID id, String reference, Type type, Status status, Money amount,
                                Instant transactionAt, Instant createdAt, String remark, String failureReason) {
        this.id = Objects.requireNonNull(id);
        this.reference = Objects.requireNonNull(reference);
        this.type = Objects.requireNonNull(type);
        this.status = Objects.requireNonNull(status);
        this.amount = Money.positive(amount.value()).value();
        this.transactionAt = Objects.requireNonNull(transactionAt);
        this.createdAt = Objects.requireNonNull(createdAt);
        this.remark = remark;
        this.failureReason = failureReason;
    }

    public static FinancialTransaction transfer(UUID id, String reference, Status status, String method, Money amount,
                                                Money fee, Instant time, String remark, String failureReason) {
        var event = new FinancialTransaction(id, reference, Type.ACCOUNT_TRANSFER, status, amount, time, time, remark, failureReason);
        event.paymentMethod = Objects.requireNonNull(method);
        event.feeAmount = Money.nonnegative(fee.value()).value();
        return event;
    }

    public static FinancialTransaction debitCardPurchase(UUID id, UUID card, UUID account, String category,
                                                          boolean international, boolean online, Money amount, Money fee,
                                                          BigDecimal feeRate, Instant time) {
        var event = new FinancialTransaction(id, "FT-" + id, Type.DEBIT_CARD_PURCHASE, Status.SUCCESS,
                amount, time, time, null, null);
        event.paymentMethod = "DEBIT_CARD";
        event.feeAmount = Money.nonnegative(fee.value()).value();
        event.debitCardId = Objects.requireNonNull(card);
        event.purchaseAccountId = Objects.requireNonNull(account);
        event.merchantCategory = Objects.requireNonNull(category);
        event.international = international;
        event.onlinePurchase = online;
        event.appliedFeeRate = Objects.requireNonNull(feeRate);
        return event;
    }

    public static FinancialTransaction creditCardPurchase(UUID id, UUID customer, UUID card, UUID cycle, String category,
                                                          boolean international, boolean online, Money amount, Money fee,
                                                          BigDecimal feeRate, Money creditApplied, Instant time, String failureCode) {
        var status = failureCode == null ? Status.SUCCESS : Status.FAILED;
        var event = new FinancialTransaction(id, "FT-" + id, Type.CREDIT_CARD_PURCHASE, status, amount,
                time, time, null, failureCode);
        event.paymentMethod = "CREDIT_CARD";
        event.creditCardId = Objects.requireNonNull(card);
        event.creditCardCustomerId = Objects.requireNonNull(customer);
        event.creditCardBillingCycleId = Objects.requireNonNull(cycle);
        event.merchantCategory = Objects.requireNonNull(category);
        event.international = international;
        event.onlinePurchase = online;
        event.appliedFeeRate = Objects.requireNonNull(feeRate);
        event.feeAmount = (status == Status.SUCCESS ? fee : Money.ZERO).value();
        event.creditBalanceAppliedAmount = (status == Status.SUCCESS ? creditApplied : Money.ZERO).value();
        return event;
    }

    public static FinancialTransaction creditCardActivity(Type type, UUID cardId, UUID customerId, UUID cycleId,
                                                          Money amount, Money debtReduction, Money lateFee,
                                                          UUID payingAccount, String method, Instant time,
                                                          String remark, String failureReason) {
        UUID id = UUID.randomUUID();
        var event = new FinancialTransaction(id, "FT-" + id, type,
                failureReason == null ? Status.SUCCESS : Status.FAILED, amount, time, time, remark, failureReason);
        event.creditCardId = Objects.requireNonNull(cardId);
        event.creditCardCustomerId = Objects.requireNonNull(customerId);
        event.creditCardBillingCycleId = cycleId;
        event.creditCardPaymentSourceId = payingAccount;
        event.paymentMethod = method;
        event.creditCardDebtReduction = debtReduction == null ? null : Money.nonnegative(debtReduction.value()).value();
        event.creditCardLateFee = lateFee == null ? null : Money.nonnegative(lateFee.value()).value();
        return event;
    }

    public static FinancialTransaction creditCardSettlement(UUID cardId, UUID customerId, UUID destinationId, Money amount,
                                                            Instant time) {
        var event = creditCardActivity(Type.CREDIT_CARD_CREDIT_SETTLEMENT, cardId, customerId, null,
                amount, null, null, null, null, time, null, null);
        event.creditCardSettlementAccountId = Objects.requireNonNull(destinationId);
        return event;
    }

    public static FinancialTransaction loanDisbursement(UUID loanId, Money principal, Money fee, Instant time) {
        UUID id = UUID.randomUUID();
        var event = new FinancialTransaction(id, "FT-" + id, Type.LOAN_DISBURSEMENT, Status.SUCCESS,
                principal, time, time, null, null);
        event.originatedLoanId = Objects.requireNonNull(loanId);
        event.feeAmount = Money.nonnegative(fee.value()).value();
        return event;
    }

    public String reference() {
        return reference;
    }

    public UUID id() {
        return id;
    }
}
