package com.apexbank.modules.auth.application.otp;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.recovery.CustomerRecoveryService;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.exception.ApexBankException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.recovery.http-enabled=true",
        "apexbank.auth.otp.hmac-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
})
@ActiveProfiles("test")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import({TestcontainersConfiguration.class, CustomerRecoveryInitiationIntegrationTest.Infrastructure.class})
@DirtiesContext
class CustomerRecoveryInitiationIntegrationTest {
    private static final AtomicInteger PHONES = new AtomicInteger(970000000);
    private static final AtomicInteger IPS = new AtomicInteger();
    @Autowired CustomerRecoveryService recovery;
    @Autowired CustomerIdentityService customers;
    @Autowired UserAccountRepository accounts;
    @Autowired EmployeeRepository employees;
    @Autowired OtpChallengeRepository challenges;
    @Autowired OtpChallengeVerifier verifier;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MutableClock clock;
    @Autowired MockMvc mvc;
    @Autowired WebApplicationContext web;
    @Autowired JsonMapper json;
    @Autowired @Qualifier("recoveryRedis") GenericContainer<?> redis;
    @MockitoSpyBean EmailSender emailSender;
    @MockitoSpyBean OtpIssuanceDelivery delivery;

    @Container
    static final GenericContainer<?> MAILPIT = new GenericContainer<>("axllent/mailpit:v1.33.1")
            .withExposedPorts(1025, 8025).waitingFor(Wait.forHttp("/readyz").forPort(8025));

    @DynamicPropertySource
    static void mailpit(DynamicPropertyRegistry properties) {
        properties.add("spring.mail.host", MAILPIT::getHost);
        properties.add("spring.mail.port", () -> MAILPIT.getMappedPort(1025));
    }

    @BeforeAll
    static void configureBankPolicy(@Autowired JdbcClient jdbc) {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, created_at, updated_at)
                VALUES (1, 6, 300, 3, 120, 60, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """).update();
    }

    @Test
    void normalizedCustomerEmailAndUnknownEmailHaveTheSameContract() throws Exception {
        var customer = customer();
        MockMvc contract = MockMvcBuilders.webAppContextSetup(web).build();
        String path = "/api/v1/auth/forgot-user-id";
        var real = contract.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .content(json.createObjectNode().put("email",
                        "  " + customer.email().toUpperCase(java.util.Locale.ROOT) + "  ").toString()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("VERIFICATION_REQUIRED"))
                .andExpect(jsonPath("$.expiresAt").isString()).andReturn();
        var unknown = contract.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"unknown-recovery@example.com\"}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("VERIFICATION_REQUIRED"))
                .andExpect(jsonPath("$.expiresAt").isString()).andReturn();
        var realBody = json.readTree(real.getResponse().getContentAsByteArray());
        var syntheticBody = json.readTree(unknown.getResponse().getContentAsByteArray());
        var knownRow = challenge(UUID.fromString(realBody.path("challengeId").stringValue()));
        var unknownRow = challenge(UUID.fromString(syntheticBody.path("challengeId").stringValue()));
        assertThat(realBody.size()).isEqualTo(3);
        assertThat(syntheticBody.size()).isEqualTo(3);
        assertThat(knownRow.getUserAccount().getId()).isEqualTo(customer.id());
        assertThat(((Number) knownRow.getContextPayload().get("authRevision")).longValue())
                .isEqualTo(accounts.findById(customer.id()).orElseThrow().getAuthRevision());
        assertThat(unknownRow.isSynthetic()).isTrue();
        assertThat(unknownRow.getExpiresAt()).isEqualTo(knownRow.getExpiresAt());
        verify(emailSender).send(eq(customer.email()), anyString(), anyString());
        verifyNoMoreInteractions(emailSender);
        assertMailpitDelivery(customer.email());

        contract.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"email\":123}"))
                .andExpect(status().isBadRequest());
        contract.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"unknown-recovery@example.com\",\"role\":\"ADMIN\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"unknown-recovery@example.com\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/auth/forgot-password").contentType(MediaType.APPLICATION_JSON)
                .content("{\"loginId\":\"unavailable\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(path).with(org.springframework.security.test.web.servlet.request
                        .SecurityMockMvcRequestPostProcessors.user("fixture").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"unknown-recovery@example.com\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void inactiveCustomersAndEmployeesReceiveOnlySyntheticChallenges() {
        var customer = customer();
        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :id")
                .param("id", customer.id()).update();
        var employee = new TransactionTemplate(transactions).execute(status -> {
            var owner = accounts.saveAndFlush(UserAccount.create("manager-" + UUID.randomUUID(),
                    "synthetic-test-password-hash", UserRole.MANAGER, clock.instant()));
            employees.saveAndFlush(Employee.create(owner, "E-RECOVERY-FIXTURE", "Recovery Employee",
                    "manager-recovery@example.com", clock.instant()));
            return owner;
        });
        var inactive = recovery.forgotPassword(customer.loginId(), ip());
        var internal = recovery.forgotPassword(employee.getLoginId(), ip());
        assertThat(challenge(inactive.challengeId()).isSynthetic()).isTrue();
        assertThat(challenge(internal.challengeId()).isSynthetic()).isTrue();
        verifyNoInteractions(emailSender);
    }

    @Test
    void staleBindingsCannotResendToOldDestinationAndFreshInitiationUsesNewRevision() {
        var customer = customer();
        var first = recovery.forgotPassword(customer.loginId(), ip());
        var firstRow = challenge(first.challengeId());
        String destination = UUID.randomUUID() + "@example.com";
        jdbc.sql("UPDATE customer SET email = :email WHERE user_account_id = :id")
                .param("email", destination).param("id", customer.id()).update();
        clock.advance(61);
        clearInvocations(emailSender);
        var stale = recovery.resend(first.challengeId(), ip());
        assertThat(stale.status()).isEqualTo("RESENT");
        assertThat(challenge(first.challengeId()).getLastCodeIssuedAt()).isEqualTo(firstRow.getLastCodeIssuedAt());
        verifyNoInteractions(emailSender);

        var fresh = recovery.forgotPassword(customer.loginId(), ip());
        assertThat(fresh.challengeId()).isNotEqualTo(first.challengeId());
        assertThat(challenge(fresh.challengeId()).getTargetEmail()).isEqualTo(destination);
        verify(emailSender).send(eq(destination), anyString(), anyString());
        var mismatched = verifier.verifyPublicRecovery(fresh.challengeId(), OtpPurpose.FORGOT_USER_ID, "123456",
                new OtpRequestContext(ip()));
        assertThat(mismatched).isEqualTo(OtpVerificationOutcome.INVALID_CHALLENGE);
        var bound = verifier.verifyPublicRecovery(fresh.challengeId(), OtpPurpose.FORGOT_PASSWORD, "123456",
                new OtpRequestContext(ip()));
        assertThat(bound).isEqualTo(OtpVerificationOutcome.INVALID_CHALLENGE);
        assertThat(challenge(fresh.challengeId()).getAttemptCount()).isZero();
    }

    @Test
    void concurrentInitiationCommitsOneChallengeAndOnlyOneEmail() throws Exception {
        var customer = customer();
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(2);
        java.util.concurrent.Callable<UUID> issue = () -> {
            ready.countDown();
            assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
            return recovery.forgotPassword(customer.loginId(), ip()).challengeId();
        };
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(issue);
            var second = executor.submit(issue);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
        }
        verify(emailSender).send(eq(customer.email()), anyString(), anyString());
        assertThat(challenges.findByOwnerAndPurpose(customer.id(), OtpPurpose.FORGOT_PASSWORD,
                java.util.List.of(com.apexbank.modules.auth.domain.otp.OtpChallengeStatus.PENDING))).hasSize(1);
    }

    @Test
    void smtpFailureRetainsTheAcceptedChallengeAndExplicitResendCanRetry() {
        var customer = customer();
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            throw new EmailDeliveryException();
        }).doNothing().when(emailSender).send(eq(customer.email()), anyString(), anyString());

        var issued = recovery.forgotPassword(customer.loginId(), ip());
        assertThat(issued.status()).isEqualTo("VERIFICATION_REQUIRED");
        var same = recovery.forgotPassword(customer.loginId(), ip());
        assertThat(same.challengeId()).isEqualTo(issued.challengeId());
        clock.advance(61);
        var retry = recovery.resend(issued.challengeId(), ip());
        assertThat(retry.status()).isEqualTo("RESENT");
        assertThat(retry.expiresAt()).isEqualTo(issued.expiresAt());
        verify(emailSender, times(2)).send(eq(customer.email()), anyString(), anyString());
    }

    @Test
    void mutationAfterCommitSuppressesDeliveryToSupersededAddress() {
        var customer = customer();
        doAnswer(invocation -> {
            jdbc.sql("UPDATE customer SET email = :email WHERE user_account_id = :id")
                    .param("email", UUID.randomUUID() + "@example.com").param("id", customer.id()).update();
            return invocation.callRealMethod();
        }).when(delivery).complete(any(OtpChallengeIssuer.IssuedChallenge.class),
                any(OtpActiveCache.Snapshot.class), any(Runnable.class));
        var response = recovery.forgotUserId(customer.email(), ip());
        assertThat(response.status()).isEqualTo("VERIFICATION_REQUIRED");
        verifyNoInteractions(emailSender);
    }

    @Test
    void syntheticResendStaysSyntheticAndPublicIdentityQuotaSpansAddresses() {
        String unknown = "Absent-" + UUID.randomUUID();
        var issued = recovery.forgotPassword(unknown, ip());
        clock.advance(61);
        var resend = recovery.resend(issued.challengeId(), ip());
        assertThat(resend.challengeId()).isEqualTo(issued.challengeId());
        assertThat(resend.expiresAt()).isEqualTo(issued.expiresAt());
        assertThat(challenge(issued.challengeId()).isSynthetic()).isTrue();
        for (int attempt = 0; attempt < 3; attempt++) {
            recovery.forgotPassword(unknown.toUpperCase(java.util.Locale.ROOT), ip());
        }
        assertThatThrownBy(() -> recovery.forgotPassword(unknown, ip()))
                .isInstanceOfSatisfying(ApexBankException.class,
                        rejected -> assertThat(rejected.getErrorCode()).isEqualTo("RATE_LIMIT_EXCEEDED"));
        verifyNoInteractions(emailSender);
    }

    @Test
    void unavailableRedisPreventsRecoveryChallengeCreation() throws Exception {
        long before = jdbc.sql("SELECT count(*) FROM otp_challenge").query(Long.class).single();
        try {
            assertThat(redis.execInContainer("redis-cli", "CLIENT", "PAUSE", "5000", "ALL")
                    .getStdout().trim()).isEqualTo("OK");
            assertThatThrownBy(() -> recovery.forgotPassword("Unavailable-" + UUID.randomUUID(), ip()))
                    .isInstanceOfSatisfying(ApexBankException.class,
                            rejected -> assertThat(rejected.getErrorCode()).isEqualTo("OTP_RATE_LIMIT_UNAVAILABLE"));
        } finally {
            assertThat(redis.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        assertThat(jdbc.sql("SELECT count(*) FROM otp_challenge").query(Long.class).single()).isEqualTo(before);
        verifyNoInteractions(emailSender);
    }

    private Identity customer() {
        return new TransactionTemplate(transactions).execute(status -> {
            String loginId = "recovery-" + UUID.randomUUID();
            String email = loginId + "@example.com";
            var account = accounts.saveAndFlush(UserAccount.create(loginId, "synthetic-test-password-hash",
                    UserRole.CUSTOMER, clock.instant()));
            customers.create(account.getId(), new CustomerIdentityService.Profile("Recovery Fixture",
                    LocalDate.of(1999, 1, 1), email, "9" + PHONES.incrementAndGet(),
                    new CustomerIdentityService.Address("Fixture Road", null, "Bengaluru",
                            "Karnataka", "560001", "IN"), null), false, false);
            return new Identity(account.getId(), loginId, email);
        });
    }

    private static void assertMailpitDelivery(String recipient) throws Exception {
        URI endpoint = new URI("http", null, MAILPIT.getHost(), MAILPIT.getMappedPort(8025),
                "/api/v1/message/latest/raw", null, null);
        try (HttpClient http = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3)).build();
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            do {
                var message = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (message.statusCode() == 200 && message.body().contains(recipient)
                        && message.body().matches("(?s).*verification code is: [0-9]{6}.*")) {
                    return;
                }
                Thread.sleep(50);
            } while (System.nanoTime() < deadline);
        }
        throw new AssertionError("Expected a recovery OTP in the disposable inbox");
    }

    private OtpChallenge challenge(UUID reference) {
        return challenges.findByChallengeReference(reference).orElseThrow();
    }

    private static String ip() {
        return "2001:db8::" + Integer.toHexString(IPS.incrementAndGet());
    }

    private record Identity(UUID id, String loginId, String email) {
        @Override public String toString() { return "RecoveryFixture[REDACTED]"; }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Infrastructure {
        @Bean @ServiceConnection(name = "redis")
        GenericContainer<?> recoveryRedis() {
            return new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);
        }

        @Bean @Primary
        MutableClock recoveryClock() { return new MutableClock(); }
    }

    static class MutableClock extends Clock {
        private volatile Instant now = Instant.now();

        void advance(long seconds) { now = now.plusSeconds(seconds); }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }
}
