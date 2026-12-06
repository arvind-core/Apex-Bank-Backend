package com.apexbank.modules.auth.infrastructure.security.ratelimit;

import io.lettuce.core.protocol.CommandType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Arrays;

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
@EnableConfigurationProperties(OtpRateLimitProperties.class)
class OtpRateLimitConfig {

    @Bean
    OtpRateLimitKeyFactory otpRateLimitKeyFactory(
            OtpRateLimitProperties properties
    ) {

        byte[] key = properties.decodeHmacKey();

        try {
            return new OtpRateLimitKeyFactory(key);

        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    @Bean
    OtpRateLimiter otpRateLimiter(
            StringRedisTemplate redisTemplate,
            OtpRateLimitProperties properties,
            OtpRateLimitKeyFactory keyFactory
    ) {

        return new OtpRateLimiter(
                redisTemplate,
                properties,
                keyFactory
        );
    }

    @Bean
    LettuceClientOptionsBuilderCustomizer preventScriptReplay() {

        return builder -> builder.replayFilter(
                command ->
                        command.getType() == CommandType.EVAL
                                || command.getType() == CommandType.EVALSHA
        );
    }
}
