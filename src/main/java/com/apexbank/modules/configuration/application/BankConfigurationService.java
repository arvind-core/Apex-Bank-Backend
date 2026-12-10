package com.apexbank.modules.configuration.application;

import com.apexbank.modules.configuration.domain.BankConfiguration;
import com.apexbank.modules.configuration.infrastructure.persistence.BankConfigurationRepository;
import com.apexbank.shared.exception.ApexBankException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.time.Duration;

@Service
public class BankConfigurationService {

    private final BankConfigurationRepository repository;

    public BankConfigurationService(
            BankConfigurationRepository repository
    ) {
        this.repository = repository;
    }

    public OtpSettings getOtpSettings() {

        BankConfiguration configuration;

        try {
            configuration = repository
                    .findById(BankConfiguration.SINGLETON_ID)
                    .orElseThrow(
                            BankConfigurationService::policyUnavailable
                    );
        } catch (DataAccessException | TransactionException exception) {
            throw policyUnavailable();
        }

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

        BankConfiguration configuration;

        try {
            configuration = repository
                    .findById(BankConfiguration.SINGLETON_ID)
                    .orElseThrow(
                            BankConfigurationService::trustScorePolicyUnavailable
                    );
        } catch (DataAccessException | TransactionException exception) {
            throw trustScorePolicyUnavailable();
        }

        Integer initialScore = configuration.getInitialTrustScore();

        if (initialScore == null
                || initialScore < 1
                || initialScore > 100) {
            throw trustScorePolicyUnavailable();
        }

        return initialScore;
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

    public record OtpSettings(
            int length,
            Duration validityDuration,
            int maxAttempts,
            Duration consumptionDuration,
            Duration resendCooldown
    ) {
    }
}
