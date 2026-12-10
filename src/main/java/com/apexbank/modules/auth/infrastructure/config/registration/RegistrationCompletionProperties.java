package com.apexbank.modules.auth.infrastructure.config.registration;

import com.apexbank.shared.exception.ApexBankException;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.http.HttpStatus;

@ConfigurationProperties(
        prefix = "apexbank.auth.registration"
)
public record RegistrationCompletionProperties(
        Boolean initialMarketingEmailEnabled,
        Boolean initialNonCriticalTelegramEnabled,
        Duration idempotencyRetention
) {

    private static final Duration MINIMUM_RETENTION =
            Duration.of(1, ChronoUnit.MICROS);

    public InitialPreferences requireInitialPreferences() {

        if (initialMarketingEmailEnabled == null
                || initialNonCriticalTelegramEnabled == null) {

            throw unavailable();
        }

        return new InitialPreferences(
                initialMarketingEmailEnabled,
                initialNonCriticalTelegramEnabled
        );
    }

    public Optional<Duration> usableIdempotencyRetention() {

        if (idempotencyRetention == null
                || idempotencyRetention.compareTo(
                MINIMUM_RETENTION
        ) < 0) {

            return Optional.empty();
        }

        return Optional.of(idempotencyRetention);
    }

    public static ApexBankException unavailable() {

        return new ApexBankException(
                "REGISTRATION_CONFIGURATION_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE,
                "Registration is temporarily unavailable."
        );
    }

    public record InitialPreferences(
            boolean marketingEmailEnabled,
            boolean nonCriticalTelegramEnabled
    ) {
    }
}