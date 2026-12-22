package com.apexbank.modules.configuration.application;

import com.apexbank.modules.configuration.domain.BankConfiguration;
import com.apexbank.modules.configuration.infrastructure.persistence.BankConfigurationRepository;
import com.apexbank.shared.exception.ApexBankException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BankConfigurationServiceTest {
    private final BankConfigurationRepository repository = mock(BankConfigurationRepository.class);
    private final BankConfiguration settings = mock(BankConfiguration.class);
    private final BankConfigurationService service = new BankConfigurationService(repository);

    @ParameterizedTest
    @CsvSource({"-1,1", "24,1", "5,0", "5,31", ",1", "5,"})
    void invalidRequestCleanupPolicyIsUnavailable(Integer hour, Integer days) {
        var policy = mock(BankConfigurationRepository.RequestCleanupSettings.class);
        when(repository.findRequestCleanupSettings()).thenReturn(Optional.of(policy));
        when(policy.getHourIst()).thenReturn(hour);
        when(policy.getIntervalDays()).thenReturn(days);
        assertThat(service.findRequestCleanupPolicy()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.01", "100.1000", "99999999999999999.99"})
    void readsAnExactPositiveBranchFundingAmount(String value) {
        when(repository.findById(BankConfiguration.SINGLETON_ID)).thenReturn(Optional.of(settings));
        when(settings.getInitialBranchFunding()).thenReturn(new BigDecimal(value));
        assertThat(service.getInitialBranchFunding().value()).isEqualByComparingTo(value);
        assertThat(service.getInitialBranchFunding().value().scale()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-0.01", "1.001", "100000000000000000.00"})
    void rejectsInvalidBranchFunding(String value) {
        when(repository.findById(BankConfiguration.SINGLETON_ID)).thenReturn(Optional.of(settings));
        when(settings.getInitialBranchFunding()).thenReturn(new BigDecimal(value));
        assertPolicyUnavailable(service::getInitialBranchFunding, "BRANCH_FUNDING_POLICY_UNAVAILABLE");
    }

    @Test
    void readsBothAccountFundingAmountsFromTheSameConfiguration() {
        when(repository.findById(BankConfiguration.SINGLETON_ID)).thenReturn(Optional.of(settings));
        when(settings.getInitialSavingsAccountFunding()).thenReturn(new BigDecimal("99.7500"));
        when(settings.getInitialCurrentAccountFunding()).thenReturn(new BigDecimal("99999999999999999.99"));

        var funding = service.getAccountOpeningFunding();

        assertThat(funding.savings().orElseThrow().value()).isEqualTo(new BigDecimal("99.75"));
        assertThat(funding.current().orElseThrow().value()).isEqualTo(new BigDecimal("99999999999999999.99"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-0.01", "1.001", "100000000000000000.00"})
    void invalidFundingOnlyDisablesTheAffectedType(String value) {
        when(repository.findById(BankConfiguration.SINGLETON_ID)).thenReturn(Optional.of(settings));
        when(settings.getInitialSavingsAccountFunding()).thenReturn(new BigDecimal(value));
        when(settings.getInitialCurrentAccountFunding()).thenReturn(new BigDecimal("0.01"));

        var funding = service.getAccountOpeningFunding();

        assertThat(funding.savings()).isEmpty();
        assertThat(funding.current().orElseThrow().value()).isEqualTo(new BigDecimal("0.01"));
    }

    @Test
    void unsetAndMissingSettingsDisableTypesAndDatabaseFailureFailsClosed() {
        when(repository.findById(BankConfiguration.SINGLETON_ID)).thenReturn(Optional.of(settings));
        assertThat(service.getAccountOpeningFunding().savings()).isEmpty();
        assertThat(service.getAccountOpeningFunding().current()).isEmpty();

        when(repository.findById(BankConfiguration.SINGLETON_ID)).thenReturn(Optional.empty())
                .thenThrow(new DataAccessResourceFailureException("internal database details"));
        var missing = service.getAccountOpeningFunding();
        assertThat(missing.savings()).isEmpty();
        assertThat(missing.current()).isEmpty();
        assertPolicyUnavailable(service::getAccountOpeningFunding, "ACCOUNT_OPENING_FUNDING_POLICY_UNAVAILABLE");
    }

    @ParameterizedTest
    @ValueSource(ints = {15, 90})
    void readsInclusiveGracePeriodBounds(int days) {
        when(repository.findById(BankConfiguration.SINGLETON_ID)).thenReturn(Optional.of(settings));
        when(settings.getManagerDeactivationGraceDays()).thenReturn(days);
        assertThat(service.getManagerDeactivationGracePeriod()).isEqualTo(Duration.ofDays(days));
    }

    @ParameterizedTest
    @ValueSource(ints = {14, 91})
    void rejectsInvalidGracePeriods(int days) {
        when(repository.findById(BankConfiguration.SINGLETON_ID)).thenReturn(Optional.of(settings));
        when(settings.getManagerDeactivationGraceDays()).thenReturn(days);
        assertPolicyUnavailable(service::getManagerDeactivationGracePeriod, "MANAGER_DEACTIVATION_POLICY_UNAVAILABLE");
    }

    @Test
    void organizationPoliciesFailClosedForMissingRowUnsetPoliciesAndRepositoryFailure() {
        when(repository.findById(BankConfiguration.SINGLETON_ID))
                .thenReturn(Optional.empty(), Optional.empty(), Optional.of(settings), Optional.of(settings))
                .thenThrow(new DataAccessResourceFailureException("internal database details"));
        for (int i = 0; i < 3; i++) {
            assertPolicyUnavailable(service::getInitialBranchFunding, "BRANCH_FUNDING_POLICY_UNAVAILABLE");
            assertPolicyUnavailable(service::getManagerDeactivationGracePeriod, "MANAGER_DEACTIVATION_POLICY_UNAVAILABLE");
        }
    }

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
        assertPolicyUnavailable(new BankConfigurationService(repository)::getOtpSettings, "OTP_POLICY_UNAVAILABLE");
    }

    private static void assertPolicyUnavailable(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(ApexBankException.class, ex -> {
                    assertThat(ex.getErrorCode()).isEqualTo(code);
                    assertThat(ex.getStatus().value()).isEqualTo(503);
                    assertThat(ex.getMessage()).doesNotContain("internal database details");
                });
    }
}
