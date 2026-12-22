package com.apexbank.shared.scheduling;

import org.springframework.core.env.Environment;

public final class RequestCleanupActivation {
    private RequestCleanupActivation() {}

    public static boolean enabled(Environment environment) {
        return environment.getActiveProfiles().length != 0 && environment.matchesProfiles("(local | test) & !prod")
                && environment.getProperty("apexbank.account.request-cleanup-enabled", Boolean.class, false);
    }
}
