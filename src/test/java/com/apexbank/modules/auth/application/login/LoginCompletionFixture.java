package com.apexbank.modules.auth.application.login;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {
        "apexbank.auth.login.enabled=true",
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.jwt.enabled=true",
        "apexbank.auth.otp.http-enabled=false",
        "apexbank.auth.otp.hmac-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "apexbank.auth.jwt.access-signing-key=AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=",
        "apexbank.auth.jwt.refresh-signing-key=QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVpbXF1eX2A=",
        "apexbank.auth.login.rate-limit.hmac-key=BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc=",
        "apexbank.auth.login.rate-limit.request-ip.max-attempts=30",
        "apexbank.auth.login.rate-limit.request-ip.window=5m",
        "apexbank.auth.login.rate-limit.request-identity.max-attempts=10",
        "apexbank.auth.login.rate-limit.request-identity.window=4m",
        "apexbank.auth.login.rate-limit.failure-ip.max-attempts=15",
        "apexbank.auth.login.rate-limit.failure-ip.window=10m",
        "apexbank.auth.login.rate-limit.failure-identity.max-attempts=5",
        "apexbank.auth.login.rate-limit.failure-identity.window=8m",
        "apexbank.auth.login.rate-limit.block-duration=20m",
        // Explicit test-only employee policy. No production defaults.
        "apexbank.auth.login.employee-otp.enabled=true",
        "apexbank.auth.login.employee-otp.length=8",
        "apexbank.auth.login.employee-otp.validity-duration=2m",
        "apexbank.auth.login.employee-otp.max-attempts=2",
        "apexbank.auth.login.employee-otp.consumption-duration=60s",
        "apexbank.auth.login.employee-otp.resend-cooldown=60s",
        "spring.datasource.hikari.maximum-pool-size=4"
})
@ActiveProfiles("test")
@TestPropertySource("/employee-security-test.properties")
@Import({TestcontainersConfiguration.class, LoginCompletionFixture.Infrastructure.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
abstract class LoginCompletionFixture {
    static final String PASSWORD = "  Test-Only-Login-Completion-Password!😀  ";
    private static final AtomicInteger PHONES = new AtomicInteger(500_000_000);
    private final AtomicReference<String> delivered = new AtomicReference<>();

    @Autowired LoginInitiationService login;
    @Autowired LoginCompletionService completion;
    @Autowired UserAccountRepository accounts;
    @Autowired EmployeeRepository employees;
    @Autowired CustomerIdentityService customers;
    @Autowired OtpChallengeRepository challenges;
    @Autowired PasswordEncoder encoder;
    @Autowired PlatformTransactionManager manager;
    @Autowired JdbcClient jdbc;
    @Autowired MutableClock clock;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("completionRedis") GenericContainer<?> redisContainer;
    @MockitoBean EmailSender email;

    @BeforeEach
    void configurePolicyAndDelivery() {
        clock.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
        delivered.set(null);
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds,
                    otp_max_attempts, otp_consumption_seconds, otp_resend_cooldown_seconds,
                    created_at, updated_at)
                VALUES (1, 6, 300, 3, 120, 60, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """).update();
        doAnswer(invocation -> {
            assertOutsideTransaction();
            String body = invocation.getArgument(2);
            var match = Pattern.compile("verification code is: ([0-9]{4,8})\\n").matcher(body);
            assertThat(match.find()).isTrue();
            delivered.set(match.group(1));
            return null;
        }).when(email).send(anyString(), anyString(), anyString());
    }

    @AfterEach
    void clearPolicy() {
        jdbc.sql("DELETE FROM bank_configuration WHERE id = 1").update();
    }

    Fixture create(UserRole role) {
        String suffix = UUID.randomUUID().toString();
        String address = suffix + "@example.com";
        String hash = encoder.encode(PASSWORD);
        return Objects.requireNonNull(new TransactionTemplate(manager).execute(status -> {
            Instant now = clock.instant();
            UserAccount account = accounts.saveAndFlush(UserAccount.create("login-" + suffix, hash, role, now));
            if (role == UserRole.CUSTOMER) {
                customers.create(account.getId(), new CustomerIdentityService.Profile(
                        "Completion Test Customer", LocalDate.of(2000, 1, 15), address,
                        String.format(Locale.ROOT, "9%09d", PHONES.incrementAndGet()),
                        new CustomerIdentityService.Address("Login Test Road", null, "Bengaluru",
                                "Karnataka", "560001", "IN"), null), false, false);
            } else {
                employees.saveAndFlush(Employee.create(account, "E" + suffix.substring(0, 20),
                        "Completion Test Employee", address, now));
            }
            return new Fixture(account.getId(), account.getLoginId(), address, role);
        }));
    }

    Started start(UserRole role) { return start(create(role)); }
    Started start(Fixture fixture) {
        var response = fixture.role() == UserRole.CUSTOMER
                ? login.initiateCustomer(fixture.loginId(), PASSWORD, ip())
                : login.initiateEmployee(fixture.loginId(), PASSWORD, ip());
        return new Started(fixture, response.challengeId(), Objects.requireNonNull(delivered.get()));
    }
    String deliveredCode() { return Objects.requireNonNull(delivered.get()); }
    LoginCompletionService.Result complete(Started started) {
        return started.owner().role().isEmployee()
                ? completion.completeEmployee(started.reference(), started.code(), ip())
                : completion.completeCustomer(started.reference(), started.code(), ip());
    }
    OtpChallenge reload(Started started) {
        return challenges.findByChallengeReference(started.reference()).orElseThrow();
    }
    UserAccount account(Started started) {
        return accounts.findById(started.owner().id()).orElseThrow();
    }
    long audit(String action, UUID id) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE action = :action AND entity_id = :id")
                .param("action", action).param("id", id.toString()).query(Long.class).single();
    }
    void assertNotAuthenticated(Started started) {
        assertThat(account(started).getLastLoginAt()).isNull();
        assertThat(audit("LOGIN_SUCCEEDED", started.owner().id())).isZero();
    }
    void assertRolledBack(Started started) {
        var stored = reload(started);
        assertThat(stored.getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(stored.getAttemptCount()).isZero();
        assertThat(stored.getVerifiedAt()).isNull();
        assertThat(stored.getConsumedAt()).isNull();
        assertThat(audit("OTP_CHALLENGE_VERIFIED", stored.getId())).isZero();
        assertThat(audit("OTP_CHALLENGE_CONSUMED", stored.getId())).isZero();
        assertNotAuthenticated(started);
    }
    static void assertError(String code, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ApexBankException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo(code));
    }
    static String wrongCode(String code) {
        return (code.charAt(0) == '0' ? "1" : "0") + code.substring(1);
    }
    static String cacheKey(Started started) { return "apexbank:otp:active:" + started.reference(); }
    static String ip() {
        String hex = UUID.randomUUID().toString().replace("-", "");
        StringBuilder address = new StringBuilder("2001:db8");
        for (int i = 0; i < 24; i += 4) address.append(':').append(hex, i, i + 4);
        return address.toString();
    }
    static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
    }
    void assertBlockedByThisTransaction() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            boolean blocked = jdbc.sql("""
                    SELECT EXISTS (
                        SELECT 1 FROM pg_locks
                        WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid))
                    )
                    """).query(Boolean.class).single();
            if (blocked) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        } while (System.nanoTime() < deadline);
        throw new AssertionError("The HTTP request did not wait for the locked account.");
    }

    static void assertOutsideTransaction() {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(TransactionSynchronizationManager.isSynchronizationActive()).isFalse();
    }
    record Fixture(UUID id, String loginId, String email, UserRole role) {
        @Override public String toString() { return "Fixture[REDACTED]"; }
    }
    record Started(Fixture owner, UUID reference, String code) {
        @Override public String toString() { return "Started[REDACTED]"; }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Infrastructure {
        @Bean @ServiceConnection(name = "redis")
        GenericContainer<?> completionRedis() {
            return new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);
        }
        @Bean @Primary MutableClock completionClock() { return new MutableClock(); }
    }

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
        void set(Instant instant) { now.set(instant); }
        void advance(long seconds) { now.updateAndGet(instant -> instant.plusSeconds(seconds)); }
        @Override public Instant instant() { return now.get(); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }
}
