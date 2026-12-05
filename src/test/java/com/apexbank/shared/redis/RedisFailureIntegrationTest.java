package com.apexbank.shared.redis;

import com.apexbank.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT
)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RedisFailureIntegrationTest {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(
                    DockerImageName.parse("redis:7.4-alpine")
            ).withExposedPorts(6379);

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port",
                () -> REDIS.getMappedPort(6379));
    }

    @Autowired
    private RedisStringStore redisStringStore;

    @Autowired
    private JdbcClient jdbcClient;

    @LocalServerPort
    private int serverPort;

    @Test
    void redisOutageDoesNotMasqueradeAsMissingDataOrBreakApplication()
            throws Exception {

        String key = "test:outage:" + UUID.randomUUID();

        redisStringStore.set(key, "test-value",
                Duration.ofMinutes(1));

        assertThat(redisStringStore.get(key))
                .contains("test-value");

        assertThat(redisStringStore.get(key + ":missing"))
                .isEmpty();

        assertApplicationHealthy();

        // Simulate Redis becoming unavailable.
        REDIS.stop();

        assertThat(REDIS.isRunning()).isFalse();

        // An outage must not be treated as a missing key.
        assertThatThrownBy(() -> redisStringStore.get(key))
                .isInstanceOfAny(
                        RedisConnectionFailureException.class,
                        QueryTimeoutException.class,
                        RedisSystemException.class
                );

        // Write failures must propagate.
        assertThatThrownBy(() -> redisStringStore.set(
                key, "new-value", Duration.ofMinutes(1)))
                .isInstanceOfAny(
                        RedisConnectionFailureException.class,
                        QueryTimeoutException.class,
                        RedisSystemException.class
                );

        // Deletion failures must propagate.
        assertThatThrownBy(() -> redisStringStore.delete(key))
                .isInstanceOfAny(
                        RedisConnectionFailureException.class,
                        QueryTimeoutException.class,
                        RedisSystemException.class
                );

        // PostgreSQL must remain operational.
        Integer databaseResult = jdbcClient.sql("SELECT 1")
                .query(Integer.class)
                .single();

        assertThat(databaseResult).isEqualTo(1);

        // Application health must remain available.
        assertApplicationHealthy();
    }

    private void assertApplicationHealthy() throws Exception {
        try (HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build()) {

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(
                            "http://localhost:" + serverPort
                                    + "/actuator/health"
                    ))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();

            HttpResponse<String> response = client.send(
                    request,
                    HttpResponse.BodyHandlers.ofString()
            );

            assertThat(response.statusCode()).isEqualTo(200);

            assertThat(response.body())
                    .contains("\"status\":\"UP\"");
        }
    }
}