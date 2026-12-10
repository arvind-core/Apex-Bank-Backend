package com.apexbank.modules.auth.infrastructure.security.ratelimit;

import io.lettuce.core.protocol.CommandType;

import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;

/**
 * Shared Redis script replay protection.
 *
 * Imported explicitly by authentication rate-limit and session
 * configurations rather than discovered independently.
 */
public class AuthRateLimitRedisConfig {

    @Bean
    LettuceClientOptionsBuilderCustomizer preventScriptReplay() {

        return builder -> builder.replayFilter(
                command ->
                        command.getType() == CommandType.EVAL
                                || command.getType()
                                == CommandType.EVALSHA
        );
    }
}
