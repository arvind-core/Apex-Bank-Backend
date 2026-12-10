package com.apexbank.modules.configuration.application;

import com.apexbank.modules.configuration.domain.BankConfiguration;
import com.apexbank.modules.configuration.infrastructure.persistence.BankConfigurationRepository;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.CannotCreateTransactionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InitialTrustScoreConfigurationTest {

    private BankConfigurationRepository repository;

    private BankConfigurationService service;

    @BeforeEach
    void setUp() {

        repository = mock(BankConfigurationRepository.class);

        service = new BankConfigurationService(repository);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 37, 100})
    void resolvesConfiguredInitialScore(int initialScore) {

        BankConfiguration configuration =
                mock(BankConfiguration.class);

        when(configuration.getInitialTrustScore())
                .thenReturn(initialScore);

        when(repository.findById(
                BankConfiguration.SINGLETON_ID
        )).thenReturn(Optional.of(configuration));

        assertThat(service.getInitialTrustScore())
                .isEqualTo(initialScore);
    }

    @Test
    void rejectsMissingSingletonConfiguration() {

        when(repository.findById(
                BankConfiguration.SINGLETON_ID
        )).thenReturn(Optional.empty());

        assertUnavailable();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {
            Integer.MIN_VALUE,
            -1,
            0,
            101,
            Integer.MAX_VALUE
    })
    void rejectsMissingOrInvalidInitialScore(
            Integer initialScore
    ) {

        BankConfiguration configuration =
                mock(BankConfiguration.class);

        when(configuration.getInitialTrustScore())
                .thenReturn(initialScore);

        when(repository.findById(
                BankConfiguration.SINGLETON_ID
        )).thenReturn(Optional.of(configuration));

        assertUnavailable();
    }

    @Test
    void databaseAccessFailureFailsClosed() {

        when(repository.findById(
                BankConfiguration.SINGLETON_ID
        )).thenThrow(
                new DataAccessResourceFailureException(
                        "internal database details"
                )
        );

        assertUnavailable();
    }

    @Test
    void transactionCreationFailureFailsClosed() {

        when(repository.findById(
                BankConfiguration.SINGLETON_ID
        )).thenThrow(
                new CannotCreateTransactionException(
                        "internal database details"
                )
        );

        assertUnavailable();
    }

    @Test
    void otpResolutionDoesNotRequireInitialTrustScore() {

        BankConfiguration configuration =
                mock(BankConfiguration.class);

        when(configuration.getInitialTrustScore())
                .thenReturn(null);

        when(configuration.getOtpLength())
                .thenReturn(6);

        when(configuration.getOtpValiditySeconds())
                .thenReturn(300);

        when(configuration.getOtpMaxAttempts())
                .thenReturn(5);

        when(configuration.getOtpConsumptionSeconds())
                .thenReturn(120);

        when(configuration.getOtpResendCooldownSeconds())
                .thenReturn(30);

        when(repository.findById(
                BankConfiguration.SINGLETON_ID
        )).thenReturn(Optional.of(configuration));

        BankConfigurationService.OtpSettings settings =
                service.getOtpSettings();

        assertThat(settings.length()).isEqualTo(6);

        assertThat(settings.validityDuration())
                .isEqualTo(Duration.ofSeconds(300));

        assertThat(settings.maxAttempts()).isEqualTo(5);

        assertThat(settings.consumptionDuration())
                .isEqualTo(Duration.ofSeconds(120));

        assertThat(settings.resendCooldown())
                .isEqualTo(Duration.ofSeconds(30));

        assertUnavailable();
    }

    private void assertUnavailable() {

        assertThatThrownBy(service::getInitialTrustScore)
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {

                            assertThat(exception.getErrorCode())
                                    .isEqualTo(
                                            "TRUST_SCORE_POLICY_UNAVAILABLE"
                                    );

                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            HttpStatus.SERVICE_UNAVAILABLE
                                    );

                            assertThat(exception.getMessage())
                                    .doesNotContain(
                                            "internal database details"
                                    );
                        }
                );
    }
}