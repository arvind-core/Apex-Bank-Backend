package com.apexbank.modules.auth.infrastructure.security.session;

import com.apexbank.modules.auth.application.session.SessionSecurityStore;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.AuthRateLimitRedisConfig;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Conditional;
import org.springframework.data.redis.core.StringRedisTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(com.apexbank.shared.security.AuthHttpActivation.SupportedProfile.class)
@ConditionalOnProperty(name = {"apexbank.auth.jwt.enabled", "apexbank.auth.session.enabled"}, havingValue = "true")
@Import(AuthRateLimitRedisConfig.class)
class SessionRedisConfig {
    @Bean
    SessionSecurityStore sessionSecurityStore(
            StringRedisTemplate redis,
            @Value("${apexbank.auth.session.rate-limit.hmac-key}") String encodedKey,
            @Value("${apexbank.auth.session.rate-limit.max-requests}") int maximum,
            @Value("${apexbank.auth.session.rate-limit.window}") Duration window) {
        byte[] key;
        try {
            key = Base64.getDecoder().decode(encodedKey);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid session rate-limit secret");
        }
        try {
            if (key.length != 32 || Arrays.equals(key, new byte[32])
                    || maximum <= 0 || window.compareTo(Duration.ofSeconds(1)) < 0
                    || window.compareTo(Duration.ofDays(1)) > 0) {
                throw new IllegalArgumentException("Invalid session abuse-protection configuration");
            }
            return new RedisSessionSecurityStore(redis, new SecretKeySpec(key, "HmacSHA256"), maximum, window);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }
}
