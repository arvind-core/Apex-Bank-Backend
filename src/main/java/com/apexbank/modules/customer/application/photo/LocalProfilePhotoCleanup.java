package com.apexbank.modules.customer.application.photo;

import com.apexbank.shared.security.AuthHttpActivation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.customer.profile.photo-cleanup-enabled", havingValue = "true")
@Profile("local & !test & !prod")
@EnableScheduling
@RequiredArgsConstructor
@Slf4j
class LocalProfilePhotoCleanup {
    private final ProfilePhotoCleanup cleanup;
    private final Environment environment;

    @Scheduled(fixedDelay = 30_000)
    void clean() {
        if (AuthHttpActivation.customerProfile(environment)) {
            try {
                cleanup.removeInactiveBatch();
            } catch (DataAccessException failure) {
                log.warn("Profile photo cleanup database operation will be retried");
            }
        }
    }
}
