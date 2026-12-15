package com.apexbank.modules.configuration.domain;

import com.apexbank.shared.money.Money;
import java.math.BigDecimal;
import java.util.Objects;

public record DebitCardPolicy(Boolean savingsEligible, Boolean currentEligible, Integer expiryDays,
                              LimitRange domesticTransaction, LimitRange domesticMonthly,
                              LimitRange internationalTransaction, LimitRange internationalMonthly,
                              ActivationVerification activationVerification, Integer pinLength,
                              Integer maxPinAttempts, Integer pinBlockSeconds,
                              Boolean requireManagerApprovalForLimitIncrease, Integer limitRequestValidityHours,
                              BigDecimal internationalPurchaseFeeRate, Boolean requirePurchaseOtp) {

    public enum ActivationVerification { SESSION, EMAIL_OTP }

    public DebitCardPolicy {
        if (savingsEligible == null || currentEligible == null || expiryDays == null || expiryDays < 1
                || activationVerification == null || pinLength == null || pinLength < 4 || pinLength > 12
                || maxPinAttempts == null || maxPinAttempts < 1 || maxPinAttempts > 10
                || pinBlockSeconds == null || pinBlockSeconds < 1
                || (limitRequestValidityHours != null && limitRequestValidityHours < 1)) {
            throw new IllegalArgumentException("Invalid debit card policy");
        }
        validateDefaults(domesticTransaction, domesticMonthly);
        validateDefaults(internationalTransaction, internationalMonthly);
        requireManagerApprovalForLimitIncrease = requireManagerApprovalForLimitIncrease == null
                || requireManagerApprovalForLimitIncrease;
        internationalPurchaseFeeRate = internationalPurchaseFeeRate == null
                ? BigDecimal.ZERO : internationalPurchaseFeeRate.stripTrailingZeros();
        if (internationalPurchaseFeeRate.signum() < 0 || internationalPurchaseFeeRate.compareTo(BigDecimal.valueOf(100)) > 0
                || internationalPurchaseFeeRate.scale() > 4) {
            throw new IllegalArgumentException("Invalid international debit card purchase fee percentage");
        }
        requirePurchaseOtp = requirePurchaseOtp == null || requirePurchaseOtp;
    }

    private static void validateDefaults(LimitRange transaction, LimitRange monthly) {
        Objects.requireNonNull(transaction, "Transaction limits are required");
        Objects.requireNonNull(monthly, "Monthly limits are required");
        if (transaction.defaultAmount().compareTo(monthly.defaultAmount()) > 0
                || transaction.minimum().compareTo(monthly.maximum()) > 0) {
            throw new IllegalArgumentException("Debit card transaction limits must fit the monthly limits");
        }
    }

    public record LimitRange(BigDecimal minimum, BigDecimal defaultAmount, BigDecimal maximum) {
        public LimitRange {
            if (minimum == null || defaultAmount == null || maximum == null) {
                throw new IllegalArgumentException("Debit card limit ranges require a minimum, default and maximum");
            }
            minimum = Money.nonnegative(minimum).value();
            defaultAmount = Money.nonnegative(defaultAmount).value();
            maximum = Money.nonnegative(maximum).value();
            if (minimum.compareTo(defaultAmount) > 0 || defaultAmount.compareTo(maximum) > 0) {
                throw new IllegalArgumentException("Debit card limit defaults must be within their range");
            }
        }
    }
}
