package com.apexbank.modules.configuration.domain;

import com.apexbank.shared.money.Money;
import java.math.BigDecimal;

/** Values for scalar-backed policies. Nullable fields also represent pre-setup history. */
public final class BankPolicyValues {
    private static final int MAX_INT = Integer.MAX_VALUE;

    private BankPolicyValues() {}

    public record AuthenticationCleanupPolicy(int hourIst, int intervalDays) {
        public static final int DEFAULT_HOUR_IST = 4;
        public static final int DEFAULT_INTERVAL_DAYS = 1;

        public AuthenticationCleanupPolicy {
            range(hourIst, 0, 23);
            range(intervalDays, 1, 30);
        }
    }

    public record RequestCleanupPolicy(int hourIst, int intervalDays) {
        public static final int DEFAULT_HOUR_IST = 5;
        public static final int DEFAULT_INTERVAL_DAYS = 1;

        public RequestCleanupPolicy {
            range(hourIst, 0, 23);
            range(intervalDays, 1, 30);
        }
    }

    public record CustomerOtpPolicy(int length, int validitySeconds, int maxAttempts, int consumptionSeconds, int resendCooldownSeconds) {
        public CustomerOtpPolicy {
            range(length, 4, 8);
            range(validitySeconds, 30, 900);
            range(maxAttempts, 1, 10);
            range(consumptionSeconds, 30, 600);
            range(resendCooldownSeconds, 1, validitySeconds - 1);
        }
    }

    public record OpeningFundingPolicy(BigDecimal savings, BigDecimal current) {
        public OpeningFundingPolicy {
            savings = positiveAmount(savings);
            current = positiveAmount(current);
        }

        public boolean complete() {
            return savings != null && current != null;
        }
    }

    public record AccountClosurePolicy(Integer requestValidityHours, int coolingDays) {
        public AccountClosurePolicy {
            range(requestValidityHours, 1, MAX_INT);
            range(coolingDays, 1, MAX_INT);
        }
    }

    public record ScheduledPaymentPolicy(Integer minimumLeadSeconds, Integer maximumLeadSeconds, BigDecimal maximumAmount,
                                         Integer maximumCount) {
        public ScheduledPaymentPolicy {
            range(minimumLeadSeconds, 1, MAX_INT);
            range(maximumLeadSeconds, 1, MAX_INT);
            ordered(minimumLeadSeconds, maximumLeadSeconds);
            maximumAmount = positiveAmount(maximumAmount);
            range(maximumCount, 1, MAX_INT);
        }

        public boolean complete() {
            return minimumLeadSeconds != null && maximumLeadSeconds != null && maximumAmount != null && maximumCount != null;
        }
    }

    public record Rail(BigDecimal maximum, BigDecimal fee) {
        public Rail {
            maximum = positiveAmount(maximum);
            if (fee == null) {
                throw new IllegalArgumentException("A transfer fee is required");
            }
            fee = Money.nonnegative(fee).value();
        }
    }

    public record TransferPolicy(BigDecimal minimum, BigDecimal maximum, BigDecimal dailyMaximum, Integer dailyCount,
                                 BigDecimal otpThreshold, Rail accountIfsc, Rail ownAccount, Rail upi) {
        public TransferPolicy {
            minimum = positiveAmount(minimum);
            maximum = positiveAmount(maximum);
            dailyMaximum = positiveAmount(dailyMaximum);
            range(dailyCount, 1, MAX_INT);
            if (otpThreshold != null) {
                otpThreshold = Money.nonnegative(otpThreshold).value();
            }
            if (accountIfsc == null || ownAccount == null || upi == null) {
                throw new IllegalArgumentException("Transfer rails are required");
            }
        }

        public void validateBounds() {
            ordered(minimum, maximum);
            ordered(minimum, dailyMaximum);
            ordered(minimum, accountIfsc.maximum());
            ordered(minimum, ownAccount.maximum());
            ordered(minimum, upi.maximum());
        }

        public boolean complete() {
            return minimum != null && maximum != null && dailyMaximum != null && otpThreshold != null;
        }
    }

    static void range(Integer value, int min, int max) {
        if (value != null && (value < min || value > max)) {
            throw new IllegalArgumentException("Policy value is outside its permitted range");
        }
    }

    private static <T extends Comparable<T>> void ordered(T first, T second) {
        if (first != null && second != null && first.compareTo(second) > 0) {
            throw new IllegalArgumentException("Policy bounds are out of order");
        }
    }

    private static BigDecimal positiveAmount(BigDecimal value) {
        return value == null ? null : Money.positive(value).value();
    }
}
