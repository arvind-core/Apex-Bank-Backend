package com.apexbank.modules.statement.infrastructure.storage;

import com.apexbank.shared.scheduling.Production;
import com.apexbank.modules.statement.domain.StatementObject.Destination;
import java.net.URI;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
class StatementStorageConfiguration {
    @Bean
    R2StatementStorage statementStorage(Environment environment) {
        String photoPrefix = "apexbank.customer.profile.r2.";
        if ((Production.enabled(environment) || environment.matchesProfiles("local & !test & !prod"))
                && environment.getProperty("apexbank.statement.storage-enabled", boolean.class, false)
                && environment.getProperty(photoPrefix + "enabled", boolean.class, false)) {
            String account = environment.getProperty(photoPrefix + "account-id", "");
            String bucket = environment.getProperty(photoPrefix + "bucket", "");
            String access = environment.getProperty(photoPrefix + "access-key-id", "");
            String secret = environment.getProperty(photoPrefix + "secret-access-key", "");
            if (account.matches("[0-9a-f]{32}") && bucket.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")
                    && access.matches("[0-9a-fA-F]{32}") && secret.matches("[0-9a-fA-F]{64}")) {
                return R2StatementStorage.connect(new Destination(account, bucket),
                        URI.create("https://" + account + ".r2.cloudflarestorage.com"), access, secret);
            }
        }
        if (Production.enabled(environment)
                && environment.getProperty("apexbank.statement.storage-enabled", boolean.class, false)) {
            throw new IllegalStateException("Invalid production statement storage configuration");
        }
        return new R2StatementStorage(null, null);
    }
}
