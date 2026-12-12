package com.apexbank.shared.security;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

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

    public static boolean session(Environment environment) {
        return directConnection(environment) && enabled(environment, "jwt.enabled")
                && enabled(environment, "session.enabled") && enabled(environment, "session.http-enabled");
    }

    public static boolean customerProfile(Environment environment) {
        return directConnection(environment) && enabled(environment, "jwt.enabled")
                && "true".equalsIgnoreCase(environment.getProperty("apexbank.customer.profile.http-enabled"));
    }

    public static boolean centralLedger(Environment environment) {
        return directConnection(environment) && enabled(environment, "jwt.enabled")
                && "true".equalsIgnoreCase(environment.getProperty("apexbank.finance.central-ledger.http-enabled"));
    }

    public static boolean organization(Environment environment) {
        return directConnection(environment) && enabled(environment, "jwt.enabled")
                && "true".equalsIgnoreCase(environment.getProperty("apexbank.organization.http-enabled"));
    }

    public static boolean customerAccounts(Environment environment) {
        return directConnection(environment) && enabled(environment, "jwt.enabled")
                && "true".equalsIgnoreCase(environment.getProperty("apexbank.account.http-enabled"));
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
