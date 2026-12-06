package com.apexbank.modules.configuration.application;

import com.apexbank.modules.configuration.domain.BankConfiguration;
import com.apexbank.modules.configuration.infrastructure.persistence.BankConfigurationRepository;
import com.apexbank.shared.exception.ApexBankException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BankConfigurationServiceTest {
    @Test
    void databaseAccessFailureFailsClosed() {
        assertUnavailable(new DataAccessResourceFailureException("internal database details"));
    }

    @Test
    void transactionCreationFailureFailsClosed() {
        assertUnavailable(new CannotCreateTransactionException("internal database details"));
    }

    private static void assertUnavailable(RuntimeException failure) {
        var repository = mock(BankConfigurationRepository.class);
        when(repository.findById(BankConfiguration.SINGLETON_ID)).thenThrow(failure);
        assertThatThrownBy(new BankConfigurationService(repository)::getOtpSettings)
                .isInstanceOfSatisfying(ApexBankException.class, ex -> {
                    assertThat(ex.getErrorCode()).isEqualTo("OTP_POLICY_UNAVAILABLE");
                    assertThat(ex.getStatus().value()).isEqualTo(503);
                    assertThat(ex.getMessage()).doesNotContain("internal database details");
                });
    }
}
