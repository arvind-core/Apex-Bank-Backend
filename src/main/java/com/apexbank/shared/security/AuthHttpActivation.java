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

    public static boolean login(Environment environment) {
        return directOtp(environment) && enabled(environment, "login.http-enabled")
                && enabled(environment, "login.enabled") && enabled(environment, "jwt.enabled");
    }

    private static boolean directOtp(Environment environment) {
        return enabled(environment, "otp.enabled")
                && environment.acceptsProfiles(Profiles.of("local & !prod", "test & !prod"))
                && "none".equalsIgnoreCase(environment.getProperty("server.forward-headers-strategy"));
    }

    private static boolean enabled(Environment environment, String property) {
        return "true".equalsIgnoreCase(environment.getProperty("apexbank.auth." + property));
    }
}
