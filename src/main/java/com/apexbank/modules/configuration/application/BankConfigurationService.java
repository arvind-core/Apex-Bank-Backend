package com.apexbank.modules.configuration.application;

import com.apexbank.modules.configuration.domain.BankConfiguration;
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
