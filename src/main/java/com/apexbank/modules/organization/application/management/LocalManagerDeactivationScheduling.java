package com.apexbank.modules.organization.application.management;

import com.apexbank.shared.security.AuthHttpActivation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(LocalManagerDeactivationScheduling.Enabled.class)
@EnableScheduling
@RequiredArgsConstructor
class LocalManagerDeactivationScheduling {
    private final ManagerDeactivationReconciliation reconciliation;

    @Scheduled(initialDelay = 60_000, fixedDelay = 60_000)
    void tick() {
        try {
            reconciliation.runDueBatch();
        } catch (RuntimeException failure) {
            log.warn("Manager deactivation reconciliation could not scan due schedules. They remain eligible.");
        }
    }

    static final class Enabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var environment = context.getEnvironment();
            return environment.getActiveProfiles().length > 0 && environment.matchesProfiles("local & !test & !prod")
                    && environment.getProperty("apexbank.organization.manager-deactivation-local-enabled", boolean.class, false)
                    && AuthHttpActivation.organization(environment);
        }
    }
}
