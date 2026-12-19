package com.apexbank.modules.customer.infrastructure.photo;

import java.net.URI;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
class R2ProfilePhotoConfiguration {
    @Bean
    @Profile("!local | test | prod")
    R2ProfilePhotoStorage disabledProfilePhotoStorage() {
        return new R2ProfilePhotoStorage(null, null, null);
    }

    @Profile("local & !test & !prod")
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(R2ProfilePhotoProperties.class)
    static class Local {
        @Bean
        R2ProfilePhotoStorage localProfilePhotoStorage(R2ProfilePhotoProperties properties) {
            if (!properties.usable()) {
                return new R2ProfilePhotoStorage(null, null, null);
            }
            URI endpoint = URI.create("https://" + properties.accountId() + ".r2.cloudflarestorage.com");
            return R2ProfilePhotoStorage.connect(properties, endpoint);
        }
    }
}
