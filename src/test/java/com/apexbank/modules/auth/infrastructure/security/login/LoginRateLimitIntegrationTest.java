package com.apexbank.modules.auth.infrastructure.security.login;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter;
import com.apexbank.modules.auth.application.login.LoginAbuseProtection;
import com.apexbank.modules.auth.application.login.LoginAbuseProtection.Outcome;
import com.apexbank.shared.exception.ApexBankException;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.protocol.CommandType;
import io.lettuce.core.protocol.RedisCommand;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {

        "apexbank.auth.otp.enabled=true",

        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",

        "apexbank.auth.login.enabled=true",

        "apexbank.auth.login.rate-limit.hmac-key="
                + "BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc=",

        "apexbank.auth.login.rate-limit.request-ip.max-attempts=30",
        "apexbank.auth.login.rate-limit.request-ip.window=5m",

        "apexbank.auth.login.rate-limit.request-identity.max-attempts=10",
        "apexbank.auth.login.rate-limit.request-identity.window=4m",

        "apexbank.auth.login.rate-limit.failure-ip.max-attempts=15",
        "apexbank.auth.login.rate-limit.failure-ip.window=10m",

        "apexbank.auth.login.rate-limit.failure-identity.max-attempts=5",
        "apexbank.auth.login.rate-limit.failure-identity.window=8m",

        "apexbank.auth.login.rate-limit.block-duration=20m"
})
@ActiveProfiles("test")
@TestPropertySource("/employee-security-test.properties")
@Import({
        TestcontainersConfiguration.class,
        LoginRateLimitIntegrationTest.RedisTestConfig.class
})
@DirtiesContext(
        classMode = DirtiesContext.ClassMode.AFTER_CLASS
)
class LoginRateLimitIntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class RedisTestConfig {

        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> loginRateLimitRedisContainer() {

            return new GenericContainer<>(
                    DockerImageName.parse(
                            "redis:7.4-alpine"
                    )
            ).withExposedPorts(6379);
        }
    }

    @Autowired
    private ApplicationContext context;

    @Autowired
    private LettuceConnectionFactory connectionFactory;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private LoginRateLimitKeyFactory keyFactory;

    @Autowired
    private LoginAbuseProtection abuseProtection;

    @Autowired
    private LoginRateLimitProperties properties;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private GenericContainer<?> loginRateLimitRedisContainer;

    private static final DefaultRedisScript<Long> LOGIN_SCRIPT =
            createLoginScript();

    private static DefaultRedisScript<Long> createLoginScript() {

        DefaultRedisScript<Long> script =
                new DefaultRedisScript<>();

        script.setLocation(
                new ClassPathResource(
                        "redis/login-rate-limit.lua"
                )
        );

        script.setResultType(Long.class);

        return script;
    }

    @Test
    void employeeAdmissionAndSettlementChargeBothPolicies() {
        String identity = "unknown-" + UUID.randomUUID();
        String ip = "192.0.2.211";
        var globalRequest = keyFactory.key(LoginRateLimitKeyFactory.Scope.REQUEST_IDENTITY, identity);
        var employeeRequest = keyFactory.key(LoginRateLimitKeyFactory.Scope.REQUEST_IDENTITY, identity, true);
        assertThat(employeeRequest).doesNotContain(identity).contains("{login-rl}");

        for (int i = 0; i < 3; i++) {
            var reservation = abuseProtection.admitEmployee(identity, ip);
            abuseProtection.settle(reservation, Outcome.CREDENTIALS_REJECTED);
        }

        assertThat(redisTemplate.opsForValue().get(globalRequest)).isEqualTo("3");
        assertThat(redisTemplate.opsForValue().get(employeeRequest)).isEqualTo("3");
        assertThatThrownBy(() -> abuseProtection.admitEmployee(identity, ip))
                .isInstanceOfSatisfying(ApexBankException.class, failure ->
                        assertThat(failure.getErrorCode()).isEqualTo("AUTHENTICATION_TEMPORARILY_BLOCKED"));
        assertThat(redisTemplate.opsForValue().get(globalRequest)).isEqualTo("3");

        var customerReservation = abuseProtection.admit(identity, ip);
        abuseProtection.settle(customerReservation, Outcome.CREDENTIALS_ACCEPTED);
        assertThat(redisTemplate.opsForValue().get(globalRequest)).isEqualTo("4");
        assertThat(redisTemplate.opsForValue().get(employeeRequest)).isEqualTo("3");
    }

    @Test
    void concurrentEmployeeAdmissionsCannotOverbookAndUnusedFailureCapacityIsReleased() throws Exception {
        String identity = "unknown-" + UUID.randomUUID();
        String ip = "192.0.2.212";
        var ready = new CountDownLatch(1);
        var attempts = new ArrayList<Future<LoginAbuseProtection.Reservation>>();

        try (var executor = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 8; i++) {
                attempts.add(executor.submit(() -> {
                    ready.await();
                    try {
                        return abuseProtection.admitEmployee(identity, ip);
                    } catch (ApexBankException failure) {
                        assertThat(failure.getErrorCode()).isEqualTo("RATE_LIMIT_EXCEEDED");
                        return null;
                    }
                }));
            }
            ready.countDown();
            var admitted = new ArrayList<LoginAbuseProtection.Reservation>();
            for (var attempt : attempts) {
                var reservation = attempt.get(10, TimeUnit.SECONDS);
                if (reservation != null) {
                    admitted.add(reservation);
                }
            }
            assertThat(admitted).hasSize(3);
            admitted.forEach(reservation -> abuseProtection.settle(reservation, Outcome.CREDENTIALS_ACCEPTED));
        }

        var next = abuseProtection.admitEmployee(identity, ip);
        abuseProtection.settle(next, Outcome.CREDENTIALS_ACCEPTED);
        assertThatThrownBy(() -> abuseProtection.settle(next, Outcome.CREDENTIALS_ACCEPTED))
                .isInstanceOfSatisfying(ApexBankException.class, failure ->
                        assertThat(failure.getErrorCode()).isEqualTo("LOGIN_RATE_LIMIT_UNAVAILABLE"));
    }

    @Test
    void globalExhaustionPreventsEmployeeAdmissionWithoutChargingEmployeeCounters() {
        String identity = "unknown-" + UUID.randomUUID();
        String ip = "192.0.2.214";
        var globalRequest = keyFactory.key(LoginRateLimitKeyFactory.Scope.REQUEST_IDENTITY, identity);
        var employeeRequest = keyFactory.key(LoginRateLimitKeyFactory.Scope.REQUEST_IDENTITY, identity, true);
        redisTemplate.opsForValue().set(globalRequest, "10", Duration.ofMinutes(4));

        assertThatThrownBy(() -> abuseProtection.admitEmployee(identity, ip))
                .isInstanceOfSatisfying(ApexBankException.class, failure ->
                        assertThat(failure.getErrorCode()).isEqualTo("RATE_LIMIT_EXCEEDED"));
        assertThat(redisTemplate.opsForValue().get(employeeRequest)).isNull();
    }

    @Test
    void invalidEmployeeStateCannotPartiallySettleGlobalReservation() {
        String identity = "unknown-" + UUID.randomUUID();
        String ip = "192.0.2.213";
        var globalFailure = keyFactory.key(LoginRateLimitKeyFactory.Scope.FAILURE_IDENTITY, identity);
        var employeeFailure = keyFactory.key(LoginRateLimitKeyFactory.Scope.FAILURE_IDENTITY, identity, true);
        var reservation = abuseProtection.admitEmployee(identity, ip);
        String before = redisTemplate.opsForValue().get(globalFailure);
        assertThat(before).endsWith(":1:0");
        redisTemplate.delete(employeeFailure);

        assertThatThrownBy(() -> abuseProtection.settle(reservation, Outcome.CREDENTIALS_ACCEPTED))
                .isInstanceOfSatisfying(ApexBankException.class, failure ->
                        assertThat(failure.getErrorCode()).isEqualTo("LOGIN_RATE_LIMIT_UNAVAILABLE"));
        assertThat(redisTemplate.opsForValue().get(globalFailure)).isEqualTo(before);
    }

    @Test
    void loginAndOtpShareOneReplayProtectionCustomizer() {

        assertThat(
                context.getBeansOfType(
                        LoginRateLimitKeyFactory.class
                )
        ).hasSize(1);

        assertThat(
                context.getBeansOfType(
                        OtpRateLimiter.class
                )
        ).hasSize(1);

        assertThat(
                context.getBeansOfType(
                        LettuceClientOptionsBuilderCustomizer.class
                )
        ).containsOnlyKeys("preventScriptReplay");

        assertThat(
                context.getBeansOfType(
                        LoginAbuseProtection.class
                )
        ).hasSize(1);
    }

    @Test
    void redisClientFiltersScriptCommandsFromReplay() {

        ClientOptions options = connectionFactory
                .getClientConfiguration()
                .getClientOptions()
                .orElseThrow();

        var replayFilter = options.getReplayFilter();

        assertThat(
                replayFilter.test(command(CommandType.EVAL))
        ).isTrue();

        assertThat(
                replayFilter.test(command(CommandType.EVALSHA))
        ).isTrue();

        assertThat(
                replayFilter.test(command(CommandType.GET))
        ).isFalse();

        assertThat(
                replayFilter.test(command(CommandType.PING))
        ).isFalse();
    }


    @Test
    void admissionReservesBothFailureScopes() {

        Attempt attempt = newAttempt(
                uniqueIp(),
                uniqueIdentity()
        );

        assertThat(admit(attempt)).isEqualTo(1L);

        assertThat(value(attempt, 0)).isEqualTo("1");
        assertThat(value(attempt, 1)).isEqualTo("1");

        assertThat(value(attempt, 2))
                .endsWith(":1:0");

        assertThat(value(attempt, 3))
                .endsWith(":1:0");

        assertThat(value(attempt, 6)).isNotNull();

        for (int index : new int[]{0, 1, 2, 3, 6}) {

            assertThat(ttl(attempt, index))
                    .isPositive()
                    .isLessThanOrEqualTo(60_000L);
        }
    }

    @Test
    void successfulSettlementPreservesEarlierFailures() {

        String ip = uniqueIp();
        String identity = uniqueIdentity();

        Attempt failed = newAttempt(ip, identity);
        Attempt successful = newAttempt(ip, identity);

        assertThat(admit(failed)).isEqualTo(1L);
        assertThat(settle(failed, "FAILURE"))
                .isEqualTo(1L);

        assertThat(admit(successful))
                .isEqualTo(1L);

        assertThat(value(successful, 2))
                .endsWith(":2:1");

        assertThat(value(successful, 3))
                .endsWith(":2:1");

        assertThat(settle(successful, "SUCCESS"))
                .isEqualTo(1L);

        assertThat(value(successful, 2))
                .endsWith(":1:1");

        assertThat(value(successful, 3))
                .endsWith(":1:1");

        assertThat(value(successful, 0))
                .isEqualTo("2");

        assertThat(value(successful, 1))
                .isEqualTo("2");

        assertThat(value(successful, 6)).isNull();
    }

    @Test
    void pendingReservationsCannotExceedFailureBudget() {

        String ip = uniqueIp();
        String identity = uniqueIdentity();

        Attempt first = newAttempt(ip, identity);
        Attempt second = newAttempt(ip, identity);
        Attempt third = newAttempt(ip, identity);

        assertThat(admit(first)).isEqualTo(1L);
        assertThat(admit(second)).isEqualTo(1L);

        // Identity failure budget is two.
        assertThat(admit(third)).isEqualTo(0L);

        assertThat(value(third, 3))
                .endsWith(":2:0");

        // Pending reservations alone do not create blocks.
        assertThat(value(third, 5)).isNull();

        assertThat(value(third, 0))
                .isEqualTo("2");

        assertThat(value(third, 6)).isNull();

        assertThat(settle(first, "SUCCESS"))
                .isEqualTo(1L);

        // Releasing one reservation restores capacity.
        assertThat(admit(third)).isEqualTo(1L);

        assertThat(value(third, 3))
                .endsWith(":2:0");
    }

    @Test
    void duplicateSettlementCannotReleaseCapacityTwice() {

        Attempt attempt = newAttempt(
                uniqueIp(),
                uniqueIdentity()
        );

        assertThat(admit(attempt)).isEqualTo(1L);

        assertThat(settle(attempt, "SUCCESS"))
                .isEqualTo(1L);

        assertThat(settle(attempt, "SUCCESS"))
                .isEqualTo(-2L);

        assertThat(settle(attempt, "FAILURE"))
                .isEqualTo(-2L);

        assertThat(value(attempt, 2))
                .endsWith(":0:0");

        assertThat(value(attempt, 3))
                .endsWith(":0:0");
    }

    @Test
    void duplicateAdmissionCannotReserveCapacityTwice() {

        Attempt attempt = newAttempt(
                uniqueIp(),
                uniqueIdentity()
        );

        assertThat(admit(attempt)).isEqualTo(1L);
        assertThat(admit(attempt)).isEqualTo(-1L);

        assertThat(value(attempt, 0))
                .isEqualTo("1");

        assertThat(value(attempt, 3))
                .endsWith(":1:0");
    }

    @Test
    void identityFailureThresholdCreatesTemporaryBlock() {

        String ip = uniqueIp();
        String identity = uniqueIdentity();

        Attempt first = newAttempt(ip, identity);
        Attempt second = newAttempt(ip, identity);

        assertThat(admit(first)).isEqualTo(1L);
        assertThat(settle(first, "FAILURE"))
                .isEqualTo(1L);

        assertThat(admit(second)).isEqualTo(1L);
        assertThat(settle(second, "FAILURE"))
                .isEqualTo(1L);

        assertThat(value(second, 5)).isEqualTo("1");
        assertThat(value(second, 3)).isNull();

        assertThat(value(second, 4)).isNull();

        long blockTtl = ttl(second, 5);

        Attempt anotherIp = newAttempt(
                uniqueIp(),
                identity
        );

        assertThat(admit(anotherIp)).isEqualTo(2L);

        assertThat(value(anotherIp, 0)).isNull();

        assertThat(ttl(second, 5))
                .isPositive()
                .isLessThanOrEqualTo(blockTtl);
    }

    @Test
    void ipFailureBudgetAppliesAcrossDifferentIdentities() {

        String ip = uniqueIp();

        for (int index = 0; index < 3; index++) {

            Attempt attempt = newAttempt(
                    ip,
                    uniqueIdentity()
            );

            assertThat(admit(attempt))
                    .isEqualTo(1L);

            assertThat(settle(attempt, "FAILURE"))
                    .isEqualTo(1L);
        }

        Attempt next = newAttempt(
                ip,
                uniqueIdentity()
        );

        assertThat(value(next, 4)).isEqualTo("1");
        assertThat(value(next, 2)).isNull();

        assertThat(admit(next)).isEqualTo(2L);

        assertThat(value(next, 1)).isNull();
        assertThat(value(next, 3)).isNull();
    }

    @Test
    void successfulPasswordsStillConsumeRequestQuota() {

        String ip = uniqueIp();
        String identity = uniqueIdentity();

        // Request identity quota is ten.
        for (int index = 0; index < 10; index++) {

            Attempt attempt = newAttempt(ip, identity);

            assertThat(admit(attempt))
                    .isEqualTo(1L);

            assertThat(settle(attempt, "SUCCESS"))
                    .isEqualTo(1L);
        }

        Attempt denied = newAttempt(ip, identity);

        assertThat(admit(denied)).isEqualTo(0L);

        assertThat(value(denied, 1))
                .isEqualTo("10");

        assertThat(value(denied, 3))
                .endsWith(":0:0");

        assertThat(value(denied, 5)).isNull();
        assertThat(value(denied, 6)).isNull();
    }

    @Test
    void settlementAndAdmissionDoNotRenewExistingWindows() {

        String ip = uniqueIp();
        String identity = uniqueIdentity();

        Attempt first = newAttempt(ip, identity);

        assertThat(admit(first)).isEqualTo(1L);

        long requestTtl = ttl(first, 1);
        long failureTtl = ttl(first, 3);

        assertThat(settle(first, "SUCCESS"))
                .isEqualTo(1L);

        Attempt second = newAttempt(ip, identity);

        assertThat(admit(second)).isEqualTo(1L);

        assertThat(ttl(second, 1))
                .isPositive()
                .isLessThanOrEqualTo(requestTtl);

        assertThat(ttl(second, 3))
                .isPositive()
                .isLessThanOrEqualTo(failureTtl);

        assertThat(ttl(second, 6))
                .isPositive()
                .isLessThanOrEqualTo(ttl(second, 3) + 50L);
    }

    @Test
    void corruptStateRejectsAdmissionWithoutUpdatingOtherScopes() {

        Attempt attempt = newAttempt(
                uniqueIp(),
                uniqueIdentity()
        );

        redisTemplate.opsForValue().set(
                attempt.keys().get(3),
                "corrupted",
                Duration.ofMinutes(1)
        );

        assertThat(admit(attempt)).isEqualTo(-1L);

        assertThat(value(attempt, 0)).isNull();
        assertThat(value(attempt, 1)).isNull();
        assertThat(value(attempt, 2)).isNull();
        assertThat(value(attempt, 6)).isNull();
    }

    @Test
    void persistentCounterWithoutTtlIsRejected() {

        Attempt attempt = newAttempt(
                uniqueIp(),
                uniqueIdentity()
        );

        String requestKey = attempt.keys().get(0);

        try {

            redisTemplate.opsForValue().set(
                    requestKey,
                    "1"
            );

            assertThat(admit(attempt)).isEqualTo(-1L);

            assertThat(value(attempt, 0))
                    .isEqualTo("1");

            assertThat(value(attempt, 1)).isNull();
            assertThat(value(attempt, 6)).isNull();

        } finally {

            redisTemplate.delete(requestKey);
        }
    }

    @Test
    void staleReservationCannotChangeNewFailureGeneration() {

        String ip = uniqueIp();
        String identity = uniqueIdentity();

        Attempt oldAttempt = newAttempt(ip, identity);

        assertThat(admit(oldAttempt)).isEqualTo(1L);

        String oldState = value(oldAttempt, 3);

        // Simulate loss or expiration of the old failure
        // window while retaining its reservation.
        redisTemplate.delete(
                oldAttempt.keys().get(3)
        );

        Attempt newAttempt = newAttempt(ip, identity);

        assertThat(admit(newAttempt)).isEqualTo(1L);

        String newState = value(newAttempt, 3);

        assertThat(newState)
                .isNotEqualTo(oldState)
                .endsWith(":1:0");

        String ipState = value(newAttempt, 2);

        assertThat(settle(oldAttempt, "SUCCESS"))
                .isEqualTo(-2L);

        assertThat(settle(oldAttempt, "FAILURE"))
                .isEqualTo(-2L);

        assertThat(value(newAttempt, 3))
                .isEqualTo(newState);

        assertThat(value(newAttempt, 2))
                .isEqualTo(ipState);
    }

    @Test
    void reservationCannotSettleDifferentIdentity() {

        String ip = uniqueIp();

        Attempt first = newAttempt(
                ip,
                uniqueIdentity()
        );

        Attempt second = newAttempt(
                ip,
                uniqueIdentity()
        );

        assertThat(admit(first)).isEqualTo(1L);
        assertThat(admit(second)).isEqualTo(1L);

        List<String> forgedKeys =
                new java.util.ArrayList<>(second.keys());

        forgedKeys.set(
                6,
                first.keys().get(6)
        );

        Attempt mismatched = new Attempt(
                List.copyOf(forgedKeys)
        );

        assertThat(settle(mismatched, "SUCCESS"))
                .isEqualTo(-2L);

        assertThat(value(first, 3))
                .endsWith(":1:0");

        assertThat(value(second, 3))
                .endsWith(":1:0");

        assertThat(value(first, 6)).isNotNull();
        assertThat(value(second, 6)).isNotNull();
    }

    @Test
    void temporaryBlockExpiresWithoutAutomaticallyReblocking()
            throws InterruptedException {

        String ip = uniqueIp();
        String identity = uniqueIdentity();

        Attempt first = newAttempt(ip, identity);
        Attempt second = newAttempt(ip, identity);

        assertThat(admit(first)).isEqualTo(1L);
        assertThat(settle(first, "FAILURE", "1000"))
                .isEqualTo(1L);

        assertThat(admit(second)).isEqualTo(1L);
        assertThat(settle(second, "FAILURE", "1000"))
                .isEqualTo(1L);

        String blockKey = second.keys().get(5);

        assertThat(value(second, 5)).isEqualTo("1");

        long deadline = System.nanoTime()
                + Duration.ofSeconds(5).toNanos();

        while (Boolean.TRUE.equals(
                redisTemplate.hasKey(blockKey))
                && System.nanoTime() - deadline < 0) {

            Thread.sleep(25);
        }

        assertThat(redisTemplate.hasKey(blockKey))
                .isFalse();

        Attempt next = newAttempt(ip, identity);

        assertThat(admit(next)).isEqualTo(1L);

        assertThat(value(next, 3))
                .endsWith(":1:0");

        assertThat(value(next, 5)).isNull();
    }

    @Test
    void adapterAdmitsAndSettlesAcceptedCredentials() {

        String ip = uniqueIp();
        String identity = uniqueIdentity();

        var reservation =
                abuseProtection.admit(identity, ip);

        assertThat(reservation).isNotNull();

        assertThat(reservation.toString())
                .isEqualTo("LoginReservation[REDACTED]");

        String failureKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.FAILURE_IDENTITY,
                identity
        );

        assertThat(redisTemplate.opsForValue()
                .get(failureKey))
                .endsWith(":1:0");

        abuseProtection.settle(
                reservation,
                Outcome.CREDENTIALS_ACCEPTED
        );

        assertThat(redisTemplate.opsForValue()
                .get(failureKey))
                .endsWith(":0:0");
    }

    @Test
    void adapterMapsTemporaryIdentityBlockToHttp429() {

        String ip = uniqueIp();
        String identity = uniqueIdentity();

        // The configured test identity failure threshold is five.
        for (int index = 0; index < 5; index++) {

            var reservation =
                    abuseProtection.admit(identity, ip);

            abuseProtection.settle(
                    reservation,
                    Outcome.CREDENTIALS_REJECTED
            );
        }

        assertLoginError(

                () -> abuseProtection.admit(
                        identity,
                        uniqueIp()
                ),

                "AUTHENTICATION_TEMPORARILY_BLOCKED",

                HttpStatus.TOO_MANY_REQUESTS
        );
    }

    @Test
    void adapterMapsPendingBudgetExhaustionToHttp429() {

        String ip = uniqueIp();
        String identity = uniqueIdentity();

        List<LoginAbuseProtection.Reservation> reservations =
                new java.util.ArrayList<>();

        for (int index = 0; index < 5; index++) {

            reservations.add(
                    abuseProtection.admit(identity, ip)
            );
        }

        assertLoginError(

                () -> abuseProtection.admit(identity, ip),

                "RATE_LIMIT_EXCEEDED",

                HttpStatus.TOO_MANY_REQUESTS
        );

        String blockKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.BLOCK_IDENTITY,
                identity
        );

        assertThat(redisTemplate.hasKey(blockKey))
                .isFalse();

        abuseProtection.settle(
                reservations.getFirst(),
                Outcome.CREDENTIALS_ACCEPTED
        );

        var replacement =
                abuseProtection.admit(identity, ip);

        assertThat(replacement).isNotNull();
    }

    @Test
    void adapterEnforcesConfiguredRequestThreshold() {

        String ip = uniqueIp();
        String identity = uniqueIdentity();

        // Test identity request quota is ten.
        for (int index = 0; index < 10; index++) {

            var reservation =
                    abuseProtection.admit(identity, ip);

            abuseProtection.settle(
                    reservation,
                    Outcome.CREDENTIALS_ACCEPTED
            );
        }

        assertLoginError(

                () -> abuseProtection.admit(identity, ip),

                "RATE_LIMIT_EXCEEDED",

                HttpStatus.TOO_MANY_REQUESTS
        );
    }

    @Test
    void adapterRejectsRepeatedSettlement() {

        var reservation = abuseProtection.admit(
                uniqueIdentity(),
                uniqueIp()
        );

        abuseProtection.settle(
                reservation,
                Outcome.CREDENTIALS_ACCEPTED
        );

        assertLoginError(

                () -> abuseProtection.settle(
                        reservation,
                        Outcome.CREDENTIALS_ACCEPTED
                ),

                "LOGIN_RATE_LIMIT_UNAVAILABLE",

                HttpStatus.SERVICE_UNAVAILABLE
        );
    }

    @Test
    void adapterFailsClosedWhenFailureStateIsCorrupted() {

        String ip = uniqueIp();
        String identity = uniqueIdentity();

        String failureKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.FAILURE_IDENTITY,
                identity
        );

        redisTemplate.opsForValue().set(

                failureKey,

                "invalid",

                Duration.ofMinutes(1)
        );

        assertLoginError(

                () -> abuseProtection.admit(identity, ip),

                "LOGIN_RATE_LIMIT_UNAVAILABLE",

                HttpStatus.SERVICE_UNAVAILABLE
        );

        String requestKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.REQUEST_IP,
                ip
        );

        assertThat(redisTemplate.hasKey(requestKey))
                .isFalse();
    }

    @Test
    void adapterFailsClosedWhenReservationStateDisappears() {

        String ip = uniqueIp();
        String identity = uniqueIdentity();

        var reservation =
                abuseProtection.admit(identity, ip);

        String failureKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.FAILURE_IDENTITY,
                identity
        );

        redisTemplate.delete(failureKey);

        assertLoginError(

                () -> abuseProtection.settle(
                        reservation,
                        Outcome.CREDENTIALS_ACCEPTED
                ),

                "LOGIN_RATE_LIMIT_UNAVAILABLE",

                HttpStatus.SERVICE_UNAVAILABLE
        );
    }

    @Test
    void equivalentIpv6RepresentationsShareOneBudget() {

        String firstIp = "2001:db8::123";

        String secondIp =
                "2001:0db8:0:0:0:0:0:0123";

        var first = abuseProtection.admit(
                uniqueIdentity(),
                firstIp
        );

        var second = abuseProtection.admit(
                uniqueIdentity(),
                secondIp
        );

        String canonicalIp = java.net.InetAddress
                .ofLiteral(firstIp)
                .getHostAddress();

        String requestKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.REQUEST_IP,
                canonicalIp
        );

        assertThat(redisTemplate.opsForValue()
                .get(requestKey))
                .isEqualTo("2");

        abuseProtection.settle(
                first,
                Outcome.CREDENTIALS_ACCEPTED
        );

        abuseProtection.settle(
                second,
                Outcome.CREDENTIALS_ACCEPTED
        );
    }

    @Test
    void adapterRejectsInvalidTrustedClientIp() {

        String identity = uniqueIdentity();

        for (String invalidIp : List.of(
                "",
                "localhost",
                "not-an-ip",
                "0.0.0.0",
                "::",
                "224.0.0.1",
                "fe80::1%eth0"
        )) {

            assertLoginError(

                    () -> abuseProtection.admit(
                            identity,
                            invalidIp
                    ),

                    "LOGIN_RATE_LIMIT_UNAVAILABLE",

                    HttpStatus.SERVICE_UNAVAILABLE
            );
        }

        String requestKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.REQUEST_IDENTITY,
                identity
        );

        assertThat(redisTemplate.hasKey(requestKey))
                .isFalse();
    }

    @Test
    void adapterRejectsForeignReservation() {

        LoginAbuseProtection.Reservation foreign =
                new LoginAbuseProtection.Reservation() {
                };

        assertThatThrownBy(() ->
                abuseProtection.settle(
                        foreign,
                        Outcome.CREDENTIALS_ACCEPTED
                ))
                .isInstanceOf(
                        IllegalArgumentException.class
                );
    }

    @Test
    void adapterRequiresAlreadyNormalizedLoginIdentity() {

        String ip = uniqueIp();

        assertThatThrownBy(() ->
                abuseProtection.admit(
                        "  customer123  ",
                        ip
                ))
                .isInstanceOf(
                        IllegalArgumentException.class
                );

        String requestKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.REQUEST_IP,
                ip
        );

        assertThat(redisTemplate.hasKey(requestKey))
                .isFalse();
    }

    @Test
    void concurrentAdmissionsCannotExceedIdentityFailureBudget()
            throws Exception {

        String identity = uniqueIdentity();

        LoginAbuseProtection secondLimiter =
                new LoginRateLimiter(
                        redisTemplate,
                        properties,
                        keyFactory
                );

        List<Boolean> results = runConcurrently(
                20,
                index -> {

                    LoginAbuseProtection limiter =
                            index % 2 == 0
                                    ? abuseProtection
                                    : secondLimiter;

                    return tryAdmission(
                            limiter,
                            identity,
                            uniqueIp()
                    );
                }
        );

        assertThat(results.stream()
                .filter(Boolean::booleanValue)
                .count())
                .isEqualTo(5L);

        String failureKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.FAILURE_IDENTITY,
                identity
        );

        assertThat(redisTemplate.opsForValue()
                .get(failureKey))
                .endsWith(":5:0");

        String requestKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.REQUEST_IDENTITY,
                identity
        );

        assertThat(redisTemplate.opsForValue()
                .get(requestKey))
                .isEqualTo("5");

        String blockKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.BLOCK_IDENTITY,
                identity
        );

        assertThat(redisTemplate.hasKey(blockKey))
                .isFalse();
    }

    @Test
    void concurrentAdmissionsCannotExceedIpFailureBudget()
            throws Exception {

        String ip = uniqueIp();

        LoginAbuseProtection secondLimiter =
                new LoginRateLimiter(
                        redisTemplate,
                        properties,
                        keyFactory
                );

        List<Boolean> results = runConcurrently(
                30,
                index -> {

                    LoginAbuseProtection limiter =
                            index % 2 == 0
                                    ? abuseProtection
                                    : secondLimiter;

                    return tryAdmission(
                            limiter,
                            uniqueIdentity(),
                            ip
                    );
                }
        );

        assertThat(results.stream()
                .filter(Boolean::booleanValue)
                .count())
                .isEqualTo(15L);

        String failureKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.FAILURE_IP,
                ip
        );

        assertThat(redisTemplate.opsForValue()
                .get(failureKey))
                .endsWith(":15:0");

        String requestKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.REQUEST_IP,
                ip
        );

        assertThat(redisTemplate.opsForValue()
                .get(requestKey))
                .isEqualTo("15");

        String blockKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.BLOCK_IP,
                ip
        );

        assertThat(redisTemplate.hasKey(blockKey))
                .isFalse();
    }

    @Test
    void concurrentSuccessfulSettlementsDoNotEraseFailures()
            throws Exception {

        String identity = uniqueIdentity();
        String ip = uniqueIp();

        List<LoginAbuseProtection.Reservation> reservations =
                new ArrayList<>();

        for (int index = 0; index < 5; index++) {

            reservations.add(
                    abuseProtection.admit(identity, ip)
            );
        }

        List<Boolean> results = runConcurrently(
                5,
                index -> {

                    Outcome outcome = index < 2
                            ? Outcome.CREDENTIALS_ACCEPTED
                            : Outcome.CREDENTIALS_REJECTED;

                    abuseProtection.settle(
                            reservations.get(index),
                            outcome
                    );

                    return true;
                }
        );

        assertThat(results)
                .containsOnly(true)
                .hasSize(5);

        String identityFailureKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.FAILURE_IDENTITY,
                identity
        );

        String ipFailureKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.FAILURE_IP,
                ip
        );

        assertThat(redisTemplate.opsForValue()
                .get(identityFailureKey))
                .endsWith(":3:3");

        assertThat(redisTemplate.opsForValue()
                .get(ipFailureKey))
                .endsWith(":3:3");

        // Only two additional failures are permitted.
        for (int index = 0; index < 2; index++) {

            var reservation =
                    abuseProtection.admit(identity, ip);

            abuseProtection.settle(
                    reservation,
                    Outcome.CREDENTIALS_REJECTED
            );
        }

        assertLoginError(

                () -> abuseProtection.admit(identity, ip),

                "AUTHENTICATION_TEMPORARILY_BLOCKED",

                HttpStatus.TOO_MANY_REQUESTS
        );

        assertThat(redisTemplate.opsForValue()
                .get(ipFailureKey))
                .endsWith(":5:5");

        assertThat(redisTemplate.hasKey(identityFailureKey))
                .isFalse();
    }

    @Test
    void concurrentDuplicateSettlementSucceedsOnlyOnce()
            throws Exception {

        String identity = uniqueIdentity();
        String ip = uniqueIp();

        var reservation =
                abuseProtection.admit(identity, ip);

        List<Boolean> results = runConcurrently(
                2,
                index -> {

                    try {

                        abuseProtection.settle(
                                reservation,
                                Outcome.CREDENTIALS_ACCEPTED
                        );

                        return true;

                    } catch (ApexBankException exception) {

                        assertThat(exception.getErrorCode())
                                .isEqualTo(
                                        "LOGIN_RATE_LIMIT_UNAVAILABLE"
                                );

                        assertThat(exception.getStatus())
                                .isEqualTo(
                                        HttpStatus.SERVICE_UNAVAILABLE
                                );

                        return false;
                    }
                }
        );

        assertThat(results)
                .containsExactlyInAnyOrder(
                        true,
                        false
                );

        String failureKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.FAILURE_IDENTITY,
                identity
        );

        assertThat(redisTemplate.opsForValue()
                .get(failureKey))
                .endsWith(":0:0");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void expiredReservationCannotModifyEitherCurrentFailureWindow(
            boolean identityExpiresFirst
    ) throws InterruptedException {

        var requestRule =
                new LoginRateLimitProperties.Rule(
                        30,
                        Duration.ofMinutes(1)
                );

        var shortFailureRule =
                new LoginRateLimitProperties.Rule(
                        3,
                        Duration.ofSeconds(3)
                );

        var longFailureRule =
                new LoginRateLimitProperties.Rule(
                        3,
                        Duration.ofSeconds(30)
                );

        var shortWindowProperties =
                new LoginRateLimitProperties(

                        properties.hmacKey(),

                        requestRule,
                        requestRule,

                        identityExpiresFirst
                                ? longFailureRule
                                : shortFailureRule,

                        identityExpiresFirst
                                ? shortFailureRule
                                : longFailureRule,

                        Duration.ofSeconds(5)
                );

        LoginAbuseProtection shortWindowLimiter =
                new LoginRateLimiter(
                        redisTemplate,
                        shortWindowProperties,
                        keyFactory
                );

        String identity = uniqueIdentity();
        String ip = uniqueIp();

        String identityFailureKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.FAILURE_IDENTITY,
                identity
        );

        String ipFailureKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.FAILURE_IP,
                ip
        );

        String shortKey = identityExpiresFirst
                ? identityFailureKey
                : ipFailureKey;

        String longKey = identityExpiresFirst
                ? ipFailureKey
                : identityFailureKey;

        var expiredReservation =
                shortWindowLimiter.admit(identity, ip);

        String oldShortState =
                redisTemplate.opsForValue().get(shortKey);

        assertThat(oldShortState)
                .endsWith(":1:0");

        awaitKeyExpiration(shortKey);

        // The independently configured longer window
        // must still contain its reserved capacity.
        assertThat(redisTemplate.opsForValue()
                .get(longKey))
                .endsWith(":1:0");

        var currentReservation =
                shortWindowLimiter.admit(identity, ip);

        String currentShortState =
                redisTemplate.opsForValue().get(shortKey);

        String currentLongState =
                redisTemplate.opsForValue().get(longKey);

        assertThat(currentShortState)
                .isNotEqualTo(oldShortState)
                .endsWith(":1:0");

        assertThat(currentLongState)
                .endsWith(":2:0");

        assertLoginError(

                () -> shortWindowLimiter.settle(
                        expiredReservation,
                        Outcome.CREDENTIALS_ACCEPTED
                ),

                "LOGIN_RATE_LIMIT_UNAVAILABLE",

                HttpStatus.SERVICE_UNAVAILABLE
        );

        assertLoginError(

                () -> shortWindowLimiter.settle(
                        expiredReservation,
                        Outcome.CREDENTIALS_REJECTED
                ),

                "LOGIN_RATE_LIMIT_UNAVAILABLE",

                HttpStatus.SERVICE_UNAVAILABLE
        );

        assertThat(redisTemplate.opsForValue()
                .get(shortKey))
                .isEqualTo(currentShortState);

        assertThat(redisTemplate.opsForValue()
                .get(longKey))
                .isEqualTo(currentLongState);

        shortWindowLimiter.settle(
                currentReservation,
                Outcome.CREDENTIALS_ACCEPTED
        );

        assertThat(redisTemplate.opsForValue()
                .get(shortKey))
                .endsWith(":0:0");

        assertThat(redisTemplate.opsForValue()
                .get(longKey))
                .endsWith(":1:0");
    }

    @Test
    void redisTimeoutFailsClosedDuringAdmissionAndSettlement()
            throws Exception {

        var existingReservation =
                abuseProtection.admit(
                        uniqueIdentity(),
                        uniqueIp()
                );

        String nextIdentity = uniqueIdentity();
        String nextIp = uniqueIp();

        try {

            var pause =
                    loginRateLimitRedisContainer.execInContainer(

                            "redis-cli",

                            "CLIENT",

                            "PAUSE",

                            "15000",

                            "ALL"
                    );

            assertThat(pause.getExitCode())
                    .isZero();

            assertThat(pause.getStdout().trim())
                    .isEqualTo("OK");

            assertLoginError(

                    () -> abuseProtection.admit(
                            nextIdentity,
                            nextIp
                    ),

                    "LOGIN_RATE_LIMIT_UNAVAILABLE",

                    HttpStatus.SERVICE_UNAVAILABLE
            );

            assertLoginError(

                    () -> abuseProtection.settle(
                            existingReservation,
                            Outcome.CREDENTIALS_ACCEPTED
                    ),

                    "LOGIN_RATE_LIMIT_UNAVAILABLE",

                    HttpStatus.SERVICE_UNAVAILABLE
            );

        } finally {

            var unpause =
                    loginRateLimitRedisContainer.execInContainer(

                            "redis-cli",

                            "CLIENT",

                            "UNPAUSE"
                    );

            assertThat(unpause.getExitCode())
                    .isZero();
        }
    }


    @Test
    @Transactional
    void admissionCannotRunInsideDatabaseTransaction() {

        String identity = uniqueIdentity();
        String ip = uniqueIp();

        assertThatThrownBy(() ->
                abuseProtection.admit(
                        identity,
                        ip
                ))
                .isInstanceOf(
                        IllegalTransactionStateException.class
                );

        String requestKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.REQUEST_IDENTITY,
                identity
        );

        assertThat(redisTemplate.hasKey(requestKey))
                .isFalse();
    }

    @Test
    void settlementCannotRunInsideDatabaseTransaction() {

        String identity = uniqueIdentity();
        String ip = uniqueIp();

        var reservation =
                abuseProtection.admit(identity, ip);

        String failureKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.FAILURE_IDENTITY,
                identity
        );

        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status ->
                        abuseProtection.settle(
                                reservation,
                                Outcome.CREDENTIALS_ACCEPTED
                        )
                ))
                .isInstanceOf(
                        IllegalTransactionStateException.class
                );

        assertThat(redisTemplate.opsForValue()
                .get(failureKey))
                .endsWith(":1:0");

        // The rejected transactional call must not
        // have consumed the reservation.
        abuseProtection.settle(
                reservation,
                Outcome.CREDENTIALS_ACCEPTED
        );

        assertThat(redisTemplate.opsForValue()
                .get(failureKey))
                .endsWith(":0:0");
    }

    private record Attempt(List<String> keys) {

        @Override
        public String toString() {

            return "Attempt[REDACTED]";
        }
    }

    private Attempt newAttempt(
            String ip,
            String identity
    ) {

        return new Attempt(List.of(

                keyFactory.key(
                        LoginRateLimitKeyFactory.Scope.REQUEST_IP,
                        ip
                ),

                keyFactory.key(
                        LoginRateLimitKeyFactory.Scope.REQUEST_IDENTITY,
                        identity
                ),

                keyFactory.key(
                        LoginRateLimitKeyFactory.Scope.FAILURE_IP,
                        ip
                ),

                keyFactory.key(
                        LoginRateLimitKeyFactory.Scope.FAILURE_IDENTITY,
                        identity
                ),

                keyFactory.key(
                        LoginRateLimitKeyFactory.Scope.BLOCK_IP,
                        ip
                ),

                keyFactory.key(
                        LoginRateLimitKeyFactory.Scope.BLOCK_IDENTITY,
                        identity
                ),

                keyFactory.key(
                        LoginRateLimitKeyFactory.Scope.RESERVATION,
                        UUID.randomUUID().toString()
                )
        ));
    }

    private Long admit(Attempt attempt) {

        return execute(
                attempt,
                "ADMIT",
                "5000"
        );
    }

    private Long settle(
            Attempt attempt,
            String operation
    ) {

        return settle(
                attempt,
                operation,
                "5000"
        );
    }

    private Long settle(
            Attempt attempt,
            String operation,
            String blockDuration
    ) {

        return execute(
                attempt,
                operation,
                blockDuration
        );
    }

    private Long execute(
            Attempt attempt,
            String operation,
            String blockDuration
    ) {

        return redisTemplate.execute(

                LOGIN_SCRIPT,

                attempt.keys(),

                operation,

                // Request IP: 30 per minute.
                "30",
                "60000",

                // Request identity: 10 per minute.
                "10",
                "60000",

                // Failure IP: 3 per minute.
                "3",
                "60000",

                // Failure identity: 2 per minute.
                "2",
                "60000",

                blockDuration
        );
    }

    private String value(
            Attempt attempt,
            int index
    ) {

        return redisTemplate.opsForValue().get(
                attempt.keys().get(index)
        );
    }

    private long ttl(
            Attempt attempt,
            int index
    ) {

        return redisTemplate.getExpire(
                attempt.keys().get(index),
                TimeUnit.MILLISECONDS
        );
    }

    private static String uniqueIdentity() {

        return "customer-" + UUID.randomUUID();
    }

    private static String uniqueIp() {

        String hex = UUID.randomUUID()
                .toString()
                .replace("-", "");

        StringBuilder address =
                new StringBuilder("2001:db8");

        for (int index = 0; index < 24; index += 4) {

            address.append(':')
                    .append(
                            hex,
                            index,
                            index + 4
                    );
        }

        return java.net.InetAddress
                .ofLiteral(address.toString())
                .getHostAddress();
    }

    private static RedisCommand<?, ?, ?> command(
            CommandType type
    ) {

        RedisCommand<?, ?, ?> command =
                mock(RedisCommand.class);

        when(command.getType()).thenReturn(type);

        return command;
    }

    private static void assertLoginError(
            Runnable operation,
            String expectedCode,
            HttpStatus expectedStatus
    ) {

        assertThatThrownBy(operation::run)

                .isInstanceOfSatisfying(

                        ApexBankException.class,

                        exception -> {

                            assertThat(exception.getErrorCode())
                                    .isEqualTo(expectedCode);

                            assertThat(exception.getStatus())
                                    .isEqualTo(expectedStatus);

                            assertThat(exception.getCause())
                                    .isNull();

                            assertThat(exception.getDetails())
                                    .isNull();
                        }
                );
    }

    private static boolean tryAdmission(
            LoginAbuseProtection limiter,
            String identity,
            String ip
    ) {

        try {

            Objects.requireNonNull(
                    limiter.admit(identity, ip)
            );

            return true;

        } catch (ApexBankException exception) {

            assertThat(exception.getErrorCode())
                    .isEqualTo("RATE_LIMIT_EXCEEDED");

            assertThat(exception.getStatus())
                    .isEqualTo(
                            HttpStatus.TOO_MANY_REQUESTS
                    );

            return false;
        }
    }

    private static <T> List<T> runConcurrently(
            int count,
            IntFunction<T> operation
    ) throws Exception {

        CountDownLatch start =
                new CountDownLatch(1);

        try (var executor =
                     Executors.newFixedThreadPool(
                             Math.min(count, 8)
                     )) {

            List<Future<T>> futures =
                    new ArrayList<>();

            for (int index = 0; index < count; index++) {

                int attemptIndex = index;

                futures.add(
                        executor.submit(() -> {

                            start.await();

                            return operation.apply(
                                    attemptIndex
                            );
                        })
                );
            }

            start.countDown();

            List<T> results =
                    new ArrayList<>();

            for (Future<T> future : futures) {

                results.add(
                        future.get(
                                15,
                                TimeUnit.SECONDS
                        )
                );
            }

            return results;
        }
    }

    private void awaitKeyExpiration(String key)
            throws InterruptedException {

        long deadline = System.nanoTime()
                + Duration.ofSeconds(10).toNanos();

        while (Boolean.TRUE.equals(
                redisTemplate.hasKey(key))
                && System.nanoTime() - deadline < 0) {

            Thread.sleep(25);
        }

        assertThat(redisTemplate.hasKey(key))
                .isFalse();
    }
}
