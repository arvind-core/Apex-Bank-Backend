package com.apexbank.modules.auth.infrastructure.security.login;

import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.EmployeeRules;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Scope;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimitProperties.Rule;
import com.apexbank.modules.auth.infrastructure.security.invitation.EmployeeInvitationSecrets;
import com.apexbank.shared.security.AuthHttpActivation;
import java.security.SecureRandom;
import java.time.Duration;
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
        if (AuthHttpActivation.employeeRecovery(environment) || AuthHttpActivation.managerReactivation(environment)) {
            requireRecoveryCeiling(properties.otpIssue().ip(), 10, 5);
            requireRecoveryCeiling(properties.otpIssue().identity(), 3, 15);
            requireRecoveryCeiling(properties.otpVerify().ip(), 20, 5);
            requireRecoveryCeiling(properties.otpVerify().identity(), 6, 15);
            requireRecoveryCeiling(properties.otpVerify().reference(), 3, 3);
            requireRecoveryCeiling(properties.otpResend().ip(), 5, 5);
            requireRecoveryCeiling(properties.otpResend().identity(), 3, 15);
            requireRecoveryCeiling(properties.otpResend().reference(), 3, 3);
            requireRecoveryCeiling(properties.protectedSubmission().ip(), 10, 5);
            requireRecoveryCeiling(properties.protectedSubmission().identity(), 5, 15);
        }
        if (AuthHttpActivation.managerReactivation(environment)) {
            var login = properties.login();
            requireCurrentPasswordCeiling(login.requestIp(), 10, 5);
            requireCurrentPasswordCeiling(login.requestIdentity(), 5, 15);
            requireCurrentPasswordCeiling(login.failureIp(), 10, 15);
            requireCurrentPasswordCeiling(login.failureIdentity(), 3, 15);
            if (login.blockDuration().compareTo(Duration.ofMinutes(15)) < 0) {
                throw new IllegalArgumentException("Manager reactivation requires the approved password failure block");
            }
        }
    }

    private static void requireRecoveryCeiling(Rule rule, int limit, int minutes) {
        if (rule.maxRequests() > limit || rule.window().compareTo(Duration.ofMinutes(minutes)) < 0) {
            throw new IllegalArgumentException("Employee recovery and reactivation require the approved protected admission ceilings");
        }
    }

    private static void requireCurrentPasswordCeiling(LoginRateLimitProperties.Rule rule, int limit, int minutes) {
        if (rule.maxAttempts() > limit || rule.window().compareTo(Duration.ofMinutes(minutes)) < 0) {
            throw new IllegalArgumentException("Manager reactivation requires the approved current-password admission ceilings");
        }
    }

    @Bean
    EmployeeRules employeeOtpRules(EmployeeSecurityProperties policy) {
        return new EmployeeRules(Map.ofEntries(
                Map.entry(Scope.ISSUE_IP, policy.otpIssue().ip()),
                Map.entry(Scope.ISSUE_IDENTITY, policy.otpIssue().identity()),
                Map.entry(Scope.VERIFY_IP, policy.otpVerify().ip()),
                Map.entry(Scope.VERIFY_IDENTITY, policy.otpVerify().identity()),
                Map.entry(Scope.VERIFY_CHALLENGE, policy.otpVerify().reference()),
                Map.entry(Scope.RESEND_IP, policy.otpResend().ip()),
                Map.entry(Scope.RESEND_IDENTITY, policy.otpResend().identity()),
                Map.entry(Scope.RESEND_CHALLENGE, policy.otpResend().reference()),
                Map.entry(Scope.PROTECTED_SUBMISSION_IP, policy.protectedSubmission().ip()),
                Map.entry(Scope.PROTECTED_SUBMISSION_IDENTITY, policy.protectedSubmission().identity()),
                Map.entry(Scope.INVITATION_ACCEPT_IP, policy.invitationAcceptance().ip()),
                Map.entry(Scope.INVITATION_ACCEPT_REFERENCE, policy.invitationAcceptance().reference())));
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
