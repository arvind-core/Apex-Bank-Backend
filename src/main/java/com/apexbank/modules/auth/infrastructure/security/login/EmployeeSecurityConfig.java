package com.apexbank.modules.auth.infrastructure.security.login;

import java.util.stream.Stream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.employee-security.enabled", havingValue = "true")
@EnableConfigurationProperties(EmployeeSecurityProperties.class)
class EmployeeSecurityConfig {

    EmployeeSecurityConfig(Environment environment, EmployeeSecurityProperties properties) {
        if (!properties.enabled()
                || !environment.acceptsProfiles(Profiles.of("local & !prod", "test & !prod"))
                || !Boolean.TRUE.equals(environment.getProperty("apexbank.auth.login.enabled", Boolean.class))
                || !Boolean.TRUE.equals(environment.getProperty("apexbank.auth.otp.enabled", Boolean.class))
                || !Boolean.TRUE.equals(environment.getProperty("apexbank.auth.login.employee-otp.enabled", Boolean.class))) {
            throw new IllegalStateException("Employee security requires local/test login and protected OTP configuration");
        }

        boolean reusedKey = Stream.of("login.rate-limit.hmac-key", "otp.hmac-key", "otp.rate-limit.hmac-key",
                        "jwt.access-signing-key", "jwt.refresh-signing-key", "session.rate-limit.hmac-key")
                .map(name -> environment.getProperty("apexbank.auth." + name))
                .anyMatch(properties.invitationHmacKey()::equals);
        if (reusedKey) {
            throw new IllegalArgumentException("Employee invitation HMAC key must be dedicated");
        }
    }
}
