package com.apexbank.modules.customer.infrastructure.photo;

import java.net.URI;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(R2ProfilePhotoProperties.class)
class R2ProfilePhotoConfiguration {
    @Bean
    R2ProfilePhotoStorage profilePhotoStorage(R2ProfilePhotoProperties properties, Environment environment) {
        if (!environment.acceptsProfiles(Profiles.of("local & !test & !prod")) || !properties.usable()) {
            return new R2ProfilePhotoStorage(null, null, null);
        }
        URI endpoint = URI.create("https://" + properties.accountId() + ".r2.cloudflarestorage.com");
        return R2ProfilePhotoStorage.connect(properties, endpoint);
    }
}
