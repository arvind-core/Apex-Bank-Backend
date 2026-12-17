package com.apexbank.modules.loan.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.UUID;
import lombok.Getter;

@Entity
@Getter
public class Loan {
    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Kolkata");

    @Id private UUID id;
    private UUID applicationId;
    private UUID customerId;
    private UUID loanProductId;
    private long productVersion;
    private UUID originationBranchId;
    private UUID servicingBranchId;
    private UUID disbursementAccountId;
    private UUID emiPaymentAccountId;
    private UUID financialTransactionId;
    private String status;
    private Instant originatedAt;
    private LocalDate originationDate;
    private BigDecimal principal;
    private BigDecimal outstandingPrincipal;
    private BigDecimal processingFee;
    private BigDecimal netProceeds;
    private BigDecimal annualInterestRate;
    private BigDecimal processingFeeRate;
    private BigDecimal earlyClosureFeeRate;
    private BigDecimal overdueFee;
    private LocalTime automaticDebitTime;
    private int firstRetryDays;
    private int finalRetryDays;
    private int lateChargeDays;
    private int tenureMonths;
    private BigDecimal regularEmi;
    private BigDecimal finalEmi;
    private BigDecimal totalInterest;
    private long servicingVersion;
    private Instant servicedAt;
    private Instant closedAt;

    protected Loan() {}

    public static Loan open(LoanApplication application, UUID eventId, Instant postedAt, LoanTerms terms,
                            LoanRepaymentSchedule repayment) {
        var loan = new Loan();
        loan.id = application.getLoanId();
        loan.applicationId = application.getId();
        loan.customerId = application.getCustomerId();
        loan.loanProductId = application.getLoanProductId();
        loan.productVersion = application.getProductVersion();
        loan.originationBranchId = application.getBranchId();
        loan.servicingBranchId = application.getBranchId();
        loan.disbursementAccountId = application.getDisbursementAccountId();
        loan.emiPaymentAccountId = loan.disbursementAccountId;
        loan.financialTransactionId = eventId;
        loan.status = "ACTIVE";
        loan.originatedAt = postedAt;
        loan.originationDate = LocalDate.ofInstant(postedAt, BUSINESS_ZONE);
        loan.principal = repayment.grossAmount();
        loan.outstandingPrincipal = loan.principal;
        loan.processingFee = repayment.processingFee();
        loan.netProceeds = repayment.netProceeds();
        loan.annualInterestRate = terms.annualInterestRate();
        loan.processingFeeRate = terms.processingFeeRate();
        loan.earlyClosureFeeRate = terms.earlyClosureFeeRate();
        loan.overdueFee = terms.overdueFee();
        loan.automaticDebitTime = LocalTime.of(9, 0);
        loan.firstRetryDays = 1;
        loan.finalRetryDays = 2;
        loan.lateChargeDays = 1;
        loan.tenureMonths = application.getRequestedTenureMonths();
        loan.regularEmi = repayment.regularEmi();
        loan.finalEmi = repayment.finalEmi();
        loan.totalInterest = repayment.totalInterest();
        return loan;
    }

    public boolean active() {
        return "ACTIVE".equals(status);
    }

    public void replacePaymentAccount(UUID account, Instant now) {
        emiPaymentAccountId = account;
        markServiced(now);
    }

    public void repay(BigDecimal principalPaid, Instant now) {
        if (!active() || principalPaid.signum() <= 0 || principalPaid.compareTo(outstandingPrincipal) > 0) {
            throw new IllegalStateException("Invalid loan principal settlement");
        }
        outstandingPrincipal = outstandingPrincipal.subtract(principalPaid);
        if (outstandingPrincipal.signum() == 0) {
            status = "CLOSED";
            closedAt = now;
        }
        markServiced(now);
    }

    private void markServiced(Instant now) {
        servicingVersion++;
        servicedAt = now;
    }
}
