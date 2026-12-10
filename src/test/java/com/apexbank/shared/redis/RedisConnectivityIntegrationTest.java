package com.apexbank.shared.redis;

import com.apexbank.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Import({
        TestcontainersConfiguration.class,
        RedisConnectivityIntegrationTest.RedisContainerConfiguration.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RedisConnectivityIntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class RedisContainerConfiguration {

        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> redisContainer() {
            return new GenericContainer<>(
                    DockerImageName.parse("redis:7.4-alpine")
            ).withExposedPorts(6379);
        }
    }

    @Autowired
    @Qualifier("redisContainer")
    private GenericContainer<?> REDIS;

    @Autowired
    private LettuceConnectionFactory connectionFactory;

    @Autowired
    private RedisStringStore redisStringStore;

    @Test
    void applicationConnectsToRedisTestcontainer() {
        assertThat(connectionFactory.getPort())
                .as("Application must use the isolated Redis container")
                .isEqualTo(REDIS.getMappedPort(6379));

        assertThat(connectionFactory.getHostName())
                .isEqualTo(REDIS.getHost());

        try (RedisConnection connection =
                     connectionFactory.getConnection()) {

            assertThat(connection.ping())
                    .isEqualTo("PONG");
        }
    }

    @Test
    void storesAndRetrievesStringValue() {
        String key = "test:redis-string:" + UUID.randomUUID();
        String value = "apex-bank-test-value";

        redisStringStore.set(key, value, Duration.ofMinutes(1));

        assertThat(redisStringStore.get(key))
                .contains(value);
    }

    @Test
    void storesKeysAndValuesAsUtf8Strings() {
        String key = "test:serialization:" + UUID.randomUUID();
        String value = "Apex Bank ₹100";

        redisStringStore.set(key, value, Duration.ofMinutes(1));

        try (RedisConnection connection =
                     connectionFactory.getConnection()) {

            byte[] storedValue = connection.stringCommands()
                    .get(key.getBytes(StandardCharsets.UTF_8));

            assertThat(storedValue)
                    .isEqualTo(value.getBytes(StandardCharsets.UTF_8));
        }

        assertThat(redisStringStore.get(key))
                .contains(value);
    }

    @Test
    void returnsEmptyWhenKeyDoesNotExist() {
        String key = "test:missing:" + UUID.randomUUID();

        assertThat(redisStringStore.get(key))
                .isEmpty();
    }

    @Test
    void assignsExpirationTimeToStoredKey() {
        String key = "test:ttl:" + UUID.randomUUID();

        redisStringStore.set(key, "temporary-value",
                Duration.ofSeconds(60));

        try (RedisConnection connection =
                     connectionFactory.getConnection()) {

            Long remainingTtl = connection.keyCommands()
                    .pTtl(key.getBytes(StandardCharsets.UTF_8));

            assertThat(remainingTtl)
                    .isBetween(50_000L, 60_000L);
        }
    }

    @Test
    void returnsEmptyAfterKeyExpires() throws InterruptedException {
        String key = "test:expiry:" + UUID.randomUUID();

        redisStringStore.set(key, "temporary-value",
                Duration.ofSeconds(1));

        long deadline = System.nanoTime()
                + Duration.ofSeconds(5).toNanos();

        while (redisStringStore.get(key).isPresent()
                && System.nanoTime() - deadline < 0) {
            Thread.sleep(50);
        }

        assertThat(redisStringStore.get(key))
                .as("Expired Redis key must return an empty Optional")
                .isEmpty();
    }

    @Test
    void deletesExistingKey() {
        String key = "test:delete:" + UUID.randomUUID();

        redisStringStore.set(key, "temporary-value",
                Duration.ofMinutes(1));

        assertThat(redisStringStore.get(key))
                .contains("temporary-value");

        redisStringStore.delete(key);

        assertThat(redisStringStore.get(key))
                .isEmpty();
    }

    @Test
    void deletingNonexistentKeyIsSafe() {
        String key = "test:delete-missing:" + UUID.randomUUID();

        assertThat(redisStringStore.get(key))
                .isEmpty();

        redisStringStore.delete(key);

        assertThat(redisStringStore.get(key))
                .isEmpty();
    }

    @Test
    void storesAndRetrievesEmptyStringValue() {
        String key = "test:empty-value:" + UUID.randomUUID();

        redisStringStore.set(key, "", Duration.ofMinutes(1));

        assertThat(redisStringStore.get(key))
                .contains("");
    }

    @Test
    void acceptsMinimumSupportedTtl() {
        String key = "test:minimum-ttl:" + UUID.randomUUID();

        redisStringStore.set(key, "value", Duration.ofMillis(1));
    }

    @Test
    void appliesConfiguredConnectionAndCommandTimeouts() {
        LettuceClientConfiguration clientConfiguration =
                connectionFactory.getClientConfiguration();

        assertThat(clientConfiguration.getCommandTimeout())
                .isEqualTo(Duration.ofSeconds(2));

        assertThat(clientConfiguration.getClientOptions())
                .isPresent();

        assertThat(clientConfiguration.getClientOptions()
                .orElseThrow()
                .getSocketOptions()
                .getConnectTimeout())
                .isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void throwsTimeoutExceptionWhenRedisStopsResponding()
            throws Exception {

        String key = "test:timeout:" + UUID.randomUUID();

        redisStringStore.set(key, "test-value",
                Duration.ofMinutes(1));

        assertThat(redisStringStore.get(key))
                .contains("test-value");

        try {
            var pauseResult = REDIS.execInContainer(
                    "redis-cli", "CLIENT", "PAUSE", "15000", "ALL"
            );

            assertThat(pauseResult.getExitCode()).isZero();
            assertThat(pauseResult.getStdout().trim()).isEqualTo("OK");

            long start = System.nanoTime();

            assertThatThrownBy(() -> redisStringStore.get(key))
                    .isInstanceOf(QueryTimeoutException.class);

            Duration elapsed = Duration.ofNanos(
                    System.nanoTime() - start
            );

            assertThat(elapsed)
                    .isLessThan(Duration.ofSeconds(10));

        } finally {
            var unpauseResult = REDIS.execInContainer(
                    "redis-cli", "CLIENT", "UNPAUSE"
            );

            assertThat(unpauseResult.getExitCode()).isZero();
        }

        assertThat(redisStringStore.get(key))
                .contains("test-value");
    }
}