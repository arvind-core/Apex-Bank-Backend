package com.apexbank.modules.loan.domain;

import com.apexbank.shared.money.Money;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

/** The paise-level schedule used for a preview and for eventual disbursement. */
public record LoanRepaymentSchedule(BigDecimal grossAmount, BigDecimal processingFee, BigDecimal netProceeds,
                                    BigDecimal regularEmi, BigDecimal finalEmi, BigDecimal totalInterest,
                                    BigDecimal totalInstallmentsPayable, List<Installment> installments) {
    private static final BigDecimal MONTHLY_RATE_DIVISOR = BigDecimal.valueOf(1200);

    public LoanRepaymentSchedule {
        installments = List.copyOf(installments);
    }

    public static LoanRepaymentSchedule calculate(BigDecimal amount, int months, BigDecimal annualRate,
                                                  BigDecimal feeRate, LocalDate disbursementDate) {
        BigDecimal principal = Money.positive(amount).value();
        if (months < 1 || months > 360 || annualRate.signum() < 0 || annualRate.compareTo(BigDecimal.valueOf(60)) > 0
                || annualRate.stripTrailingZeros().scale() > 4 || feeRate.signum() < 0
                || feeRate.compareTo(BigDecimal.TEN) > 0 || feeRate.stripTrailingZeros().scale() > 4) {
            throw new IllegalArgumentException("Invalid loan schedule terms");
        }
        BigDecimal fee = paise(principal.multiply(feeRate).movePointLeft(2));
        BigDecimal net = Money.positive(principal.subtract(fee)).value();
        BigDecimal regularEmi = regularInstallment(principal, months, annualRate.stripTrailingZeros());
        BigDecimal outstanding = principal;
        BigDecimal totalInterest = Money.ZERO.value();
        List<Installment> installments = new ArrayList<>(months);
        for (int number = 1; number <= months; number++) {
            BigDecimal interest = outstanding.multiply(annualRate).divide(MONTHLY_RATE_DIVISOR, 2, RoundingMode.HALF_UP);
            BigDecimal principalPaid = number == months ? outstanding : regularEmi.subtract(interest);
            if (principalPaid.signum() <= 0 || (number < months && principalPaid.compareTo(outstanding) >= 0)) {
                throw new IllegalArgumentException("Loan installments cannot amortize the principal as quoted");
            }
            outstanding = outstanding.subtract(principalPaid);
            totalInterest = totalInterest.add(interest);
            BigDecimal installment = Money.positive(principalPaid.add(interest)).value();
            installments.add(new Installment(number, dueDate(disbursementDate, number), installment,
                    principalPaid, interest, outstanding));
        }
        BigDecimal totalPayable = Money.positive(principal.add(totalInterest)).value();
        return new LoanRepaymentSchedule(principal, fee, net, regularEmi, installments.getLast().amount(),
                totalInterest, totalPayable, installments);
    }

    private static BigDecimal regularInstallment(BigDecimal principal, int months, BigDecimal annualRate) {
        if (annualRate.signum() == 0) {
            return principal.divide(BigDecimal.valueOf(months), 2, RoundingMode.HALF_UP);
        }
        // Expand the monthly rate as a fraction so the only rounding is at the final division.
        BigDecimal growthPower = MONTHLY_RATE_DIVISOR.add(annualRate).pow(months);
        BigDecimal divisorPower = MONTHLY_RATE_DIVISOR.pow(months);
        BigDecimal numerator = principal.multiply(annualRate).multiply(growthPower);
        BigDecimal denominator = MONTHLY_RATE_DIVISOR.multiply(growthPower.subtract(divisorPower));
        return numerator.divide(denominator, 2, RoundingMode.HALF_UP);
    }

    private static LocalDate dueDate(LocalDate disbursementDate, int number) {
        YearMonth month = YearMonth.from(disbursementDate).plusMonths(number);
        return month.atDay(Math.min(disbursementDate.getDayOfMonth(), month.lengthOfMonth()));
    }

    private static BigDecimal paise(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP);
    }

    public record Installment(int number, LocalDate dueDate, BigDecimal amount, BigDecimal principal,
                              BigDecimal interest, BigDecimal remainingPrincipal) {}
}
