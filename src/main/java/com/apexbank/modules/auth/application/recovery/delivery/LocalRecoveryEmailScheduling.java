package com.apexbank.modules.auth.application.recovery.delivery;

import com.apexbank.shared.security.AuthHttpActivation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionException;

@Slf4j
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Profile({"local & !prod", "test & !prod"})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"apexbank.auth.otp.enabled", "apexbank.auth.recovery.http-enabled"},
        havingValue = "true")
@RequiredArgsConstructor
class LocalRecoveryEmailScheduling {
    private final RecoveredLoginIdDelivery delivery;
    private final Environment environment;

    @Scheduled(fixedDelay = 1_000)
    void process() {
        if (AuthHttpActivation.recovery(environment)
                && environment.getProperty("apexbank.auth.recovery.worker-enabled", Boolean.class, true)) {
            try {
                delivery.processBatch();
            } catch (DataAccessException | TransactionException unavailable) {
                log.atWarn().addKeyValue("event", "RECOVERY_EMAIL_UNAVAILABLE")
                        .addKeyValue("operation", "RECOVERY_EMAIL").addKeyValue("outcome", "FAILED")
                        .log("Recovery email processing temporarily unavailable");
            }
        }
    }
}
