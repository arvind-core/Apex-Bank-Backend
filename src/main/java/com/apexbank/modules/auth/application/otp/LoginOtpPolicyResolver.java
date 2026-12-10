package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.shared.exception.ApexBankException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "apexbank.auth.otp", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(EmployeeLoginOtpProperties.class)
class LoginOtpPolicyResolver {
    private final OtpPolicyResolver customerPolicy;
    private final EmployeeLoginOtpProperties employeePolicy;

    LoginOtpPolicyResolver(OtpPolicyResolver customerPolicy, EmployeeLoginOtpProperties employeePolicy) {
        this.customerPolicy = customerPolicy;
        this.employeePolicy = employeePolicy;
    }

    OtpPolicy resolve(UserRole role) {
        if (role == UserRole.CUSTOMER) {
            return customerPolicy.resolve();
        }
        if ((role == UserRole.MANAGER || role == UserRole.ADMIN) && employeePolicy.enabled()) {
            return employeePolicy.policy();
        }
        throw new ApexBankException("AUTHENTICATION_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Authentication is temporarily unavailable.");
    }
}
