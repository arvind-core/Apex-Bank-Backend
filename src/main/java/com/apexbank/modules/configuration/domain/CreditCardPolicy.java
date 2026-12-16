package com.apexbank.modules.configuration.domain;

import com.apexbank.shared.money.Money;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

public record CreditCardPolicy(
        Integer minimumAge, Integer maximumAge, Integer minimumTrustScore, Integer maximumCards,
        Integer applicationValidityHours, Integer expiryDays, CreditLimit creditLimit,
        Security security, Integer limitRequestValidityHours, Boolean requireManagerApprovalForLimitIncrease,
        BigDecimal internationalPurchaseFeeRate, Billing billing, Rewards rewards
) {
    public CreditCardPolicy {
        if (minimumAge == null || minimumAge < 0 || maximumAge == null || maximumAge < minimumAge
                || minimumTrustScore == null || minimumTrustScore < 1 || minimumTrustScore > 100
                || !positive(maximumCards) || !positive(applicationValidityHours) || !positive(expiryDays)
                || !positive(limitRequestValidityHours) || requireManagerApprovalForLimitIncrease == null
                || creditLimit == null || security == null || billing == null) {
            throw new IllegalArgumentException("Incomplete or invalid credit card policy");
        }
        internationalPurchaseFeeRate = percentage(internationalPurchaseFeeRate, BigDecimal.ZERO);
        if (rewards != null) {
            rewards.validateAt(creditLimit.maximum());
        }
    }

    public record CreditLimit(BigDecimal minimum, BigDecimal initial, BigDecimal maximum) {
        public CreditLimit {
            minimum = positiveAmount(minimum);
            initial = positiveAmount(initial);
            maximum = positiveAmount(maximum);
            if (minimum.compareTo(initial) > 0 || initial.compareTo(maximum) > 0) {
                throw new IllegalArgumentException("Initial credit limit must be within the configured range");
            }
        }
    }

    public enum ActivationVerification { SESSION, EMAIL_OTP }

    public record Security(ActivationVerification activationVerification, Integer pinLength, Integer maxPinAttempts,
                           Integer pinBlockSeconds, Boolean requirePurchaseOtp, Boolean requirePaymentOtp) {
        public Security(ActivationVerification activationVerification, Integer pinLength, Integer maxPinAttempts,
                        Integer pinBlockSeconds, Boolean requirePurchaseOtp) {
            this(activationVerification, pinLength, maxPinAttempts, pinBlockSeconds, requirePurchaseOtp, false);
        }

        public Security {
            if (activationVerification == null || pinLength == null || pinLength < 4 || pinLength > 12
                    || !positive(maxPinAttempts) || maxPinAttempts > 10 || !positive(pinBlockSeconds)
                    || requirePurchaseOtp == null) {
                throw new IllegalArgumentException("Incomplete or invalid credit card security policy");
            }
            requirePaymentOtp = Boolean.TRUE.equals(requirePaymentOtp);
        }
    }

    public record Billing(Integer statementDay, Integer dueDateOffsetDays, BigDecimal minimumDuePercentage,
                          BigDecimal monthlyInterestRate, BigDecimal lateFee) {
        public Billing {
            if (!positive(statementDay) || statementDay > 31 || !positive(dueDateOffsetDays)) {
                throw new IllegalArgumentException("A valid statement day and due date offset are required");
            }
            minimumDuePercentage = percentage(minimumDuePercentage, BigDecimal.valueOf(5));
            monthlyInterestRate = percentage(monthlyInterestRate, BigDecimal.valueOf(3));
            lateFee = Money.nonnegative(lateFee == null ? BigDecimal.valueOf(500) : lateFee).value();
        }
    }

    public record Rewards(Integer expiryDays, BigDecimal inrPerPoint, Map<String, BigDecimal> pointsPerRupee) {
        public Rewards {
            if (!positive(expiryDays) || pointsPerRupee == null || pointsPerRupee.isEmpty()) {
                throw new IllegalArgumentException("Reward expiry and category rates are required");
            }
            inrPerPoint = positiveAmount(inrPerPoint == null ? new BigDecimal("0.25") : inrPerPoint);
            pointsPerRupee.forEach((category, rate) -> {
                if (category == null || !category.matches("[A-Z][A-Z0-9_]{0,39}") || rate == null
                        || rate.stripTrailingZeros().scale() > 4) {
                    throw new IllegalArgumentException("Invalid merchant reward category or rate");
                }
                Money.nonnegative(rate.scaleByPowerOfTen(2));
            });
            pointsPerRupee = Map.copyOf(pointsPerRupee);
        }

        private void validateAt(BigDecimal purchaseAmount) {
            for (var rate : pointsPerRupee.values()) {
                try {
                    valueOf(pointsFor(purchaseAmount, rate));
                } catch (ArithmeticException | IllegalArgumentException overflow) {
                    throw new IllegalArgumentException("Reward rate and conversion exceed supported precision at the configured credit limit", overflow);
                }
            }
        }

        public static long pointsFor(BigDecimal amount, BigDecimal rate) {
            return amount.multiply(rate).setScale(0, RoundingMode.DOWN).longValueExact();
        }

        public Money valueOf(long points) {
            return Money.nonnegative(inrPerPoint.multiply(BigDecimal.valueOf(points)));
        }
    }

    private static boolean positive(Integer value) {
        return value != null && value > 0;
    }

    private static BigDecimal positiveAmount(BigDecimal amount) {
        if (amount == null) {
            throw new IllegalArgumentException("A positive INR amount is required");
        }
        return Money.positive(amount).value();
    }

    private static BigDecimal percentage(BigDecimal value, BigDecimal initialValue) {
        BigDecimal rate = value == null ? initialValue : value.stripTrailingZeros();
        if (rate.signum() < 0 || rate.compareTo(BigDecimal.valueOf(100)) > 0 || rate.scale() > 4) {
            throw new IllegalArgumentException("Percentage must be between 0 and 100 with up to four decimal places");
        }
        return rate;
    }
}
