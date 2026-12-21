package com.apexbank.modules.configuration.application;

import com.apexbank.modules.configuration.domain.BankConfiguration;
import com.apexbank.modules.configuration.domain.BankPolicyValues.AuthenticationCleanupPolicy;
import com.apexbank.modules.configuration.domain.BankPolicyValues.RequestCleanupPolicy;
import com.apexbank.modules.configuration.domain.CreditCardPolicy;
import com.apexbank.modules.configuration.domain.DebitCardPolicy;
import com.apexbank.modules.configuration.infrastructure.persistence.BankConfigurationRepository;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.exception.ApexBankException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

@Service
public class BankConfigurationService {

    private final BankConfigurationRepository repository;

    public BankConfigurationService(
            BankConfigurationRepository repository
    ) {
        this.repository = repository;
    }

    public OtpSettings getOtpSettings() {
        BankConfiguration configuration = readConfiguration(BankConfigurationService::policyUnavailable);
        return new OtpSettings(
                configuration.getOtpLength(),
                Duration.ofSeconds(
                        configuration.getOtpValiditySeconds()),
                configuration.getOtpMaxAttempts(),
                Duration.ofSeconds(
                        configuration.getOtpConsumptionSeconds()),
                Duration.ofSeconds(
                        configuration.getOtpResendCooldownSeconds())
        );
    }

    public int getInitialTrustScore() {
        BankConfiguration configuration = readConfiguration(BankConfigurationService::trustScorePolicyUnavailable);
        Integer initialScore = configuration.getInitialTrustScore();

        if (initialScore == null
                || initialScore < 1
                || initialScore > 100) {
            throw trustScorePolicyUnavailable();
        }

        return initialScore;
    }

    public Money getInitialBranchFunding() {
        var amount = readConfiguration(BankConfigurationService::branchFundingPolicyUnavailable)
                .getInitialBranchFunding();
        if (amount == null) {
            throw branchFundingPolicyUnavailable();
        }
        try {
            return Money.positive(amount);
        } catch (IllegalArgumentException exception) {
            throw branchFundingPolicyUnavailable();
        }
    }

    public AccountOpeningFunding getAccountOpeningFunding() {
        var configuration = findConfiguration(BankConfigurationService::accountOpeningFundingUnavailable);
        return new AccountOpeningFunding(
                configuration.flatMap(settings -> positiveMoney(settings.getInitialSavingsAccountFunding())),
                configuration.flatMap(settings -> positiveMoney(settings.getInitialCurrentAccountFunding())));
    }

    private static Optional<Money> positiveMoney(BigDecimal amount) {
        if (amount == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(Money.positive(amount));
        } catch (IllegalArgumentException exception) {
            return Optional.empty();
        }
    }

    public Duration getManagerDeactivationGracePeriod() {
        Integer days = readConfiguration(BankConfigurationService::managerDeactivationPolicyUnavailable)
                .getManagerDeactivationGraceDays();
        if (days == null || days < 15 || days > 90) {
            throw managerDeactivationPolicyUnavailable();
        }
        return Duration.ofDays(days);
    }

    public Duration getAccountClosureRequestValidity() {
        Integer hours = readConfiguration(BankConfigurationService::closurePolicyUnavailable)
                .getAccountClosureRequestValidityHours();
        if (hours == null || hours < 1) {
            throw closurePolicyUnavailable();
        }
        return Duration.ofHours(hours);
    }

    public Duration getAccountClosureCoolingPeriod() {
        return Duration.ofDays(readConfiguration(BankConfigurationService::closurePolicyUnavailable)
                .getAccountClosureCoolingDays());
    }

    private static ApexBankException closurePolicyUnavailable() {
        return new ApexBankException("ACCOUNT_CLOSURE_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Account closure policy is temporarily unavailable.");
    }

    public TransferPolicies getTransferPolicies() {
        var row = readConfiguration(BankConfigurationService::transferPolicyUnavailable);
        try {
            Money minimum = Money.positive(row.getTransferMinimum());
            Money maximum = Money.positive(row.getTransferMaximum());
            Money daily = Money.positive(row.getTransferDailyMaximum());
            if (minimum.value().compareTo(maximum.value()) > 0 || minimum.value().compareTo(daily.value()) > 0
                    || row.getTransferDailyCount() != null && row.getTransferDailyCount() < 1) {
                throw transferPolicyUnavailable();
            }
            return new TransferPolicies(minimum, maximum, daily, row.getTransferDailyCount(),
                    Money.nonnegative(row.getTransferOtpThreshold()),
                    rail(row.getAccountIfscMaximum(), maximum, row.getAccountIfscFee()),
                    rail(row.getOwnAccountMaximum(), maximum, row.getOwnAccountFee()),
                    rail(row.getUpiMaximum(), maximum, row.getUpiFee()));
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw transferPolicyUnavailable();
        }
    }

    private static RailPolicy rail(BigDecimal railMaximum, Money fallback, BigDecimal fee) {
        return new RailPolicy(railMaximum == null ? fallback : Money.positive(railMaximum), Money.nonnegative(fee));
    }

    private static ApexBankException transferPolicyUnavailable() {
        return new ApexBankException("TRANSFER_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "The transfer policy is temporarily unavailable.");
    }

    public record RailPolicy(Money maximum, Money fee) {}

    public record TransferPolicies(Money minimum, Money maximum, Money dailyMaximum, Integer dailyCount,
                                   Money otpThreshold, RailPolicy accountIfsc, RailPolicy ownAccount, RailPolicy upi) {}

    public int getMaxCustomUpisPerAccount() {
        return readConfiguration(() -> new ApexBankException("UPI_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "The UPI policy is temporarily unavailable.")).getMaxCustomUpisPerAccount();
    }

    public int getMaxBeneficiaries() {
        Integer max = readConfiguration(BankConfigurationService::beneficiaryPolicyUnavailable).getMaxBeneficiaries();
        if (max == null || max < 1) {
            throw beneficiaryPolicyUnavailable();
        }
        return max;
    }

    private static ApexBankException beneficiaryPolicyUnavailable() {
        return new ApexBankException("BENEFICIARY_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "The beneficiary policy is temporarily unavailable.");
    }

    public Duration getMoneyRequestValidity() {
        Integer hours = readConfiguration(BankConfigurationService::moneyRequestPolicyUnavailable)
                .getMoneyRequestValidityHours();
        if (hours == null || hours <= 0) {
            throw moneyRequestPolicyUnavailable();
        }
        return Duration.ofHours(hours);
    }

    private static ApexBankException moneyRequestPolicyUnavailable() {
        return new ApexBankException("MONEY_REQUEST_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Money request creation is temporarily unavailable.");
    }

    public DebitCardPolicy getDebitCardPolicy() {
        var row = readConfiguration(BankConfigurationService::debitCardPolicyUnavailable);
        return Optional.ofNullable(row.getDebitCardPolicy()).orElseThrow(BankConfigurationService::debitCardPolicyUnavailable);
    }

    private static ApexBankException debitCardPolicyUnavailable() {
        return new ApexBankException("DEBIT_CARD_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "The debit card policy is temporarily unavailable.");
    }

    public CreditCardPolicy getCreditCardPolicy() {
        var row = readConfiguration(BankConfigurationService::creditCardPolicyUnavailable);
        return Optional.ofNullable(row.getCreditCardPolicy()).orElseThrow(BankConfigurationService::creditCardPolicyUnavailable);
    }

    private static ApexBankException creditCardPolicyUnavailable() {
        return new ApexBankException("CREDIT_CARD_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "The credit card policy is temporarily unavailable.");
    }

    public ScheduledPaymentPolicies getScheduledPaymentPolicies() {
        var row = readConfiguration(
                BankConfigurationService::scheduledPaymentPolicyUnavailable
        );

        Integer minimumLead = row.getScheduledPaymentMinLeadSeconds();
        Integer maximumLead = row.getScheduledPaymentMaxLeadSeconds();
        Integer maximumCount = row.getScheduledPaymentMaxCount();

        if (minimumLead == null
                || maximumLead == null
                || maximumCount == null
                || minimumLead <= 0
                || maximumLead < minimumLead
                || maximumCount <= 0) {
            throw scheduledPaymentPolicyUnavailable();
        }

        try {
            return new ScheduledPaymentPolicies(
                    Duration.ofSeconds(minimumLead),
                    Duration.ofSeconds(maximumLead),
                    Money.positive(row.getScheduledPaymentMaxAmount()),
                    maximumCount
            );
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw scheduledPaymentPolicyUnavailable();
        }
    }

    private static ApexBankException scheduledPaymentPolicyUnavailable() {
        return new ApexBankException(
                "SCHEDULED_PAYMENT_POLICY_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE,
                "Scheduled payment creation is temporarily unavailable."
        );
    }

    public record ScheduledPaymentPolicies(
            Duration minimumLead,
            Duration maximumLead,
            Money maximumAmount,
            int maximumCount
    ) {
    }

    public StatementPolicy getStatementPolicy() {
        var row = readConfiguration(() -> new ApexBankException("STATEMENT_SERVICE_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE, "Statement policy is temporarily unavailable."));
        return new StatementPolicy(row.getStatementGenerationHourIst(), row.getStatementRequestRetentionDays(),
                row.getConfigurationVersion());
    }

    public record StatementPolicy(int generationHourIst, int retentionDays, long version) {}

    public Optional<AuthenticationCleanupPolicy> findAuthenticationCleanupPolicy() {
        return repository.findAuthenticationCleanupSettings().flatMap(settings -> {
            Integer hour = settings.getHourIst();
            Integer days = settings.getIntervalDays();
            if (hour == null || days == null) {
                return Optional.empty();
            }
            try {
                return Optional.of(new AuthenticationCleanupPolicy(hour, days));
            } catch (IllegalArgumentException invalid) {
                return Optional.empty();
            }
        });
    }

    public Optional<RequestCleanupPolicy> findRequestCleanupPolicy() {
        return repository.findRequestCleanupSettings().flatMap(settings -> {
            Integer hour = settings.getHourIst();
            Integer days = settings.getIntervalDays();
            if (hour == null || days == null) {
                return Optional.empty();
            }
            try {
                return Optional.of(new RequestCleanupPolicy(hour, days));
            } catch (IllegalArgumentException invalid) {
                return Optional.empty();
            }
        });
    }

    private BankConfiguration readConfiguration(Supplier<ApexBankException> unavailable) {
        return findConfiguration(unavailable).orElseThrow(unavailable);
    }

    private Optional<BankConfiguration> findConfiguration(Supplier<ApexBankException> unavailable) {
        try {
            return repository.findById(BankConfiguration.SINGLETON_ID);
        } catch (DataAccessException | TransactionException exception) {
            throw unavailable.get();
        }
    }

    private static ApexBankException accountOpeningFundingUnavailable() {
        return new ApexBankException("ACCOUNT_OPENING_FUNDING_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Initial account funding policy is temporarily unavailable.");
    }

    private static ApexBankException branchFundingPolicyUnavailable() {
        return new ApexBankException("BRANCH_FUNDING_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Initial branch funding is temporarily unavailable.");
    }

    private static ApexBankException managerDeactivationPolicyUnavailable() {
        return new ApexBankException("MANAGER_DEACTIVATION_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Manager deactivation policy is temporarily unavailable.");
    }

    private static ApexBankException trustScorePolicyUnavailable() {
        return new ApexBankException(
                "TRUST_SCORE_POLICY_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE,
                "Trust Score initialization is temporarily unavailable."
        );
    }

    private static ApexBankException policyUnavailable() {
        return new ApexBankException(
                "OTP_POLICY_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE,
                "OTP functionality is temporarily unavailable."
        );
    }

    public record AccountOpeningFunding(Optional<Money> savings, Optional<Money> current) {
    }

    public record OtpSettings(
            int length,
            Duration validityDuration,
            int maxAttempts,
            Duration consumptionDuration,
            Duration resendCooldown
    ) {
    }
}
