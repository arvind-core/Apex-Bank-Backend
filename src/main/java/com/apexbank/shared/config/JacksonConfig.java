package com.apexbank.shared.config;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;

@Configuration(proxyBeanMethods = false)
class JacksonConfig {

    @Bean
    JsonMapperBuilderCustomizer strictJsonParsing() {

        return builder -> builder
                .enable(
                        StreamReadFeature.STRICT_DUPLICATE_DETECTION
                )
                .enable(
                        DeserializationFeature.FAIL_ON_TRAILING_TOKENS
                )
                .disable(
                        StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION
                );
    }
}
