package com.apexbank.shared.scheduling;

import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import java.util.Arrays;
import org.springframework.core.env.Environment;

public final class Production {
    private Production() {}

    public static final class SchedulerCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var environment = context.getEnvironment();
            return !environment.matchesProfiles("prod") || enabled(environment);
        }
    }

    public static boolean enabled(Environment environment) {
        return Arrays.equals(environment.getActiveProfiles(), new String[]{"prod"})
                && environment.getProperty("apexbank.production.enabled", Boolean.class, false);
    }

    public static boolean job(Environment environment, String type) {
        return enabled(environment) && Arrays.stream(environment.getProperty("apexbank.production.jobs", "").split(","))
                .map(String::trim).anyMatch(type::equals);
    }
}
