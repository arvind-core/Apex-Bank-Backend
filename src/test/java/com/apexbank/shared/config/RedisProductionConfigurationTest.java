package com.apexbank.shared.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class RedisProductionConfigurationTest {

    @Test
    void productionRedisConfigurationUsesRuntimeCredentialsAndTls()
            throws IOException {

        PropertySource<?> properties = new YamlPropertySourceLoader()
                .load(
                        "production",
                        new ClassPathResource("application-prod.yml")
                )
                .getFirst();

        assertThat(properties.getProperty("spring.data.redis.host"))
                .isEqualTo("${REDIS_HOST}");

        assertThat(properties.getProperty("spring.data.redis.port"))
                .isEqualTo("${REDIS_PORT:6379}");

        assertThat(properties.getProperty("spring.data.redis.username"))
                .isEqualTo("${REDIS_USERNAME:default}");

        assertThat(properties.getProperty("spring.data.redis.password"))
                .isEqualTo("${REDIS_PASSWORD}");

        assertThat(properties.getProperty("spring.data.redis.database"))
                .isEqualTo(0);

        assertThat(properties.getProperty("spring.data.redis.ssl.enabled"))
                .isEqualTo(true);
    }
}