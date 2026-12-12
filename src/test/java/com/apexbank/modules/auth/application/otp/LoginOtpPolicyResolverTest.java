package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class LoginOtpPolicyResolverTest {
    private final OtpPolicyResolver customer = mock(OtpPolicyResolver.class);

    @Test
    void customerUsesCurrentBankConfiguration() {
        var policy = new OtpPolicy(6, Duration.ofMinutes(5), 3,
                Duration.ofMinutes(2), Duration.ofSeconds(30));
        when(customer.resolve()).thenReturn(policy);
        var resolver = new LoginOtpPolicyResolver(customer,
                new EmployeeLoginOtpProperties(false, null, null, null, null, null));
        assertThat(resolver.resolve(UserRole.CUSTOMER)).isSameAs(policy);
        verify(customer).resolve();
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"ADMIN", "MANAGER"})
    void missingEmployeePolicyFailsClosedWithoutReadingCustomerSettings(UserRole role) {
        var resolver = new LoginOtpPolicyResolver(customer,
                new EmployeeLoginOtpProperties(false, null, null, null, null, null));
        assertThatThrownBy(() -> resolver.resolve(role)).isInstanceOfSatisfying(ApexBankException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo("AUTHENTICATION_UNAVAILABLE"));
        verifyNoInteractions(customer);
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"ADMIN", "MANAGER"})
    void employeeUsesOnlyExplicitProtectedPolicy(UserRole role) {
        var properties = new EmployeeLoginOtpProperties(true, 8, Duration.ofMinutes(2), 2,
                Duration.ofSeconds(60), Duration.ofSeconds(60));
        var resolver = new LoginOtpPolicyResolver(customer, properties);
        assertThat(resolver.resolve(role)).isEqualTo(properties.policy());
        verifyNoInteractions(customer);
    }

    @Test
    void enabledEmployeeConfigurationMustBeCompleteAndValid() {
        assertThatThrownBy(() -> new EmployeeLoginOtpProperties(true, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EmployeeLoginOtpProperties(true, 3, Duration.ofMinutes(2), 2,
                Duration.ofSeconds(60), Duration.ofSeconds(60))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EmployeeLoginOtpProperties(true, 8, Duration.ofSeconds(40), 3,
                Duration.ofSeconds(60), Duration.ofSeconds(30))).isInstanceOf(IllegalArgumentException.class);
    }
}
