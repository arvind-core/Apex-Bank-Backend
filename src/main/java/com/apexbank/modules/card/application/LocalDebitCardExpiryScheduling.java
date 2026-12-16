package com.apexbank.modules.card.application;

import com.apexbank.shared.security.AuthHttpActivation;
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
    private final CreditCardExpiry creditCards;
    private final Environment environment;

    @Scheduled(fixedDelay = 30_000)
    void process() {
        if (AuthHttpActivation.customerAccounts(environment)) {
            lifecycle.expireBatch();
            creditCards.expireBatch();
        }
    }
}
