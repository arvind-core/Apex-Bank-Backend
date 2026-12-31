package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.recovery.delivery.RecoveredLoginIdDelivery;
import com.apexbank.modules.auth.application.session.SessionService;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.application.recovery.CustomerRecoveryService;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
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
import java.util.List;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.recovery.http-enabled=true",
        "apexbank.auth.recovery.worker-enabled=false",
        "apexbank.auth.jwt.enabled=true",
        "apexbank.auth.jwt.access-signing-key=AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=",
        "apexbank.auth.jwt.refresh-signing-key=QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVpbXF1eX2A=",
        "apexbank.auth.session.enabled=true",
        "apexbank.auth.session.rate-limit.hmac-key=R0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0c=",
        "apexbank.auth.session.rate-limit.max-requests=8",
        "apexbank.auth.session.rate-limit.window=1m",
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
    @Autowired RecoveryOtpIssuer issuer;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MutableClock clock;
    @Autowired MockMvc mvc;
    @Autowired RecoveredLoginIdDelivery recoveredEmails;
    @Autowired PasswordEncoder passwords;
    @Autowired TokenOperations tokens;
    @Autowired SessionService sessions;
    @MockitoSpyBean AuditRecorder audit;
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
        String path = "/api/v1/auth/forgot-user-id";
        var real = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .content(json.createObjectNode().put("email",
                        "  " + customer.email().toUpperCase(java.util.Locale.ROOT) + "  ").toString()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("VERIFICATION_REQUIRED"))
                .andExpect(jsonPath("$.expiresAt").isString()).andReturn();
        var unknown = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"unknown-recovery@example.com\"}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("VERIFICATION_REQUIRED"))
                .andExpect(jsonPath("$.expiresAt").isString()).andReturn();
        var realBody = json.readTree(real.getResponse().getContentAsByteArray());
        var syntheticBody = json.readTree(unknown.getResponse().getContentAsByteArray());
        var knownRow = challenge(UUID.fromString(realBody.path("challengeId").stringValue()));
        var unknownRow = challenge(UUID.fromString(syntheticBody.path("challengeId").stringValue()));
        assertThat(realBody.propertyNames()).containsExactlyInAnyOrder(
                "status", "challengeId", "expiresAt", "codeLength", "resendAvailableAt", "serverTime");
        assertThat(syntheticBody.propertyNames()).isEqualTo(realBody.propertyNames());
        for (String field : List.of("codeLength", "resendAvailableAt", "serverTime")) {
            assertThat(syntheticBody.path(field)).isEqualTo(realBody.path(field));
        }
        assertThat(realBody.path("codeLength").asInt()).isEqualTo(6);
        assertThat(knownRow.getUserAccount().getId()).isEqualTo(customer.id());
        assertThat(((Number) knownRow.getContextPayload().get("authRevision")).longValue())
                .isEqualTo(accounts.findById(customer.id()).orElseThrow().getAuthRevision());
        assertThat(unknownRow.isSynthetic()).isTrue();
        assertThat(unknownRow.getExpiresAt()).isEqualTo(knownRow.getExpiresAt());
        verify(emailSender).send(eq(customer.email()), anyString(), anyString());
        verifyNoMoreInteractions(emailSender);
        assertMailpitDelivery(customer.email());

        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"email\":123}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"unknown-recovery@example.com\",\"role\":\"ADMIN\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/auth/forgot-password").contentType(MediaType.APPLICATION_JSON)
                .content("{\"loginId\":\"unavailable\"}"))
                .andExpect(status().isAccepted());
        mvc.perform(get(path).with(org.springframework.security.test.web.servlet.request
                        .SecurityMockMvcRequestPostProcessors.user("fixture").roles("ADMIN")))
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
        var retained = challenge(first.challengeId());
        assertThat(retained.getLastCodeIssuedAt()).isEqualTo(clock.otpTime());
        assertThat(retained.getExpiresAt()).isEqualTo(firstRow.getExpiresAt());
        assertThat(retained.isRecoverySuppressed()).isTrue();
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
    void recoveryResendMetadataMatchesBeforeAtAndAfterCooldownAcrossPolicyChanges() throws Exception {
        var customer = customer();
        var changed = customer();
        UUID genuine = startHttp("forgot-password", "loginId", customer.loginId());
        UUID stale = startHttp("forgot-password", "loginId", changed.loginId());
        UUID synthetic = startHttp("forgot-password", "loginId", "absent-" + UUID.randomUUID());
        String staleCode = otpSentTo(changed.email());
        var original = challenge(stale);
        var issuedAt = clock.otpTime();
        jdbc.sql("UPDATE customer SET email = :email WHERE user_account_id = :id")
                .param("email", UUID.randomUUID() + "@example.com").param("id", changed.id()).update();

        clock.advance(20);
        assertResendTiming(List.of(genuine, stale, synthetic), original.getExpiresAt(), "REUSED", 6, issuedAt.plusSeconds(60));
        var suppressed = challenge(stale);
        assertThat(suppressed.isRecoverySuppressed()).isTrue();
        assertThat(suppressed.getCodeHash()).isEqualTo(original.getCodeHash());
        assertThat(suppressed.getLastCodeIssuedAt()).isEqualTo(issuedAt);
        verifyHttp(stale, staleCode).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OTP"));
        verify(emailSender).send(eq(customer.email()), anyString(), anyString());

        jdbc.sql("UPDATE bank_configuration SET otp_length = 5, otp_resend_cooldown_seconds = 50").update();
        try {
            clock.advance(30);
            assertResendTiming(List.of(genuine, stale, synthetic), original.getExpiresAt(), "REQUESTED", 5,
                    clock.otpTime().plusSeconds(50));
            assertThat(challenge(stale).getCodeHash()).isNotEqualTo(original.getCodeHash());

            jdbc.sql("UPDATE bank_configuration SET otp_length = 7").update();
            clock.advance(51);
            assertResendTiming(List.of(genuine, stale, synthetic), original.getExpiresAt(), "REQUESTED", 7,
                    clock.otpTime().plusSeconds(50));
            var rotated = challenge(stale);
            assertThat(rotated.isRecoverySuppressed()).isTrue();
            assertThat(rotated.getUserAccount().getId()).isEqualTo(original.getUserAccount().getId());
            assertThat(rotated.getContextPayload()).isEqualTo(original.getContextPayload());
            assertThat(rotated.getTargetEmail()).isEqualTo(original.getTargetEmail());
            assertThat(rotated.getAttemptCount()).isOne();
            assertThat(rotated.getLastCodeIssuedAt()).isEqualTo(challenge(synthetic).getLastCodeIssuedAt());
            resetHttp(stale, "Valid replacement password!").andExpect(status().isBadRequest());
            verifyHttp(genuine, otpSentTo(customer.email(), 7)).andExpect(status().isOk());

            verify(emailSender, times(3)).send(eq(customer.email()), anyString(), anyString());
            verify(emailSender).send(eq(changed.email()), anyString(), anyString());
            verifyNoMoreInteractions(emailSender);
        } finally {
            jdbc.sql("UPDATE bank_configuration SET otp_length = 6, otp_resend_cooldown_seconds = 60").update();
        }
    }

    private void assertResendTiming(List<UUID> references, Instant expiresAt, String outcome,
                                    int codeLength, Instant availableAt) throws Exception {
        JsonNode expected = null;
        for (UUID reference : references) {
            var response = mvc.perform(post("/api/v1/auth/challenges/{id}/resend", reference).with(request -> {
                request.setRemoteAddr(ip());
                return request;
            })).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("RESENT"))
                    .andExpect(jsonPath("$.challengeId").value(reference.toString()))
                    .andExpect(jsonPath("$.expiresAt").value(expiresAt.toString()))
                    .andExpect(jsonPath("$.resendOutcome").value(outcome))
                    .andExpect(jsonPath("$.codeLength").value(codeLength))
                    .andExpect(jsonPath("$.resendAvailableAt").value(availableAt.toString()))
                    .andExpect(jsonPath("$.serverTime").value(clock.otpTime().toString())).andReturn();
            var body = (ObjectNode) json.readTree(response.getResponse().getContentAsByteArray());
            body.remove("challengeId");
            if (expected == null) {
                expected = body;
            } else {
                assertThat(body).isEqualTo(expected);
            }
        }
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

    @Test
    void verifiedUserIdIsConsumedAndOnlyDeliveredByTheDurableWorker() throws Exception {
        var customer = customer();
        UUID reference = startHttp("forgot-user-id", "email", customer.email());
        String code = otpSentTo(customer.email());
        clearInvocations(emailSender);
        var response = verifyHttp(reference, code).andExpect(status().isOk())
                .andExpect(jsonPath("$.purpose").value("FORGOT_USER_ID"))
                .andExpect(jsonPath("$.status").value("VERIFIED")).andReturn();
        assertThat(response.getResponse().getContentAsString()).doesNotContain(customer.loginId(), customer.email());
        assertThat(challenge(reference).getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
        assertThat(deliveryCount(reference)).isOne();
        verifyNoInteractions(emailSender);
        verifyHttp(reference, code).andExpect(status().isBadRequest());

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(emailSender).send(eq(customer.email()), eq("Recover your Apex Bank User ID"), anyString());
        try (var executor = Executors.newSingleThreadExecutor()) {
            var first = executor.submit(recoveredEmails::processBatch);
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(recoveredEmails.processBatch()).isZero();
            } finally {
                release.countDown();
            }
            assertThat(first.get(5, TimeUnit.SECONDS)).isOne();
        }
        verify(emailSender).send(eq(customer.email()), anyString(), contains(customer.loginId()));
        assertThat(latestMail()).contains(customer.email(), customer.loginId());
    }

    @Test
    void lostSmtpAcknowledgementIsTerminalAndChangedIdentitySuppressesDelivery() throws Exception {
        var customer = customer();
        UUID reference = startHttp("forgot-user-id", "email", customer.email());
        verifyHttp(reference, otpSentTo(customer.email())).andExpect(status().isOk());
        clearInvocations(emailSender);
        doThrow(new EmailDeliveryException()).when(emailSender)
                .send(eq(customer.email()), eq("Recover your Apex Bank User ID"), anyString());
        WakeFixture.dispatchDue(transactions, jdbc, clock, "RECOVERY_EMAIL",
                () -> assertThat(recoveredEmails.processBatch()).isOne());
        clock.advance(46);
        assertThat(recoveredEmails.processBatch()).isZero();
        assertThat(jdbc.sql("SELECT acceptance_uncertain FROM recovered_login_id_delivery WHERE challenge_id=:id")
                .param("id", challenge(reference).getId()).query(Boolean.class).single()).isTrue();
        verify(emailSender).send(eq(customer.email()), anyString(), contains(customer.loginId()));

        var changed = customer();
        UUID changedReference = startHttp("forgot-user-id", "email", changed.email());
        verifyHttp(changedReference, otpSentTo(changed.email())).andExpect(status().isOk());
        jdbc.sql("UPDATE customer SET email = :email WHERE user_account_id = :owner")
                .param("email", UUID.randomUUID() + "@example.com").param("owner", changed.id()).update();
        clearInvocations(emailSender);
        assertThat(recoveredEmails.processBatch()).isOne();
        verifyNoInteractions(emailSender);
    }

    @Test
    void interruptedWorkerAfterSubmissionRetiresItsLeaseWithoutReplay() throws Exception {
        var customer = customer();
        UUID reference = startHttp("forgot-user-id", "email", customer.email());
        verifyHttp(reference, otpSentTo(customer.email())).andExpect(status().isOk());
        clearInvocations(emailSender);
        doThrow(new IllegalStateException("Synthetic process interruption")).when(emailSender)
                .send(eq(customer.email()), eq("Recover your Apex Bank User ID"), anyString());
        assertThatThrownBy(() -> recoveredEmails.processBatch()).hasMessage("Synthetic process interruption");
        UUID id = challenge(reference).getId();
        assertThat(jdbc.sql("SELECT submission_started FROM recovered_login_id_delivery WHERE challenge_id=:id")
                .param("id", id).query(Boolean.class).single()).isTrue();

        clock.advance(46);
        assertThat(recoveredEmails.processBatch()).isZero();
        assertThat(jdbc.sql("SELECT acceptance_uncertain FROM recovered_login_id_delivery WHERE challenge_id=:id")
                .param("id", id).query(Boolean.class).single()).isTrue();
        verify(emailSender).send(eq(customer.email()), anyString(), contains(customer.loginId()));
    }

    @Test
    void wrongCodesAndSyntheticChallengesNeverAuthorizeAndResendPreservesAttempts() throws Exception {
        var customer = customer();
        UUID reference = startHttp("forgot-password", "loginId", customer.loginId());
        verifyHttp(reference, "0").andExpect(status().isBadRequest());
        assertThat(challenge(reference).getAttemptCount()).isOne();
        resetHttp(reference, "Valid replacement password!").andExpect(status().isBadRequest());
        clock.advance(61);
        mvc.perform(post("/api/v1/auth/challenges/{id}/resend", reference).with(request -> {
            request.setRemoteAddr(ip());
            return request;
        })).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RESENT"));
        assertThat(challenge(reference).getAttemptCount()).isOne();

        UUID synthetic = startHttp("forgot-password", "loginId", "unknown-" + UUID.randomUUID());
        verifyHttp(synthetic, "0").andExpect(status().isBadRequest());
        assertThat(challenge(synthetic).getAttemptCount()).isOne();
        resetHttp(synthetic, "Valid replacement password!").andExpect(status().isBadRequest());
        assertThat(deliveryCount(synthetic)).isZero();

        UUID syntheticUserId = startHttp("forgot-user-id", "email", UUID.randomUUID() + "@example.com");
        verifyHttp(syntheticUserId, "0").andExpect(status().isBadRequest());
        assertThat(challenge(syntheticUserId).getAttemptCount()).isOne();
        assertThat(deliveryCount(syntheticUserId)).isZero();
    }

    @Test
    void passwordResetWinsOnceAndInvalidatesOldRefreshCredentials() throws Exception {
        var customer = customer();
        long revision = accounts.findById(customer.id()).orElseThrow().getAuthRevision();
        String refresh = tokens.issueRefreshToken(customer.id(), revision).tokenValue();
        UUID reference = startHttp("forgot-password", "loginId", customer.loginId());
        verifyHttp(reference, otpSentTo(customer.email())).andExpect(status().isOk())
                .andExpect(jsonPath("$.purpose").value("FORGOT_PASSWORD"));
        resetHttp(reference, "short").andExpect(status().isBadRequest());
        assertThat(challenge(reference).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);

        String newPassword = "Valid replacement password!";
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            java.util.concurrent.Callable<Integer> reset = () -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                var result = resetHttp(reference, newPassword).andReturn().getResponse();
                assertThat(result.getHeader("Set-Cookie")).isNull();
                if (result.getStatus() == 204) {
                    assertThat(result.getContentAsString()).isEmpty();
                }
                return result.getStatus();
            };
            var first = executor.submit(reset);
            var second = executor.submit(reset);
            start.countDown();
            assertThat(java.util.List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(204, 409);
        }
        var account = accounts.findById(customer.id()).orElseThrow();
        assertThat(passwords.matches(newPassword, account.getPasswordHash())).isTrue();
        assertThat(account.getAuthRevision()).isGreaterThan(revision);
        assertThat(challenge(reference).getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
        assertThatThrownBy(() -> sessions.rotate(refresh, null, ip()))
                .isInstanceOfSatisfying(ApexBankException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("INVALID_REFRESH_TOKEN"));
    }

    @Test
    void staleAndExpiredCredentialsCannotResetPasswords() throws Exception {
        var customer = customer();
        UUID pending = startHttp("forgot-password", "loginId", customer.loginId());
        String oldCode = otpSentTo(customer.email());
        jdbc.sql("UPDATE customer SET email = :email WHERE user_account_id = :owner")
                .param("email", UUID.randomUUID() + "@example.com").param("owner", customer.id()).update();
        verifyHttp(pending, oldCode).andExpect(status().isBadRequest());
        assertThat(challenge(pending).getAttemptCount()).isOne();

        var expiring = customer();
        UUID reference = startHttp("forgot-password", "loginId", expiring.loginId());
        verifyHttp(reference, otpSentTo(expiring.email())).andExpect(status().isOk());
        clock.advance(120);
        resetHttp(reference, "Valid replacement password!").andExpect(status().isConflict());

        var staleVerified = customer();
        UUID staleReference = startHttp("forgot-password", "loginId", staleVerified.loginId());
        verifyHttp(staleReference, otpSentTo(staleVerified.email())).andExpect(status().isOk());
        jdbc.sql("UPDATE user_account SET login_id = :login WHERE id = :owner")
                .param("login", "updated-" + UUID.randomUUID()).param("owner", staleVerified.id()).update();
        resetHttp(staleReference, "Valid replacement password!").andExpect(status().isBadRequest());
        assertThat(challenge(staleReference).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
    }

    @Test
    void failedAuditRollsBackResetAndRecoveredEmailIntent() throws Exception {
        var customer = customer();
        UUID reference = startHttp("forgot-password", "loginId", customer.loginId());
        verifyHttp(reference, otpSentTo(customer.email())).andExpect(status().isOk());
        var before = accounts.findById(customer.id()).orElseThrow();
        AuditRecorder auditTarget = AopTestUtils.getUltimateTargetObject(audit);
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("fixture"))
                .when(auditTarget).recordActorOutcome(eq(customer.id()), eq("CUSTOMER"), isNull(),
                        eq("CUSTOMER_PASSWORD_RESET"), eq("USER_ACCOUNT"), eq(customer.id().toString()), org.mockito.ArgumentMatchers.any());
        resetHttp(reference, "Valid replacement password!").andExpect(status().isServiceUnavailable());
        assertThat(challenge(reference).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
        var after = accounts.findById(customer.id()).orElseThrow();
        assertThat(after.getAuthRevision()).isEqualTo(before.getAuthRevision());
        assertThat(after.getPasswordHash()).isEqualTo(before.getPasswordHash());

        UUID userId = startHttp("forgot-user-id", "email", customer.email());
        String code = otpSentTo(customer.email());
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("fixture"))
                .when(auditTarget).recordSystemEvent(eq("RECOVERED_LOGIN_ID_EMAIL_REQUESTED"), anyString(), anyString());
        verifyHttp(userId, code).andExpect(status().isServiceUnavailable());
        assertThat(challenge(userId).getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(deliveryCount(userId)).isZero();
    }

    @Test
    void unavailableRedisBlocksVerificationResendAndPasswordReset() throws Exception {
        var customer = customer();
        UUID reference = startHttp("forgot-password", "loginId", customer.loginId());
        String code = otpSentTo(customer.email());
        try {
            assertThat(redis.execInContainer("redis-cli", "CLIENT", "PAUSE", "20000", "ALL")
                    .getStdout().trim()).isEqualTo("OK");
            verifyHttp(reference, code).andExpect(status().isServiceUnavailable());
            mvc.perform(post("/api/v1/auth/challenges/{id}/resend", reference))
                    .andExpect(status().isServiceUnavailable());
            resetHttp(reference, "Valid replacement password!").andExpect(status().isServiceUnavailable());
        } finally {
            assertThat(redis.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        assertThat(challenge(reference).getAttemptCount()).isZero();
        assertThat(challenge(reference).getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
    }

    @Test
    void publicBoundaryRejectsLegacyUnboundRecoveryChallenges() throws Exception {
        var customer = customer();
        var issued = issuer.issueRecovery(customer.id(), OtpPurpose.FORGOT_PASSWORD, customer.email(),
                customer.loginId(), new OtpRequestContext(ip()));
        UUID reference = issued.challengeReference();
        assertThat(RecoveryChallengeState.isBound(challenge(reference))).isFalse();
        verifyHttp(reference, otpSentTo(customer.email())).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/auth/challenges/{id}/resend", reference)).andExpect(status().isBadRequest());
        resetHttp(reference, "Valid replacement password!").andExpect(status().isBadRequest());
        assertThat(challenge(reference).getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(challenge(reference).getAttemptCount()).isZero();
    }

    @Test
    void expiredRecoveryEmailIntentsAreNeverSubmitted() throws Exception {
        var customer = customer();
        UUID reference = startHttp("forgot-user-id", "email", customer.email());
        verifyHttp(reference, otpSentTo(customer.email())).andExpect(status().isOk());
        clock.advance(120);
        clearInvocations(emailSender);
        assertThat(recoveredEmails.processBatch()).isZero();
        verifyNoInteractions(emailSender);
        assertThat(deliveryCount(reference)).isOne();
    }

    @Test
    void sharedHttpBoundaryChargesEachChallengeQuotaOnce() throws Exception {
        UUID reference = startHttp("forgot-password", "loginId", "unknown-" + UUID.randomUUID());
        for (int resend = 0; resend < 3; resend++) {
            mvc.perform(post("/api/v1/auth/challenges/{id}/resend", reference)).andExpect(status().isOk());
        }
        mvc.perform(post("/api/v1/auth/challenges/{id}/resend", reference)).andExpect(status().isTooManyRequests());
        for (int attempt = 0; attempt < 3; attempt++) {
            verifyHttp(reference, "0").andExpect(status().isBadRequest());
        }
        for (int attempt = 3; attempt < 10; attempt++) {
            verifyHttp(reference, "0").andExpect(status().isConflict());
        }
        verifyHttp(reference, "0").andExpect(status().isTooManyRequests());
    }

    private UUID startHttp(String operation, String field, String value) throws Exception {
        var result = recoveryPost("/api/v1/auth/" + operation, json.createObjectNode().put(field, value).toString())
                .andExpect(status().isAccepted()).andReturn();
        return UUID.fromString(json.readTree(result.getResponse().getContentAsByteArray())
                .path("challengeId").stringValue());
    }

    private ResultActions verifyHttp(UUID reference, String code) throws Exception {
        return recoveryPost("/api/v1/auth/challenges/" + reference + "/verify",
                json.createObjectNode().put("code", code).toString());
    }

    private ResultActions resetHttp(UUID reference, String newPassword) throws Exception {
        return recoveryPost("/api/v1/auth/reset-password", json.createObjectNode()
                .put("challengeId", reference.toString()).put("newPassword", newPassword).toString());
    }

    private ResultActions recoveryPost(String path, String body) throws Exception {
        return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body).with(request -> {
            request.setRemoteAddr(ip());
            return request;
        }));
    }

    private String otpSentTo(String recipient) {
        return otpSentTo(recipient, 6);
    }

    private String otpSentTo(String recipient, int length) {
        var message = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(emailSender, atLeastOnce()).send(eq(recipient), anyString(), message.capture());
        var matcher = java.util.regex.Pattern.compile("verification code is: ([0-9]{" + length + "})\n")
                .matcher(message.getValue());
        if (!matcher.find()) {
            throw new AssertionError("Expected a recovery OTP in the submitted email");
        }
        return matcher.group(1);
    }

    private long deliveryCount(UUID reference) {
        return jdbc.sql("SELECT count(*) FROM recovered_login_id_delivery WHERE challenge_id = :id")
                .param("id", challenge(reference).getId()).query(Long.class).single();
    }

    private static String latestMail() throws Exception {
        URI endpoint = new URI("http", null, MAILPIT.getHost(), MAILPIT.getMappedPort(8025),
                "/api/v1/message/latest/raw", null, null);
        try (HttpClient http = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3)).build();
            return http.send(request, HttpResponse.BodyHandlers.ofString()).body();
        }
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
        // Exercise sub-microsecond input independently of the host clock resolution.
        private volatile Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS).plusNanos(731);

        Instant otpTime() { return now.truncatedTo(ChronoUnit.MICROS); }
        void advance(long seconds) { now = now.plusSeconds(seconds); }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }
}
