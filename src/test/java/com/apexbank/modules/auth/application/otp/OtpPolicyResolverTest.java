package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.application.BankConfigurationService.OtpSettings;
import com.apexbank.shared.exception.ApexBankException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OtpPolicyResolverTest {

    private final BankConfigurationService configurationService =
            mock(BankConfigurationService.class);

    private final OtpPolicyResolver resolver =
            new OtpPolicyResolver(configurationService);

    @Test
    void resolvesValidConfiguration() {

        when(configurationService.getOtpSettings())
                .thenReturn(validSettings(5));

        OtpPolicy policy = resolver.resolve();

        assertThat(policy.length()).isEqualTo(6);
        assertThat(policy.validityDuration())
                .isEqualTo(Duration.ofMinutes(5));
        assertThat(policy.maxAttempts()).isEqualTo(5);
        assertThat(policy.consumptionDuration())
                .isEqualTo(Duration.ofMinutes(2));
        assertThat(policy.resendCooldown())
                .isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void readsCurrentConfigurationOnEveryResolution() {

        when(configurationService.getOtpSettings())
                .thenReturn(validSettings(5), validSettings(3));

        assertThat(resolver.resolve().maxAttempts())
                .isEqualTo(5);

        assertThat(resolver.resolve().maxAttempts())
                .isEqualTo(3);
    }

    @Test
    void rejectsInvalidConfiguration() {

        when(configurationService.getOtpSettings())
                .thenReturn(validSettings(0));

        assertThatThrownBy(resolver::resolve)
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo("OTP_POLICY_UNAVAILABLE");
                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            HttpStatus.SERVICE_UNAVAILABLE);
                        }
                );
    }

    @Test
    void propagatesUnavailableConfiguration() {

        ApexBankException unavailable =
                new ApexBankException(
                        "OTP_POLICY_UNAVAILABLE",
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "OTP functionality is temporarily unavailable."
                );

        when(configurationService.getOtpSettings())
                .thenThrow(unavailable);

        assertThatThrownBy(resolver::resolve)
                .isSameAs(unavailable);
    }

    private OtpSettings validSettings(int maxAttempts) {
        return new OtpSettings(
                6,
                Duration.ofMinutes(5),
                maxAttempts,
                Duration.ofMinutes(2),
                Duration.ofSeconds(30)
        );
    }
}
