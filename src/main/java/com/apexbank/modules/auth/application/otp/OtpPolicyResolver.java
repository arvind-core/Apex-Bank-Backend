package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.application.BankConfigurationService.OtpSettings;
import com.apexbank.shared.exception.ApexBankException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
@ConditionalOnProperty(
        prefix = "apexbank.auth.otp",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false
)
class OtpPolicyResolver {

    private final BankConfigurationService configurationService;

    OtpPolicyResolver(
            BankConfigurationService configurationService
    ) {
        this.configurationService = configurationService;
    }

    public OtpPolicy resolve() {

        OtpSettings settings =
                configurationService.getOtpSettings();

        try {
            return new OtpPolicy(
                    settings.length(),
                    settings.validityDuration(),
                    settings.maxAttempts(),
                    settings.consumptionDuration(),
                    settings.resendCooldown()
            );
        } catch (IllegalArgumentException exception) {
            throw new ApexBankException(
                    "OTP_POLICY_UNAVAILABLE",
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "OTP functionality is temporarily unavailable."
            );
        }
    }
}
