package com.apexbank.modules.customer.infrastructure.photo;

import com.apexbank.shared.scheduling.Production;
import java.net.URI;
import org.springframework.core.env.Environment;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
class R2ProfilePhotoConfiguration {
    @Bean
    @Profile("(!local & !prod) | test | (local & prod)")
    R2ProfilePhotoStorage disabledProfilePhotoStorage() {
        return new R2ProfilePhotoStorage(null, null, null);
    }

    @Profile("(local & !test & !prod) | (prod & !local & !test)")
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(R2ProfilePhotoProperties.class)
    static class Local {
        @Bean
        R2ProfilePhotoStorage configuredProfilePhotoStorage(R2ProfilePhotoProperties properties, Environment environment) {
            if (environment.matchesProfiles("prod") && !Production.enabled(environment)) {
                return new R2ProfilePhotoStorage(null, null, null);
            }
            if (Production.enabled(environment) && environment.getProperty(
                    "apexbank.customer.profile.r2.enabled", boolean.class, false) && !properties.usable()) {
                throw new IllegalStateException("Invalid production photo storage configuration");
            }
            return localProfilePhotoStorage(properties);
        }

        R2ProfilePhotoStorage localProfilePhotoStorage(R2ProfilePhotoProperties properties) {
            if (!properties.usable()) {
                return new R2ProfilePhotoStorage(null, null, null);
            }
            URI endpoint = URI.create("https://" + properties.accountId() + ".r2.cloudflarestorage.com");
            return R2ProfilePhotoStorage.connect(properties, endpoint);
        }
    }
}
