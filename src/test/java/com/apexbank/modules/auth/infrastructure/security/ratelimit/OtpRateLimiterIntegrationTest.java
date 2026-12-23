package com.apexbank.modules.auth.infrastructure.security.ratelimit;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.shared.exception.ApexBankException;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
})
@ActiveProfiles("test")
@Import({
        TestcontainersConfiguration.class,
        OtpRateLimiterIntegrationTest.RedisTestConfig.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OtpRateLimiterIntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class RedisTestConfig {

        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> rateLimitRedisContainer() {

            return new GenericContainer<>(
                    DockerImageName.parse("redis:7.4-alpine")
            ).withExposedPorts(6379);
        }
    }

    @Autowired
    private OtpRateLimiter limiter;

    @Autowired
    private OtpRateLimitKeyFactory keyFactory;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private GenericContainer<?> rateLimitRedisContainer;

    @Test
    void cardRevealAdmissionUsesASeparateBoundedRollingWindow() {
        UUID customer = UUID.randomUUID();
        String key = keyFactory.cardRevealKey(customer);
        UUID oldest = UUID.randomUUID();
        limiter.enforceCardRevealInitiation(customer, oldest);
        for (int i = 0; i < 4; i++) {
            limiter.enforceCardRevealInitiation(customer, UUID.randomUUID());
        }
        assertThatThrownBy(() -> limiter.enforceCardRevealInitiation(customer, UUID.randomUUID()))
                .isInstanceOfSatisfying(ApexBankException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("RATE_LIMIT_EXCEEDED"));
        limiter.enforceCardRevealInitiation(UUID.randomUUID(), UUID.randomUUID());

        redisTemplate.opsForZSet().add(key, oldest.toString(), 0);
        limiter.enforceCardRevealInitiation(customer, UUID.randomUUID());
        assertThat(redisTemplate.opsForZSet().score(key, oldest.toString())).isNull();
        assertThat(redisTemplate.opsForZSet().size(key)).isEqualTo(5);
        assertThat(redisTemplate.getExpire(key, TimeUnit.SECONDS)).isBetween(899L, 900L);
    }

    @Test
    void enforcesThresholdAndDoesNotExtendExpiration() {

        String identity = UUID.randomUUID().toString();

        List<OtpRateLimiter.Counter> counters = List.of(
                new OtpRateLimiter.Counter(
                        OtpRateLimiter.Scope.ISSUE_IDENTITY,
                        identity)
        );

        String key = keyFactory.key(
                OtpRateLimiter.Scope.ISSUE_IDENTITY,
                identity
        );

        limiter.enforce(counters);

        Long initialTtl =
                redisTemplate.getExpire(
                        key, TimeUnit.MILLISECONDS);

        assertThat(initialTtl).isPositive();

        for (int i = 0; i < 4; i++) {
            limiter.enforce(counters);
        }

        assertRejected(counters);

        assertThat(redisTemplate.opsForValue().get(key))
                .isEqualTo("5");

        assertThat(redisTemplate.getExpire(
                key, TimeUnit.MILLISECONDS))
                .isPositive()
                .isLessThanOrEqualTo(initialTtl);
    }

    @Test
    void upiPinCountsOnlyFailuresAndStartsTheFullBlockAtTheThreshold() {
        UUID owner = UUID.randomUUID();
        String key = keyFactory.upiPinKey(owner);
        var rule = new OtpRateLimitProperties.Rule(2, Duration.ofMinutes(15));

        assertThat(limiter.allowsUpiPinAttempt(owner, rule)).isTrue();
        assertThat(redisTemplate.hasKey(key)).isFalse();
        assertThat(limiter.recordUpiPinFailure(owner, rule)).isFalse();
        redisTemplate.expire(key, Duration.ofSeconds(30));
        assertThat(limiter.allowsUpiPinAttempt(owner, rule)).isTrue();
        assertThat(redisTemplate.opsForValue().get(key)).isEqualTo("1");
        assertThat(redisTemplate.getExpire(key, TimeUnit.SECONDS)).isBetween(1L, 30L);

        assertThat(limiter.recordUpiPinFailure(owner, rule)).isTrue();
        Long blockTtl = redisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(blockTtl).isGreaterThan(Duration.ofMinutes(14).toMillis());
        assertThat(limiter.allowsUpiPinAttempt(owner, rule)).isFalse();
        assertThat(redisTemplate.getExpire(key, TimeUnit.MILLISECONDS)).isPositive().isLessThanOrEqualTo(blockTtl);
        redisTemplate.expire(key, Duration.ZERO);
        assertThat(limiter.allowsUpiPinAttempt(owner, rule)).isTrue();

        redisTemplate.opsForValue().set(key, "malformed", Duration.ofSeconds(10));
        assertThatThrownBy(() -> limiter.allowsUpiPinAttempt(owner, rule))
                .isInstanceOfSatisfying(ApexBankException.class, failure -> {
                    assertThat(failure.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(failure.getErrorCode()).isEqualTo("UPI_PIN_UNAVAILABLE");
                });
        assertThat(redisTemplate.opsForValue().get(key)).isEqualTo("malformed");
    }

    @Test
    void allApplicableScopesMustPermitRequest() {

        String identity = UUID.randomUUID().toString();
        String ipScope = UUID.randomUUID().toString();

        var ipCounter = new OtpRateLimiter.Counter(
                OtpRateLimiter.Scope.PUBLIC_RECOVERY_IP,
                ipScope
        );

        for (int i = 0; i < 20; i++) {
            limiter.enforce(List.of(ipCounter));
        }

        var identityCounter = new OtpRateLimiter.Counter(
                OtpRateLimiter.Scope.PUBLIC_RECOVERY_IDENTITY,
                identity
        );

        assertRejected(List.of(identityCounter, ipCounter));

        assertThat(redisTemplate.hasKey(keyFactory.key(
                identityCounter.scope(),
                identityCounter.canonicalIdentifier()
        ))).isFalse();
    }

    @Test
    void permitsNewRequestsAfterWindowExpires()
            throws InterruptedException {

        var rule = new OtpRateLimitProperties.Rule(
                2, Duration.ofSeconds(1)
        );

        var properties = new OtpRateLimitProperties(
                "unused-test-key",
                rule, rule, rule, rule, rule,
                rule, rule, rule, rule, rule
        );

        var shortWindowLimiter = new OtpRateLimiter(
                redisTemplate,
                properties,
                keyFactory
        );

        var counter = new OtpRateLimiter.Counter(
                OtpRateLimiter.Scope.ISSUE_IDENTITY,
                UUID.randomUUID().toString()
        );

        List<OtpRateLimiter.Counter> counters =
                List.of(counter);

        String key = keyFactory.key(
                counter.scope(),
                counter.canonicalIdentifier()
        );

        shortWindowLimiter.enforce(counters);
        shortWindowLimiter.enforce(counters);

        assertThatThrownBy(() ->
                shortWindowLimiter.enforce(counters))
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> assertThat(
                                exception.getStatus())
                                .isEqualTo(
                                        HttpStatus.TOO_MANY_REQUESTS)
                );

        long deadline = System.nanoTime()
                + Duration.ofSeconds(5).toNanos();

        while (Boolean.TRUE.equals(redisTemplate.hasKey(key))
                && System.nanoTime() - deadline < 0) {
            Thread.sleep(25);
        }

        assertThat(redisTemplate.hasKey(key)).isFalse();

        shortWindowLimiter.enforce(counters);

        assertThat(redisTemplate.opsForValue().get(key))
                .isEqualTo("1");
    }

    @Test
    void concurrentRequestsCannotExceedThreshold()
            throws Exception {

        var counter = new OtpRateLimiter.Counter(
                OtpRateLimiter.Scope.ISSUE_IDENTITY,
                UUID.randomUUID().toString()
        );

        CountDownLatch start = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(8)) {

            List<Future<Boolean>> results = new ArrayList<>();

            for (int i = 0; i < 20; i++) {

                results.add(executor.submit(() -> {

                    start.await();

                    try {
                        limiter.enforce(List.of(counter));
                        return true;

                    } catch (ApexBankException exception) {

                        assertThat(exception.getStatus())
                                .isEqualTo(
                                        HttpStatus.TOO_MANY_REQUESTS);

                        return false;
                    }
                }));
            }

            start.countDown();

            int permitted = 0;

            for (Future<Boolean> result : results) {
                if (result.get(10, TimeUnit.SECONDS)) {
                    permitted++;
                }
            }

            assertThat(permitted).isEqualTo(5);
        }

        assertThat(redisTemplate.opsForValue().get(
                keyFactory.key(
                        counter.scope(),
                        counter.canonicalIdentifier())
        )).isEqualTo("5");
    }

    @Test
    void corruptedCounterFailsClosed() {

        var counter = new OtpRateLimiter.Counter(
                OtpRateLimiter.Scope.ISSUE_IDENTITY,
                UUID.randomUUID().toString()
        );

        String key = keyFactory.key(
                counter.scope(),
                counter.canonicalIdentifier()
        );

        redisTemplate.opsForValue().set(
                key, "invalid", Duration.ofMinutes(15)
        );

        assertUnavailable(List.of(counter));
    }

    @Test
    void counterWithoutExpirationFailsClosed() {

        var counter = new OtpRateLimiter.Counter(
                OtpRateLimiter.Scope.ISSUE_IDENTITY,
                UUID.randomUUID().toString()
        );

        String key = keyFactory.key(
                counter.scope(),
                counter.canonicalIdentifier()
        );

        redisTemplate.opsForValue().set(key, "1");

        assertUnavailable(List.of(counter));

        redisTemplate.delete(key);
    }

    @Test
    void redisTimeoutFailsClosed() throws Exception {

        var counter = new OtpRateLimiter.Counter(
                OtpRateLimiter.Scope.ISSUE_IDENTITY,
                UUID.randomUUID().toString()
        );

        try {
            var pause = rateLimitRedisContainer.execInContainer(
                    "redis-cli", "CLIENT",
                    "PAUSE", "15000", "ALL"
            );

            assertThat(pause.getExitCode()).isZero();
            assertThat(pause.getStdout().trim()).isEqualTo("OK");

            assertUnavailable(List.of(counter));

        } finally {

            var unpause = rateLimitRedisContainer.execInContainer(
                    "redis-cli", "CLIENT", "UNPAUSE"
            );

            assertThat(unpause.getExitCode()).isZero();
        }
    }

    @Test
    @Transactional
    void rejectsExecutionInsideDatabaseTransaction() {

        var counter = new OtpRateLimiter.Counter(
                OtpRateLimiter.Scope.ISSUE_IDENTITY,
                UUID.randomUUID().toString()
        );

        assertThatThrownBy(() ->
                limiter.enforce(List.of(counter)))
                .isInstanceOf(
                        IllegalTransactionStateException.class);
    }

    @Test
    void rejectsDuplicateCounters() {

        var counter = new OtpRateLimiter.Counter(
                OtpRateLimiter.Scope.ISSUE_IDENTITY,
                UUID.randomUUID().toString()
        );

        assertThatThrownBy(() ->
                limiter.enforce(List.of(counter, counter)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void assertRejected(
            List<OtpRateLimiter.Counter> counters
    ) {

        assertThatThrownBy(() -> limiter.enforce(counters))
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo("RATE_LIMIT_EXCEEDED");

                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            HttpStatus.TOO_MANY_REQUESTS);
                        }
                );
    }

    private void assertUnavailable(
            List<OtpRateLimiter.Counter> counters
    ) {

        assertThatThrownBy(() -> limiter.enforce(counters))
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo(
                                            "OTP_RATE_LIMIT_UNAVAILABLE");

                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            HttpStatus.SERVICE_UNAVAILABLE);
                        }
                );
    }
}
