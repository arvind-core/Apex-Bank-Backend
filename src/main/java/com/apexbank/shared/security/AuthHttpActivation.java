package com.apexbank.shared.security;

import com.apexbank.shared.exception.ApexBankException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;

/** Shared activation predicates for route authorization and public challenge dispatch. */
public final class AuthHttpActivation {
    private AuthHttpActivation() {
    }

    public static boolean registration(Environment environment) {
        return httpOtp(environment) && enabled(environment, "otp.http-enabled");
    }

    public static boolean recovery(Environment environment) {
        return httpOtp(environment) && enabled(environment, "recovery.http-enabled");
    }

    public static boolean passwordChange(Environment environment) {
        return httpOtp(environment) && enabled(environment, "jwt.enabled")
                && enabled(environment, "password-change.http-enabled");
    }

    public static boolean customerEmailChange(Environment environment) {
        return httpOtp(environment) && enabled(environment, "jwt.enabled")
                && enabled(environment, "email-change.http-enabled");
    }

    public static boolean login(Environment environment) {
        return httpOtp(environment) && enabled(environment, "login.http-enabled")
                && enabled(environment, "login.enabled") && enabled(environment, "jwt.enabled");
    }

    public static boolean employee(Environment environment) {
        return httpOtp(environment) && enabled(environment, "login.enabled") && enabled(environment, "jwt.enabled")
                && enabled(environment, "session.enabled") && enabled(environment, "login.employee-otp.enabled")
                && enabled(environment, "employee-security.enabled") && enabled(environment, "employee-security.http-enabled");
    }

    public static boolean employeeRecovery(Environment environment) {
        return employee(environment) && enabled(environment, "employee-recovery.http-enabled");
    }

    public static boolean managerReactivation(Environment environment) {
        return employee(environment) && organization(environment) && enabled(environment, "manager-reactivation.http-enabled");
    }

    public static boolean session(Environment environment) {
        return httpConnection(environment) && enabled(environment, "jwt.enabled")
                && enabled(environment, "session.enabled") && enabled(environment, "session.http-enabled");
    }

    public static boolean customerProfile(Environment environment) {
        return httpConnection(environment) && enabled(environment, "jwt.enabled")
                && "true".equalsIgnoreCase(environment.getProperty("apexbank.customer.profile.http-enabled"));
    }

    public static boolean customerTelegram(Environment environment) {
        return customerProfile(environment) && httpOtp(environment)
                && enabled(environment, "telegram.http-enabled");
    }

    public static boolean customerMobileNumberChange(Environment environment) {
        return customerProfile(environment) && httpOtp(environment);
    }

    public static boolean centralLedger(Environment environment) {
        return httpConnection(environment) && enabled(environment, "jwt.enabled")
                && "true".equalsIgnoreCase(environment.getProperty("apexbank.finance.central-ledger.http-enabled"));
    }

    public static boolean organization(Environment environment) {
        return httpConnection(environment) && enabled(environment, "jwt.enabled")
                && "true".equalsIgnoreCase(environment.getProperty("apexbank.organization.http-enabled"));
    }

    public static boolean adminFinancialDashboard(Environment environment) {
        return organization(environment) && centralLedger(environment);
    }

    public static boolean customerAccounts(Environment environment) {
        return httpConnection(environment) && enabled(environment, "jwt.enabled")
                && "true".equalsIgnoreCase(environment.getProperty("apexbank.account.http-enabled"));
    }

    public static boolean statements(Environment environment) {
        return customerAccounts(environment)
                && environment.getProperty("apexbank.statement.http-enabled", boolean.class, false);
    }

    public static boolean notifications(Environment environment) {
        return httpConnection(environment) && enabled(environment, "jwt.enabled")
                && environment.getProperty("apexbank.notification.http-enabled", boolean.class, false);
    }

    public static boolean customerDashboard(Environment environment) {
        return customerProfile(environment) && customerAccounts(environment);
    }

    public static boolean customerAccountVerification(Environment environment) {
        return customerAccounts(environment) && httpOtp(environment);
    }

    public static boolean bindCustomerSession(Environment environment) {
        return customerAccountVerification(environment) && enabled(environment, "session.enabled");
    }

    public static boolean cardNumberReveal(Environment environment) {
        return customerAccountVerification(environment) && enabled(environment, "session.enabled")
                && environment.getProperty("apexbank.card.number-reveal.enabled", boolean.class, false);
    }

    public static boolean cardCvvReveal(Environment environment) {
        return customerAccountVerification(environment) && enabled(environment, "session.enabled")
                && environment.getProperty("apexbank.card.cvv-reveal.enabled", boolean.class, false);
    }

    public static String requireTrustedClientIp(Environment environment, HttpServletRequest request) {
        String address = null;
        if (request != null) {
            var verified = ProductionIngress.verified(request);
            if (verified != null) {
                address = verified.ip();
            } else if (!environment.matchesProfiles("prod")) {
                address = request.getRemoteAddr();
            }
        }
        if (!httpConnection(environment) || address == null || address.isBlank()) {
            throw new ApexBankException("OTP_CLIENT_IP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "OTP functionality is temporarily unavailable.");
        }
        return address;
    }

    private static boolean httpOtp(Environment environment) {
        return enabled(environment, "otp.enabled") && httpConnection(environment);
    }

    private static boolean httpConnection(Environment environment) {
        return ProductionIngress.enabled(environment) || environment.acceptsProfiles(Profiles.of("local & !prod", "test & !prod"))
                && "none".equalsIgnoreCase(environment.getProperty("server.forward-headers-strategy"));
    }

    public static boolean supportedProfile(Environment environment) {
        return environment.matchesProfiles("(local | test) & !prod") || ProductionIngress.enabled(environment);
    }

    public static final class SupportedProfile implements org.springframework.context.annotation.Condition {
        @Override
        public boolean matches(org.springframework.context.annotation.ConditionContext context,
                               org.springframework.core.type.AnnotatedTypeMetadata metadata) {
            return supportedProfile(context.getEnvironment());
        }
    }

    private static boolean enabled(Environment environment, String property) {
        return "true".equalsIgnoreCase(environment.getProperty("apexbank.auth." + property));
    }
}
