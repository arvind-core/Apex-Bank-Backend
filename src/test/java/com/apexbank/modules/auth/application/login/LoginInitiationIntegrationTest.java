package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming.ResendOutcome;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.otp.LoginOtpOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "apexbank.auth.login.enabled=true",
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.jwt.enabled=false",
        "apexbank.auth.otp.http-enabled=false",
        "apexbank.auth.otp.hmac-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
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
        // Test-only employee policy. Production values are deliberately unresolved.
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
@Import({TestcontainersConfiguration.class, LoginInitiationIntegrationTest.RedisConfig.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LoginInitiationIntegrationTest {
    private static final String PASSWORD = "  Test-Only-Login-Password!😀  ";
    private static final AtomicInteger PHONES = new AtomicInteger(300_000_000);

    @TestConfiguration(proxyBeanMethods = false)
    static class RedisConfig {
        @Bean @ServiceConnection(name = "redis")
        GenericContainer<?> loginInitiationRedis() {
            return new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                    .withExposedPorts(6379);
        }
    }

    @Autowired private LoginInitiationService login;
    @Autowired private LoginService credentials;
    @Autowired private LoginOtpOperations otp;
    @Autowired private UserAccountRepository accounts;
    @Autowired private EmployeeRepository employees;
    @Autowired private CustomerIdentityService customers;
    @Autowired private OtpChallengeRepository challenges;
    @Autowired private PasswordEncoder encoder;
    @Autowired private PlatformTransactionManager manager;
    @Autowired private JdbcClient jdbc;
    @MockitoBean private EmailSender email;

    @BeforeEach
    void configurePolicy() {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds,
                    otp_max_attempts, otp_consumption_seconds, otp_resend_cooldown_seconds,
                    created_at, updated_at)
                VALUES (1, 6, 300, 3, 120, 60, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """).update();
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(TransactionSynchronizationManager.isSynchronizationActive()).isFalse();
            return null;
        }).when(email).send(anyString(), anyString(), anyString());
    }

    @AfterEach
    void clearPolicy() { jdbc.sql("DELETE FROM bank_configuration WHERE id = 1").update(); }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void initiatesAllEligibleRolesUsingOnlyAuthoritativeEmail(UserRole role) {
        Fixture fixture = create(role, true);
        UserAccount before = reload(fixture);
        var security = SecurityContextHolder.getContext().getAuthentication();
        var response = initiate(role, fixture);
        assertThat(response.status()).isEqualTo("SECOND_FACTOR_REQUIRED");
        var stored = challenges.findByChallengeReference(response.challengeId()).orElseThrow();
        assertThat(stored.getPurpose()).isEqualTo(OtpPurpose.LOGIN);
        assertThat(stored.getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(stored.getTargetEmail()).isEqualTo(fixture.email());
        assertThat(stored.getExpiresAt()).isEqualTo(response.expiresAt());
        if (role.isEmployee()) {
            assertThat(stored.getContextPayload()).containsOnlyKeys("version", "authRevision", "role", "employeeId");
            assertThat(stored.getContextPayload().get("employeeId"))
                    .isEqualTo(employees.findByUserAccountId(fixture.id()).orElseThrow().getId().toString());
        } else {
            assertThat(stored.getContextPayload()).containsOnlyKeys("version", "authRevision", "role");
        }
        assertThat(stored.getContextPayload().get("version")).isEqualTo(role.isEmployee() ? 2 : 1);
        assertThat(((Number) stored.getContextPayload().get("authRevision")).longValue())
                .isEqualTo(before.getAuthRevision());
        assertThat(stored.getContextPayload().get("role")).isEqualTo(role.name());
        assertThat(stored.getCodeHash()).matches("[0-9a-f]{64}");
        var body = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(email).send(eq(fixture.email()), anyString(), body.capture());
        int length = role == UserRole.CUSTOMER ? 6 : 8;
        assertThat(body.getValue()).matches("(?s).*verification code is: [0-9]{" + length + "}\\n.*");
        assertThat(stored.getExpiresAt()).isEqualTo(stored.getCreatedAt()
                .plusSeconds(role == UserRole.CUSTOMER ? 300 : 120));
        assertThat(reload(fixture).getLastLoginAt()).isNull();
        assertThat(reload(fixture).getUpdatedAt()).isEqualTo(before.getUpdatedAt());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(security);
        assertThat(audit("LOGIN_CREDENTIALS_ACCEPTED", fixture.id())).isEqualTo(1L);
        assertThat(audit("OTP_CHALLENGE_ISSUED", stored.getId())).isEqualTo(1L);
        assertThat(response.toString()).doesNotContain(response.challengeId().toString(), fixture.email(), PASSWORD);
    }

    @Test
    void rejectsInvalidPasswordUnknownAndMissingRoleIdentityWithoutIssuance() {
        Fixture valid = create(UserRole.CUSTOMER, true);
        Fixture missing = create(UserRole.MANAGER, false);
        rejected(() -> login.initiateCustomer(valid.loginId(), "wrong", ip()));
        rejected(() -> login.initiateCustomer("unknown-" + UUID.randomUUID(), PASSWORD, ip()));
        rejected(() -> login.initiateEmployee(missing.loginId(), PASSWORD, ip()));
        assertThat(count(valid)).isZero();
        assertThat(count(missing)).isZero();
        verifyNoInteractions(email);
    }

    @ParameterizedTest
    @ValueSource(strings = {"LOCKED", "INACTIVE"})
    void rejectsEvidenceAfterAccountInvalidationAndReactivation(String invalidStatus) {
        Fixture fixture = create(UserRole.CUSTOMER, true);
        var accepted = credentials.verifyCredentials(fixture.loginId(), PASSWORD, ip());
        setStatus(fixture, invalidStatus);
        setStatus(fixture, "ACTIVE");
        rejected(() -> otp.issue(accepted.loginState(), ip()));
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(email);
    }

    @Test
    void rejectsPreviouslyVerifiedPasswordAfterPasswordChange() {
        Fixture fixture = create(UserRole.CUSTOMER, true);
        var accepted = credentials.verifyCredentials(fixture.loginId(), PASSWORD, ip());
        jdbc.sql("UPDATE user_account SET password_hash = :hash WHERE id = :id")
                .param("hash", encoder.encode("different-password")).param("id", fixture.id()).update();
        rejected(() -> otp.issue(accepted.loginState(), ip()));
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(email);
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void staleEmailBindingCannotBeResentAndFreshLoginReplacesIt(UserRole role) {
        Fixture fixture = create(role, true);
        var first = initiate(role, fixture);
        var previous = challenges.findByChallengeReference(first.challengeId()).orElseThrow();
        String next = UUID.randomUUID() + "@example.com";
        String table = role == UserRole.CUSTOMER ? "customer" : "employee";
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            accounts.findByIdForUpdate(fixture.id()).orElseThrow();
            jdbc.sql("UPDATE " + table + " SET email = :email WHERE user_account_id = :id")
                    .param("email", next).param("id", fixture.id()).update();
        });
        assertError("INVALID_CHALLENGE", () -> login.resend(first.challengeId(), ip(), role.isEmployee()));
        verify(email, times(1)).send(anyString(), anyString(), anyString());
        var replacement = initiate(role, fixture);
        assertThat(replacement.challengeId()).isNotEqualTo(first.challengeId());
        assertThat(challenges.findByChallengeReference(first.challengeId())).isEmpty();
        assertThat(challenges.findByChallengeReference(replacement.challengeId()).orElseThrow()
                .getTargetEmail()).isEqualTo(next);
        assertThat(count(fixture)).isEqualTo(1L);
        assertThat(audit("LOGIN_CHALLENGE_INVALIDATED", previous.getId())).isEqualTo(1L);
        verify(email).send(eq(next), anyString(), anyString());
    }

    @Test
    void repeatedInitiationChecksPasswordAndReusesOriginalChallengeDuringCooldown() {
        Fixture fixture = create(UserRole.CUSTOMER, true);
        var initial = login.initiateCustomer(fixture.loginId(), PASSWORD, ip());
        rejected(() -> login.initiateCustomer(fixture.loginId(), "wrong-password", ip()));
        assertSameChallenge(login.initiateCustomer(fixture.loginId(), PASSWORD, ip()), initial, null);
        assertSameChallenge(login.resend(initial.challengeId(), ip(), false), initial, ResendOutcome.REUSED);
        assertThat(count(fixture)).isEqualTo(1L);
        assertThat(audit("LOGIN_CREDENTIALS_ACCEPTED", fixture.id())).isEqualTo(2L);
        verify(email, times(1)).send(anyString(), anyString(), anyString());
    }

    @Test
    void concurrentInitiationAndResendShareOneChallenge() throws Exception {
        Fixture fixture = create(UserRole.CUSTOMER, true);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { start.await(); return login.initiateCustomer(fixture.loginId(), PASSWORD, ip()); });
            var second = executor.submit(() -> { start.await(); return login.initiateCustomer(fixture.loginId(), PASSWORD, ip()); });
            start.countDown();
            var result = first.get(30, TimeUnit.SECONDS);
            assertSameChallenge(second.get(30, TimeUnit.SECONDS), result, null);
            var initiate = executor.submit(() -> login.initiateCustomer(fixture.loginId(), PASSWORD, ip()));
            var resend = executor.submit(() -> login.resend(result.challengeId(), ip(), false));
            assertSameChallenge(initiate.get(30, TimeUnit.SECONDS), result, null);
            assertSameChallenge(resend.get(30, TimeUnit.SECONDS), result, ResendOutcome.REUSED);
        }
        assertThat(count(fixture)).isEqualTo(1L);
        verify(email, times(1)).send(anyString(), anyString(), anyString());
    }

    @Test
    void smtpFailureRetainsCommittedChallengeAndAudit() {
        Fixture fixture = create(UserRole.CUSTOMER, true);
        doThrow(new EmailDeliveryException()).when(email).send(anyString(), anyString(), anyString());
        assertError("EMAIL_DELIVERY_UNAVAILABLE", () -> login.initiateCustomer(fixture.loginId(), PASSWORD, ip()));
        assertThat(count(fixture)).isEqualTo(1L);
        UUID reference = jdbc.sql("SELECT challenge_reference FROM otp_challenge WHERE user_account_id = :id")
                .param("id", fixture.id()).query(UUID.class).single();
        var stored = challenges.findByChallengeReference(reference).orElseThrow();
        assertThat(audit("OTP_CHALLENGE_ISSUED", stored.getId())).isEqualTo(1L);
        assertThat(login.initiateCustomer(fixture.loginId(), PASSWORD, ip()).challengeId()).isEqualTo(reference);
        verify(email, times(1)).send(anyString(), anyString(), anyString());
    }

    private static void assertSameChallenge(LoginInitiationService.Result actual, LoginInitiationService.Result original,
                                            ResendOutcome outcome) {
        assertThat(actual).usingRecursiveComparison().ignoringFields("timing.serverTime", "timing.resendOutcome")
                .isEqualTo(original);
        assertThat(actual.timing().serverTime()).isNotNull();
        assertThat(actual.timing().resendOutcome()).isEqualTo(outcome);
    }

    private LoginInitiationService.Result initiate(UserRole role, Fixture fixture) {
        return role == UserRole.CUSTOMER ? login.initiateCustomer(fixture.loginId(), PASSWORD, ip())
                : login.initiateEmployee(fixture.loginId(), PASSWORD, ip());
    }

    private Fixture create(UserRole role, boolean identity) {
        String suffix = UUID.randomUUID().toString();
        String address = suffix + "@example.com";
        String hash = encoder.encode(PASSWORD);
        return Objects.requireNonNull(new TransactionTemplate(manager).execute(status -> {
            Instant now = Instant.now();
            UserAccount account = accounts.saveAndFlush(UserAccount.create("login-" + suffix, hash, role, now));
            if (identity && role == UserRole.CUSTOMER) {
                customers.create(account.getId(), new CustomerIdentityService.Profile(
                        "Login Test Customer", LocalDate.of(2000, 1, 15), address,
                        String.format(Locale.ROOT, "9%09d", PHONES.incrementAndGet()),
                        new CustomerIdentityService.Address("Login Test Road", null, "Bengaluru",
                                "Karnataka", "560001", "IN"), null), false, false);
            } else if (identity) {
                employees.saveAndFlush(Employee.create(account, "E" + suffix.substring(0, 20),
                        "Login Test Employee", address, now));
            }
            return new Fixture(account.getId(), account.getLoginId(), address);
        }));
    }

    private void setStatus(Fixture fixture, String status) {
        jdbc.sql("UPDATE user_account SET status = :status WHERE id = :id")
                .param("status", status).param("id", fixture.id()).update();
    }
    private UserAccount reload(Fixture fixture) { return accounts.findById(fixture.id()).orElseThrow(); }
    private long count(Fixture fixture) {
        return jdbc.sql("SELECT count(*) FROM otp_challenge WHERE user_account_id = :id")
                .param("id", fixture.id()).query(Long.class).single();
    }
    private long audit(String action, UUID id) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE action = :action AND entity_id = :id")
                .param("action", action).param("id", id.toString()).query(Long.class).single();
    }
    private static String ip() {
        String hex = UUID.randomUUID().toString().replace("-", "");
        StringBuilder address = new StringBuilder("2001:db8");
        for (int i = 0; i < 24; i += 4) address.append(':').append(hex, i, i + 4);
        return address.toString();
    }
    private static void rejected(Runnable operation) { assertError("AUTHENTICATION_FAILED", operation); }
    private static void assertError(String code, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ApexBankException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo(code));
    }
    private record Fixture(UUID id, String loginId, String email) {
        @Override public String toString() { return "Fixture[REDACTED]"; }
    }
}
