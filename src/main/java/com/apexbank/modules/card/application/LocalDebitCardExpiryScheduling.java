package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.scheduled.CreditCardMaintenanceRequested;
import com.apexbank.shared.security.AuthHttpActivation;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.account.http-enabled", havingValue = "true")
@Profile("local & !test & !prod")
@RequiredArgsConstructor
class LocalDebitCardExpiryScheduling {
    private final DebitCardLifecycle lifecycle;
    private final CreditCardMaintenance creditCards;
    private final Environment environment;

    @Scheduled(fixedDelay = 30_000)
    void process() {
        if (AuthHttpActivation.customerAccounts(environment)) {
            lifecycle.expireBatch();
        }
    }

    @Scheduled(fixedDelayString = "${apexbank.card.credit.local-maintenance-delay-ms:60000}")
    void maintainCreditCards() {
        if (AuthHttpActivation.customerAccounts(environment)) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
            creditCards.run(new CreditCardMaintenanceRequested(
                    () -> (int) TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
        }
    }
}
