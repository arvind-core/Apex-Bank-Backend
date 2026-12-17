package com.apexbank.modules.loan.domain;

import com.apexbank.shared.money.Money;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class LoanClosurePricing {
    private LoanClosurePricing() {}

    public static Price calculate(LocalDate originated, LocalDate asOf, BigDecimal principal, BigDecimal feeRate,
                                  List<Installment> schedule) {
        var portions = new ArrayList<Portion>();
        BigDecimal totalInterest = Money.ZERO.value();
        BigDecimal totalCharges = Money.ZERO.value();
        LocalDate periodStart = originated;
        boolean pricedPartialPeriod = false;
        for (var installment : schedule) {
            if (installment.unpaid()) {
                var future = installment.dueDate().isAfter(asOf);
                BigDecimal interest = Money.ZERO.value();
                if (!future) {
                    interest = installment.interest();
                } else if (!pricedPartialPeriod) {
                    long days = ChronoUnit.DAYS.between(periodStart, installment.dueDate());
                    long elapsed = Math.clamp(ChronoUnit.DAYS.between(periodStart, asOf), 0, days);
                    interest = installment.interest().multiply(BigDecimal.valueOf(elapsed))
                            .divide(BigDecimal.valueOf(days), 2, RoundingMode.HALF_UP);
                    pricedPartialPeriod = true;
                }
                totalInterest = totalInterest.add(interest);
                totalCharges = totalCharges.add(installment.charges());
                portions.add(new Portion(installment.id(), interest, installment.charges(), future));
            }
            periodStart = installment.dueDate();
        }
        BigDecimal fee = principal.multiply(feeRate).movePointLeft(2).setScale(2, RoundingMode.HALF_UP);
        return new Price(principal, totalInterest, totalCharges, fee,
                Money.nonnegative(principal.add(totalInterest).add(totalCharges).add(fee)).value(), List.copyOf(portions));
    }

    public record Installment(UUID id, LocalDate dueDate, BigDecimal interest, BigDecimal charges, boolean unpaid) {}
    public record Portion(UUID installmentId, BigDecimal interest, BigDecimal charges, boolean future) {}
    public record Price(BigDecimal principal, BigDecimal interest, BigDecimal overdueCharges, BigDecimal fee, BigDecimal total,
                        List<Portion> portions) {}
}
