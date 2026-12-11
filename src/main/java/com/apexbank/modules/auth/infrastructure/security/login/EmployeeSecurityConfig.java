package com.apexbank.modules.auth.infrastructure.security.login;

import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.EmployeeRules;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Scope;
import com.apexbank.modules.auth.infrastructure.security.invitation.EmployeeInvitationSecrets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.employee-security.enabled", havingValue = "true")
@EnableConfigurationProperties(EmployeeSecurityProperties.class)
class EmployeeSecurityConfig {

    EmployeeSecurityConfig(Environment environment, EmployeeSecurityProperties properties) {
        if (!properties.enabled()
                || !environment.acceptsProfiles(Profiles.of("local & !prod", "test & !prod"))
                || !Boolean.TRUE.equals(environment.getProperty("apexbank.auth.login.enabled", Boolean.class))
                || !Boolean.TRUE.equals(environment.getProperty("apexbank.auth.otp.enabled", Boolean.class))
                || !Boolean.TRUE.equals(environment.getProperty("apexbank.auth.login.employee-otp.enabled", Boolean.class))) {
            throw new IllegalStateException("Employee security requires local/test login and protected OTP configuration");
        }

        boolean reusedKey = Stream.of("login.rate-limit.hmac-key", "otp.hmac-key", "otp.rate-limit.hmac-key",
                        "jwt.access-signing-key", "jwt.refresh-signing-key", "session.rate-limit.hmac-key")
                .map(name -> environment.getProperty("apexbank.auth." + name))
                .anyMatch(properties.invitationHmacKey()::equals);
        if (reusedKey) {
            throw new IllegalArgumentException("Employee invitation HMAC key must be dedicated");
        }
    }

    @Bean
    EmployeeRules employeeOtpRules(EmployeeSecurityProperties policy) {
        return new EmployeeRules(Map.of(
                Scope.ISSUE_IP, policy.otpIssue().ip(),
                Scope.ISSUE_IDENTITY, policy.otpIssue().identity(),
                Scope.VERIFY_IP, policy.otpVerify().ip(),
                Scope.VERIFY_IDENTITY, policy.otpVerify().identity(),
                Scope.VERIFY_CHALLENGE, policy.otpVerify().reference(),
                Scope.RESEND_IP, policy.otpResend().ip(),
                Scope.RESEND_IDENTITY, policy.otpResend().identity(),
                Scope.RESEND_CHALLENGE, policy.otpResend().reference(),
                Scope.PROTECTED_SUBMISSION_IP, policy.protectedSubmission().ip(),
                Scope.PROTECTED_SUBMISSION_IDENTITY, policy.protectedSubmission().identity()));
    }

    @Bean
    EmployeeInvitationSecrets employeeInvitationSecrets(EmployeeSecurityProperties policy) {
        byte[] key = Base64.getDecoder().decode(policy.invitationHmacKey());
        try {
            return new EmployeeInvitationSecrets(key, policy.invitationValidity(), new SecureRandom());
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }
}
