package com.apexbank.shared.email;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class MailpitComposeConfigurationTest {

    @Test
    void mailpitUsesPinnedImageLoopbackPortsAndHealthCheck()
            throws IOException {

        PropertySource<?> properties =
                new YamlPropertySourceLoader()
                        .load(
                                "compose",
                                new FileSystemResource("compose.yaml")
                        )
                        .getFirst();

        assertThat(properties.getProperty("services.mailpit.image"))
                .isEqualTo("axllent/mailpit:v1.33.1");

        assertThat(properties.getProperty("services.mailpit.container_name"))
                .isEqualTo("apex-bank-mailpit");

        assertThat(properties.getProperty("services.mailpit.restart"))
                .isEqualTo("unless-stopped");

        assertThat(properties.getProperty("services.mailpit.ports[0]"))
                .isEqualTo("127.0.0.1:1025:1025");

        assertThat(properties.getProperty("services.mailpit.ports[1]"))
                .isEqualTo("127.0.0.1:8025:8025");

        assertThat(properties.getProperty("services.mailpit.ports[2]"))
                .isNull();

        assertThat(properties.getProperty("services.mailpit.healthcheck.test[0]"))
                .isEqualTo("CMD");

        assertThat(properties.getProperty("services.mailpit.healthcheck.test[1]"))
                .isEqualTo("/mailpit");

        assertThat(properties.getProperty("services.mailpit.healthcheck.test[2]"))
                .isEqualTo("readyz");
    }
}