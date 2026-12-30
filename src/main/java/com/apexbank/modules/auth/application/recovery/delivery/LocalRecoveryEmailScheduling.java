package com.apexbank.modules.auth.application.recovery.delivery;

import com.apexbank.shared.security.AuthHttpActivation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionException;

@Slf4j
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Profile("(local | test) & !prod")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(LocalRecoveryEmailScheduling.Enabled.class)
@RequiredArgsConstructor
class LocalRecoveryEmailScheduling {
    private final RecoveredLoginIdDelivery delivery;
    private final Environment environment;

    @Scheduled(fixedDelay = 1_000)
    void process() {
        boolean customer = AuthHttpActivation.recovery(environment)
                && environment.getProperty("apexbank.auth.recovery.worker-enabled", Boolean.class, true);
        boolean employee = AuthHttpActivation.employeeRecovery(environment)
                && environment.getProperty("apexbank.auth.employee-recovery.worker-enabled", Boolean.class, true);
        if (customer || employee) {
            try {
                delivery.processBatch(customer, employee);
            } catch (DataAccessException | TransactionException unavailable) {
                log.atWarn().addKeyValue("event", "RECOVERY_EMAIL_UNAVAILABLE")
                        .addKeyValue("operation", "RECOVERY_EMAIL").addKeyValue("outcome", "FAILED")
                        .log("Recovery email processing temporarily unavailable");
            }
        }
    }

    static final class Enabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.recovery(context.getEnvironment())
                    || AuthHttpActivation.employeeRecovery(context.getEnvironment());
        }
    }
}
