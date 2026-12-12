package com.apexbank.modules.auth.infrastructure.security.login;

import com.apexbank.modules.auth.application.login.LoginAbuseProtection;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.AuthRateLimitRedisConfig;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Arrays;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
@ConditionalOnProperty(
        prefix = "apexbank.auth.login",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false
)
@EnableConfigurationProperties(
        LoginRateLimitProperties.class
)
@Import({AuthRateLimitRedisConfig.class, EmployeeSecurityConfig.class})
class LoginRateLimitConfig {

    @Bean
    LoginRateLimitKeyFactory loginRateLimitKeyFactory(
            LoginRateLimitProperties properties
    ) {

        byte[] key = properties.decodeHmacKey();

        try {

            return new LoginRateLimitKeyFactory(key);

        } finally {

            Arrays.fill(key, (byte) 0);
        }
    }

    @Bean
    LoginAbuseProtection loginAbuseProtection(
            StringRedisTemplate redisTemplate,
            LoginRateLimitProperties properties,
            LoginRateLimitKeyFactory keyFactory,
            ObjectProvider<EmployeeSecurityProperties> employeeProperties
    ) {

        var employee = employeeProperties.getIfAvailable();
        return new LoginRateLimiter(redisTemplate, properties, keyFactory,
                employee == null ? null : employee.login().rateLimits());
    }
}
