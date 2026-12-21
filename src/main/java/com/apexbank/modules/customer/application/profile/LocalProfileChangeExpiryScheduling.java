package com.apexbank.modules.customer.application.profile;

import com.apexbank.shared.scheduling.RequestCleanupActivation;
import com.apexbank.shared.security.AuthHttpActivation;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.customer.profile.http-enabled", havingValue = "true")
@Profile("local & !test & !prod")
@EnableScheduling
@RequiredArgsConstructor
class LocalProfileChangeExpiryScheduling {
    private final ProfileChangeExpiry expiry;
    private final Environment environment;

    @Scheduled(fixedDelay = 30_000)
    void process() {
        if (AuthHttpActivation.customerProfile(environment) && !RequestCleanupActivation.enabled(environment)) {
            expiry.removeExpiredBatch();
        }
    }
}
