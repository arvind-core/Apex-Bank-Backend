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
        return directOtp(environment) && enabled(environment, "otp.http-enabled");
    }

    public static boolean recovery(Environment environment) {
        return directOtp(environment) && enabled(environment, "recovery.http-enabled");
    }

    public static boolean passwordChange(Environment environment) {
        return directOtp(environment) && enabled(environment, "jwt.enabled")
                && enabled(environment, "password-change.http-enabled");
    }

    public static boolean customerEmailChange(Environment environment) {
        return directOtp(environment) && enabled(environment, "jwt.enabled")
                && enabled(environment, "email-change.http-enabled");
    }

    public static boolean login(Environment environment) {
        return directOtp(environment) && enabled(environment, "login.http-enabled")
                && enabled(environment, "login.enabled") && enabled(environment, "jwt.enabled");
    }

    public static boolean employee(Environment environment) {
        return directOtp(environment) && enabled(environment, "login.enabled") && enabled(environment, "jwt.enabled")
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
        return directConnection(environment) && enabled(environment, "jwt.enabled")
                && enabled(environment, "session.enabled") && enabled(environment, "session.http-enabled");
    }

    public static boolean customerProfile(Environment environment) {
        return directConnection(environment) && enabled(environment, "jwt.enabled")
                && "true".equalsIgnoreCase(environment.getProperty("apexbank.customer.profile.http-enabled"));
    }

    public static boolean customerTelegram(Environment environment) {
        return customerProfile(environment) && directOtp(environment)
                && enabled(environment, "telegram.http-enabled");
    }

    public static boolean customerMobileNumberChange(Environment environment) {
        return customerProfile(environment) && directOtp(environment);
    }

    public static boolean centralLedger(Environment environment) {
        return directConnection(environment) && enabled(environment, "jwt.enabled")
                && "true".equalsIgnoreCase(environment.getProperty("apexbank.finance.central-ledger.http-enabled"));
    }

    public static boolean organization(Environment environment) {
        return directConnection(environment) && enabled(environment, "jwt.enabled")
                && "true".equalsIgnoreCase(environment.getProperty("apexbank.organization.http-enabled"));
    }

    public static boolean adminFinancialDashboard(Environment environment) {
        return organization(environment) && centralLedger(environment);
    }

    public static boolean customerAccounts(Environment environment) {
        return directConnection(environment) && enabled(environment, "jwt.enabled")
                && "true".equalsIgnoreCase(environment.getProperty("apexbank.account.http-enabled"));
    }

    public static boolean statements(Environment environment) {
        return customerAccounts(environment)
                && environment.getProperty("apexbank.statement.http-enabled", boolean.class, false);
    }

    public static boolean notifications(Environment environment) {
        return directConnection(environment) && enabled(environment, "jwt.enabled")
                && environment.getProperty("apexbank.notification.http-enabled", boolean.class, false);
    }

    public static boolean customerDashboard(Environment environment) {
        return customerProfile(environment) && customerAccounts(environment);
    }

    public static boolean customerAccountVerification(Environment environment) {
        return customerAccounts(environment) && directOtp(environment);
    }

    public static boolean cardNumberReveal(Environment environment) {
        return customerAccountVerification(environment) && enabled(environment, "session.enabled")
                && environment.getProperty("apexbank.card.number-reveal.enabled", boolean.class, false);
    }

    public static boolean cardCvvReveal(Environment environment) {
        return customerAccountVerification(environment) && enabled(environment, "session.enabled")
                && environment.getProperty("apexbank.card.cvv-reveal.enabled", boolean.class, false);
    }

    public static String requireDirectClientIp(Environment environment, HttpServletRequest request) {
        String address = request == null ? null : request.getRemoteAddr();
        if (!directConnection(environment) || address == null || address.isBlank()) {
            throw new ApexBankException("OTP_CLIENT_IP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "OTP functionality is temporarily unavailable.");
        }
        return address;
    }

    private static boolean directOtp(Environment environment) {
        return enabled(environment, "otp.enabled") && directConnection(environment);
    }

    private static boolean directConnection(Environment environment) {
        return environment.acceptsProfiles(Profiles.of("local & !prod", "test & !prod"))
                && "none".equalsIgnoreCase(environment.getProperty("server.forward-headers-strategy"));
    }

    private static boolean enabled(Environment environment, String property) {
        return "true".equalsIgnoreCase(environment.getProperty("apexbank.auth." + property));
    }
}
