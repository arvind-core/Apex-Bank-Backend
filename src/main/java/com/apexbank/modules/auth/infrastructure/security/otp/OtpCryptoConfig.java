
package com.apexbank.modules.auth.infrastructure.security.otp;

import java.security.SecureRandom;
import java.util.Arrays;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
@ConditionalOnProperty(
        prefix = "apexbank.auth.otp",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false
)
@EnableConfigurationProperties(OtpCryptoProperties.class)
class OtpCryptoConfig {

    @Bean
    SecureRandomOtpGenerator otpGenerator() {
        return new SecureRandomOtpGenerator(
                new SecureRandom()
        );
    }

    @Bean
    HmacOtpCodeHasher otpCodeHasher(
            OtpCryptoProperties properties
    ) {
        byte[] secretKey = properties.decodeHmacKey();

        try {
            return new HmacOtpCodeHasher(
                    secretKey,
                    new SecureRandom()
            );

        } finally {
            Arrays.fill(secretKey, (byte) 0);
        }
    }
}
