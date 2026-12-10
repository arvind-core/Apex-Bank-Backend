package com.apexbank.modules.auth.application.login;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.exception.ApexBankException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "apexbank.auth.login.enabled=true",
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "apexbank.auth.jwt.enabled=false",
        "apexbank.auth.login.rate-limit.hmac-key=BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc=",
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
@Import({TestcontainersConfiguration.class, LoginServiceIntegrationTest.RedisConfig.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LoginServiceIntegrationTest {
    private static final String PASSWORD = "  Test-Only-Login!😀  ";
    private static final AtomicInteger SEQUENCE = new AtomicInteger(200_000_000);

    @TestConfiguration(proxyBeanMethods = false)
    static class RedisConfig {
        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> loginServiceRedis() {
            return new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                    .withExposedPorts(6379);
        }
    }

    @Autowired private LoginService service;
    @Autowired private UserAccountRepository accounts;
    @Autowired private EmployeeRepository employees;
    @Autowired private CustomerIdentityService customers;
    @Autowired private PasswordEncoder encoder;
    @Autowired private PlatformTransactionManager manager;
    @Autowired private JdbcClient jdbc;
    @Autowired private GenericContainer<?> loginServiceRedis;

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void acceptedCredentialsAreOnlyPreAuthenticationAndAudited(UserRole role) {
        var fixture = create(role, true);
        var before = reload(fixture);
        var context = SecurityContextHolder.getContext();
        var authentication = context.getAuthentication();
        String loginId = "  " + fixture.loginId() + "  ";
        var result = role == UserRole.CUSTOMER ? service.verifyCredentials(loginId, PASSWORD, ip())
                : service.verifyEmployeeCredentials(loginId, PASSWORD, ip());
        assertThat(result.accountId()).isEqualTo(fixture.id());
        assertThat(result.role()).isEqualTo(role);
        assertThat(result.toString()).isEqualTo("VerifiedIdentity[REDACTED]");
        var after = reload(fixture);
        assertThat(after.getLastLoginAt()).isNull();
        assertThat(after.getStatus()).isEqualTo(UserAccountStatus.ACTIVE);
        assertThat(after.getUpdatedAt()).isEqualTo(before.getUpdatedAt());
        assertThat(after.getPasswordHash()).isEqualTo(before.getPasswordHash());
        assertThat(SecurityContextHolder.getContext()).isSameAs(context);
        assertThat(context.getAuthentication()).isSameAs(authentication);
        assertThat(auditCount(fixture)).isEqualTo(1L);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_log WHERE entity_type = 'USER_ACCOUNT'
                AND entity_id = :id AND action = 'LOGIN_CREDENTIALS_ACCEPTED'
                AND user_account_id IS NULL AND actor_role IS NULL AND branch_id IS NULL
                AND old_state IS NULL AND new_state IS NULL AND reason IS NULL
                """).param("id", fixture.id().toString()).query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT count(*) FROM otp_challenge WHERE user_account_id = :id")
                .param("id", fixture.id()).query(Long.class).single()).isZero();
    }

    @Test
    void knownUnknownIneligibleAndMalformedHashFailuresAreIdentical() {
        var known = create(UserRole.CUSTOMER, true);
        var missing = create(UserRole.MANAGER, false);
        var locked = create(UserRole.MANAGER, true);
        var malformed = create(UserRole.MANAGER, true);
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id")
                .param("id", locked.id()).update();
        jdbc.sql("UPDATE user_account SET password_hash = 'invalid-stored-hash' WHERE id = :id")
                .param("id", malformed.id()).update();
        rejected(() -> service.verifyCredentials(known.loginId(), "wrong-password", ip()));
        rejected(() -> service.verifyCredentials("missing-" + UUID.randomUUID(), PASSWORD, ip()));
        rejected(() -> service.verifyEmployeeCredentials(missing.loginId(), PASSWORD, ip()));
        rejected(() -> service.verifyEmployeeCredentials(locked.loginId(), PASSWORD, ip()));
        rejected(() -> service.verifyEmployeeCredentials(malformed.loginId(), PASSWORD, ip()));
        for (var fixture : java.util.List.of(known, missing, locked, malformed)) {
            assertThat(auditCount(fixture)).isZero();
            assertThat(reload(fixture).getLastLoginAt()).isNull();
        }
        assertThat(reload(locked).getStatus()).isEqualTo(UserAccountStatus.LOCKED);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void repeatedFailuresBlockKnownAndUnknownIdentitiesEqually(boolean known) {
        String loginId = known ? create(UserRole.CUSTOMER, true).loginId()
                : "unknown-" + UUID.randomUUID();
        for (int i = 0; i < 5; i++) {
            rejected(() -> service.verifyCredentials(loginId, "wrong-password", ip()));
        }
        assertError(HttpStatus.TOO_MANY_REQUESTS, "AUTHENTICATION_TEMPORARILY_BLOCKED",
                () -> service.verifyCredentials(loginId, PASSWORD, ip()));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void employeeFailureLimitsApplyEquallyToKnownAndUnknownIdentities(boolean known) {
        String loginId = known ? create(UserRole.MANAGER, true).loginId() : "unknown-" + UUID.randomUUID();
        for (int i = 0; i < 3; i++) {
            rejected(() -> service.verifyEmployeeCredentials(" " + loginId + " ", "wrong", ip()));
        }
        assertError(HttpStatus.TOO_MANY_REQUESTS, "AUTHENTICATION_TEMPORARILY_BLOCKED",
                () -> service.verifyEmployeeCredentials(loginId, PASSWORD, ip()));
        rejected(() -> service.verifyCredentials(loginId, PASSWORD, ip()));
    }

    @Test
    void credentialAcceptanceDoesNotResetPriorFailures() {
        var fixture = create(UserRole.CUSTOMER, true);
        String ip = ip();
        for (int i = 0; i < 3; i++) rejected(() -> service.verifyCredentials(fixture.loginId(), "wrong", ip));
        assertThat(service.verifyCredentials(fixture.loginId(), PASSWORD, ip).accountId()).isEqualTo(fixture.id());
        for (int i = 0; i < 2; i++) rejected(() -> service.verifyCredentials(fixture.loginId(), "wrong", ip));
        assertError(HttpStatus.TOO_MANY_REQUESTS, "AUTHENTICATION_TEMPORARILY_BLOCKED",
                () -> service.verifyCredentials(fixture.loginId(), PASSWORD, ip));
        assertThat(auditCount(fixture)).isEqualTo(1L);
        assertThat(reload(fixture).getLastLoginAt()).isNull();
    }

    @Test
    void redisUnavailableCannotReturnIdentityOrWriteAcceptanceAudit() throws Exception {
        var fixture = create(UserRole.MANAGER, true);
        try {
            var pause = loginServiceRedis.execInContainer("redis-cli", "CLIENT", "PAUSE", "10000", "ALL");
            assertThat(pause.getExitCode()).isZero();
            assertThat(pause.getStdout().trim()).isEqualTo("OK");
            assertError(HttpStatus.SERVICE_UNAVAILABLE, "LOGIN_RATE_LIMIT_UNAVAILABLE",
                    () -> service.verifyEmployeeCredentials(fixture.loginId(), PASSWORD, ip()));
        } finally {
            var unpause = loginServiceRedis.execInContainer("redis-cli", "CLIENT", "UNPAUSE");
            assertThat(unpause.getExitCode()).isZero();
        }
        assertThat(auditCount(fixture)).isZero();
        assertThat(reload(fixture).getLastLoginAt()).isNull();
    }

    @Test
    void continuationEvidenceRejectsChangedCredentialState() {
        var fixture = create(UserRole.MANAGER, true);
        var result = service.verifyEmployeeCredentials(fixture.loginId(), PASSWORD, ip());
        assertThat(result.matchesCurrentState(reload(fixture))).isTrue();
        // Change only the stored password, not updated_at: the proof must still reject.
        jdbc.sql("UPDATE user_account SET password_hash = :hash WHERE id = :id")
                .param("hash", encoder.encode("replacement-password"))
                .param("id", fixture.id()).update();
        assertThat(result.matchesCurrentState(reload(fixture))).isFalse();
        assertThat(reload(fixture).getLastLoginAt()).isNull();
    }

    @Test
    void protectedEmployeeLoginAcceptsExistingShortBootstrapStylePassword() {
        var fixture = create(UserRole.ADMIN, true);
        String password = "x";
        jdbc.sql("UPDATE user_account SET password_hash = :hash WHERE id = :id")
                .param("hash", encoder.encode(password)).param("id", fixture.id()).update();

        assertThat(service.verifyEmployeeCredentials(fixture.loginId(), password, ip()).accountId())
                .isEqualTo(fixture.id());
    }

    private Fixture create(UserRole role, boolean createIdentity) {
        String suffix = UUID.randomUUID().toString();
        String hash = encoder.encode(PASSWORD);
        return Objects.requireNonNull(new TransactionTemplate(manager).execute(status -> {
            Instant now = Instant.now();
            UserAccount account = accounts.saveAndFlush(UserAccount.create("login-" + suffix, hash, role, now));
            if (createIdentity && role == UserRole.CUSTOMER) {
                customers.create(account.getId(), new CustomerIdentityService.Profile(
                        "Login Test Customer", LocalDate.of(2000, 1, 15), suffix + "@example.com",
                        String.format(Locale.ROOT, "9%09d", SEQUENCE.incrementAndGet()),
                        new CustomerIdentityService.Address("Login Test Road", null, "Bengaluru", "Karnataka", "560001", "IN"), null), false, false);
            } else if (createIdentity) {
                employees.saveAndFlush(Employee.create(account, "E" + suffix.substring(0, 20),
                        "Login Test Employee", suffix + "@example.com", now));
            }
            return new Fixture(account.getId(), account.getLoginId());
        }));
    }

    private UserAccount reload(Fixture fixture) { return accounts.findById(fixture.id()).orElseThrow(); }
    private long auditCount(Fixture fixture) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_type = 'USER_ACCOUNT' AND entity_id = :id")
                .param("id", fixture.id().toString()).query(Long.class).single();
    }
    private static String ip() {
        String hex = UUID.randomUUID().toString().replace("-", "");
        StringBuilder value = new StringBuilder("2001:db8");
        for (int i = 0; i < 24; i += 4) value.append(':').append(hex, i, i + 4);
        return value.toString();
    }
    private static void rejected(Runnable operation) {
        assertError(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_FAILED", operation);
    }
    private static void assertError(HttpStatus status, String code, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ApexBankException.class, failure -> {
            assertThat(failure.getStatus()).isEqualTo(status);
            assertThat(failure.getErrorCode()).isEqualTo(code);
            assertThat(failure.getCause()).isNull();
            assertThat(failure.getDetails()).isNull();
            if (status == HttpStatus.UNAUTHORIZED) assertThat(failure.getMessage()).isEqualTo("Authentication failed.");
        });
    }
    private record Fixture(UUID id, String loginId) {
        @Override public String toString() { return "Fixture[REDACTED]"; }
    }
}
