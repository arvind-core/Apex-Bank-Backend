package com.apexbank.shared.scheduling;

import com.apexbank.shared.scheduling.Production;
import org.springframework.core.env.Environment;

public final class RequestCleanupActivation {
    private RequestCleanupActivation() {}

    public static boolean enabled(Environment environment) {
        return environment.getActiveProfiles().length != 0 && (environment.matchesProfiles("(local | test) & !prod")
                || Production.enabled(environment))
                && environment.getProperty("apexbank.account.request-cleanup-enabled", Boolean.class, false);
    }
}
