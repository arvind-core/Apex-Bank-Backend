package com.apexbank.modules.loan.domain;

import com.apexbank.shared.money.Money;
import jakarta.persistence.Embeddable;
import java.math.BigDecimal;

@Embeddable
public record LoanTerms(BigDecimal minimumAmount, BigDecimal maximumAmount, BigDecimal annualInterestRate,
                        Integer minimumTenureMonths, Integer maximumTenureMonths, BigDecimal processingFeeRate,
                        BigDecimal earlyClosureFeeRate, Integer minimumAge, Integer maximumAge,
                        Integer minimumTrustScore, BigDecimal overdueFee) {
    public LoanTerms {
        minimumAmount = amount(minimumAmount, 1, 10_000_000);
        maximumAmount = amount(maximumAmount, 1, 10_000_000);
        annualInterestRate = decimal(annualInterestRate, 0, 60, 4);
        processingFeeRate = decimal(processingFeeRate, 0, 10, 4);
        earlyClosureFeeRate = decimal(earlyClosureFeeRate, 0, 10, 4);
        overdueFee = amount(overdueFee, 0, 10_000);
        requireRange(minimumTenureMonths, 1, 360);
        requireRange(maximumTenureMonths, 1, 360);
        requireRange(minimumAge, 18, 100);
        requireRange(maximumAge, 18, 100);
        requireRange(minimumTrustScore, 1, 100);
        if (minimumAmount.compareTo(maximumAmount) > 0 || minimumTenureMonths > maximumTenureMonths
                || minimumAge > maximumAge) {
            throw new IllegalArgumentException("Loan limits must be ordered");
        }
    }

    public static BigDecimal amount(BigDecimal amount, int minimum, int maximum) {
        return new Money(decimal(amount, minimum, maximum, 2)).value();
    }

    public boolean permitsAmount(BigDecimal amount) {
        return amount.compareTo(minimumAmount) >= 0 && amount.compareTo(maximumAmount) <= 0;
    }

    public boolean permitsTenure(int months) {
        return months >= minimumTenureMonths && months <= maximumTenureMonths;
    }

    public boolean permitsApplicant(int age, int score) {
        return age >= minimumAge && age <= maximumAge && score >= minimumTrustScore && score <= 100;
    }

    private static BigDecimal decimal(BigDecimal value, int minimum, int maximum, int scale) {
        if (value == null || value.scale() > scale || value.compareTo(BigDecimal.valueOf(minimum)) < 0
                || value.compareTo(BigDecimal.valueOf(maximum)) > 0) {
            throw new IllegalArgumentException("Loan decimal is outside the supported bounds or scale");
        }
        return value.setScale(scale);
    }

    private static void requireRange(Integer value, int minimum, int maximum) {
        if (value == null || value < minimum || value > maximum) {
            throw new IllegalArgumentException("Loan value is outside the supported bounds");
        }
    }
}
