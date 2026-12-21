package com.apexbank.modules.account.api.profile;

import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.mapping.ChangeDefaultPhoneUpi;
import com.apexbank.modules.account.application.mapping.ManageCustomUpis;
import com.apexbank.modules.account.application.scheduled.ExecuteScheduledPayment;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentSyncWorker;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.account.domain.ScheduledPayment;
import com.apexbank.modules.account.domain.ScheduledPayment.Party;
import com.apexbank.modules.account.infrastructure.persistence.MoneyRequestStore;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentRepository;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore;
import com.apexbank.modules.account.infrastructure.scheduling.EventBridgePaymentScheduler;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.shared.money.Money;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H", "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.customer.profile.http-enabled=true", "apexbank.account.opening-retention=PT1H",
        "apexbank.auth.jwt.enabled=true", "apexbank.auth.otp.enabled=true", "apexbank.auth.otp.http-enabled=true",
        "apexbank.upi.bank-suffix=mobile.test", "apexbank.auth.registration.idempotency-retention=10m",
        "apexbank.auth.registration.initial-marketing-email-enabled=false",
        "apexbank.auth.registration.initial-non-critical-telegram-enabled=true",
        "apexbank.auth.otp.rate-limit.issue-ip.max-requests=250", "apexbank.auth.otp.rate-limit.verify-ip.max-requests=250",
        "server.forward-headers-strategy=none"
})
@Import({TestcontainersConfiguration.class, MobileNumberChangeIntegrationTest.Infrastructure.class})
@ActiveProfiles("test")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MobileNumberChangeIntegrationTest extends DebitCardFixtures {
    private static final String CHANGE = "/api/v1/customers/me/mobile-number/change";
    private static final String CHALLENGES = CHANGE + "/challenges";
    private static final Instant START = Instant.parse("2028-11-06T10:00:00Z");
    private static final Pattern OTP = Pattern.compile("verification code is: ([0-9]{6})");
    private final AtomicInteger numbers = new AtomicInteger();

    @Container
    static final GenericContainer<?> MAIL = new GenericContainer<>("axllent/mailpit:v1.33.1")
            .withExposedPorts(1025, 8025).waitingFor(Wait.forHttp("/readyz").forPort(8025));

    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private MobileClock clock;
    @Autowired private GenericContainer<?> mobileRedis;
    @Autowired private ChangeDefaultPhoneUpi remap;
    @Autowired private ManageCustomUpis customUpis;
    @Autowired private ScheduledPaymentRepository payments;
    @Autowired private MoneyRequestStore moneyRequests;
    @Autowired private ScheduledPaymentSyncStore sync;
    @Autowired private ExecuteScheduledPayment execution;
    @MockitoSpyBean private AuditRecorder audit;

    @DynamicPropertySource
    static void configuration(DynamicPropertyRegistry registry) {
        // A per-class Spring context can be created before the JUnit container callback.
        if (!MAIL.isRunning()) {
            MAIL.start();
        }
        registry.add("spring.mail.host", MAIL::getHost);
        registry.add("spring.mail.port", () -> MAIL.getMappedPort(1025));
        for (String property : List.of("apexbank.auth.jwt.access-signing-key", "apexbank.auth.jwt.refresh-signing-key",
                "apexbank.auth.otp.hmac-key")) {
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            String encoded = Base64.getEncoder().encodeToString(key);
            registry.add(property, () -> encoded);
        }
    }

    @org.junit.jupiter.api.BeforeEach
    void fixedTime() {
        clock.now.set(START);
    }

    @Test
    void rotatesThroughMailpitAndReplacesAReservedDefaultExactlyOnce() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        var old = upi(owner);
        String available = number();
        String key = key();
        var pending = issued(owner, available, false, key);
        String firstCode = mailCode(owner);
        clock.now.set(START.plusSeconds(31));
        var resent = issued(owner, available, false, key);
        String replacementCode = mailCode(owner);
        assertThat(resent.challenge()).isEqualTo(pending.challenge());
        assertThat(resent.expiresAt()).isEqualTo(pending.expiresAt());
        assertThat(replacementCode).isNotEqualTo(firstCode);

        verifyCode(owner, pending, firstCode).andExpect(status().isBadRequest());
        verifyCode(owner, pending, replacementCode).andExpect(status().isOk());
        long revision = authRevision(owner);
        var changed = result(complete(owner, pending), 200);
        var current = upi(owner);
        assertThat(current.address()).isEqualTo(available + "@mobile.test");
        assertThat(current.upiId()).isNotEqualTo(old.upiId());
        assertThat(current.accountId()).isNull();
        assertThat(authRevision(owner)).isEqualTo(revision);
        assertThat(result(complete(owner, pending), 200)).isEqualTo(changed);
        assertThat(proofStatus(pending)).isEqualTo("CONSUMED");
        complete(owner, new Proof(pending.number(), false, pending.challenge(), key(), pending.expiresAt()))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.sql("SELECT count(*) FROM upi WHERE id = :id").param("id", old.upiId())
                .query(Long.class).single()).isZero();
    }

    @Test
    void requiresFreshConsentWhenTheAffectedSetGrowsAndPreservesReceiverAndCustomSchedules() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        Actor peer = actor(UserRole.CUSTOMER);
        UUID source = account(owner, AccountType.SAVINGS);
        account(peer, AccountType.SAVINGS);
        var old = upi(owner);
        var peerUpi = upi(peer);
        var custom = customUpis.create(owner, source, "fixturealias", key());
        customUpis.setPrimary(owner, custom.upiId());
        var customParty = new Party(old.customerId(), source, custom.upiId(), custom.upiAddress());
        UUID sourcePin = pin(owner);
        UUID peerPin = pin(peer);
        UUID first = schedule(owner, old, peerUpi, null, sourcePin, 600);
        UUID inbound = schedule(peer, peerUpi, old, phone(owner), peerPin, -25);
        UUID customInstruction = schedule(owner, customParty, peerUpi, null, sourcePin, 600);
        UUID request = UUID.randomUUID();
        String accountNumber = jdbc.sql("SELECT account_number FROM account WHERE id = :id")
                .param("id", source).query(String.class).single();
        Instant cutoff = jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
        moneyRequests.insert(new MoneyRequestStore.Stored(request, old.customerId(), peerUpi.customerId(), source,
                old.upiId(), old.address(), accountNumber, "Fixture requester", peerUpi.address(), "Fixture payer",
                new BigDecimal("5.00"), null, cutoff, cutoff.plusSeconds(600)));

        String mobile = number();
        issue(owner, mobile, false, key()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCHEDULED_PAYMENT_CONFIRMATION_REQUIRED"))
                .andExpect(jsonPath("$.details.affectedScheduledPaymentCount").value(1));
        var firstProof = verified(owner, mobile, true, key());
        UUID added = schedule(owner, old, peerUpi, null, sourcePin, 700);
        complete(owner, firstProof).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCHEDULED_PAYMENT_CONFIRMATION_REQUIRED"))
                .andExpect(jsonPath("$.details.affectedScheduledPaymentCount").value(2));
        assertThat(proofStatus(firstProof)).isEqualTo("VERIFIED");
        assertThat(scheduleExists(first)).isTrue();
        assertThat(scheduleExists(added)).isTrue();
        issue(owner, mobile, true, firstProof.key()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCHEDULED_PAYMENT_CONFIRMATION_REQUIRED"));

        var renewed = verified(owner, mobile, true, key());
        complete(owner, renewed).andExpect(status().isOk()).andExpect(jsonPath("$.deletedScheduledPaymentCount").value(2))
                .andExpect(jsonPath("$.accountId").value(source.toString()));
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.MOBILE_CHANGED, old.customerId(), owner.userId());
        NotificationAssertions.expect(jdbc, NotificationType.SCHEDULE_REMOVED, first, owner.userId());
        NotificationAssertions.expect(jdbc, NotificationType.SCHEDULE_REMOVED, added, owner.userId());
        assertThat(scheduleExists(first)).isFalse();
        assertThat(scheduleExists(added)).isFalse();
        assertThat(scheduleExists(customInstruction)).isTrue();
        assertThat(customUpis.list(owner).stream().filter(entry -> entry.upiId().equals(custom.upiId())).findFirst().orElseThrow()
                .isPrimary()).isTrue();
        assertThat(jdbc.sql("SELECT receiver_upi_id IS NULL FROM scheduled_payment WHERE id = :id")
                .param("id", inbound).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("SELECT desired_state FROM scheduled_payment_sync WHERE scheduled_payment_id = :id")
                .param("id", first).query(String.class).single()).isEqualTo("ABSENT");

        var scheduler = mock(EventBridgePaymentScheduler.class);
        var worker = new ScheduledPaymentSyncWorker(sync, scheduler);
        worker.synchronizeAfterCommit(first);
        verify(scheduler).ensureAbsent(first);
        execution.execute(first);

        Actor reuse = actor(UserRole.CUSTOMER);
        account(reuse, AccountType.SAVINGS);
        complete(reuse, verified(reuse, old.address().split("@")[0], false, key())).andExpect(status().isOk());
        assertThat(upi(reuse).address()).isEqualTo(old.address());
        assertThat(upi(reuse).upiId()).isNotEqualTo(old.upiId());
        var savedRequest = moneyRequests.find(peerUpi.customerId(), request).orElseThrow();
        assertThat(savedRequest.requesterUpi()).isNull();
        assertThat(savedRequest.requester()).isEqualTo(old.customerId());
        assertThat(savedRequest.requesterAddress()).isEqualTo(old.address());
        execution.execute(inbound);
        assertThat(scheduleExists(inbound)).isFalse();
        assertThat(jdbc.sql("SELECT reason FROM audit_log WHERE action = 'SCHEDULED_PAYMENT_FAILED' AND entity_id = :id")
                .param("id", inbound.toString()).query(String.class).single()).isEqualTo("RECIPIENT_ADDRESS_CHANGED");
    }

    @Test
    void rollsBackAddressProofSchedulesAndSyncIntentOnAuditFailure() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        Actor peer = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        account(peer, AccountType.SAVINGS);
        var before = upi(owner);
        UUID schedule = schedule(owner, before, upi(peer), null, pin(owner), 600);
        var proof = verified(owner, number(), true, key());
        AuditRecorder log = AopTestUtils.getUltimateTargetObject(audit);
        doThrow(new IllegalStateException("Injected replacement audit failure")).doCallRealMethod().when(log).recordActorOutcome(
                eq(owner.userId()), eq("CUSTOMER"), eq(branch), eq("CUSTOMER_MOBILE_NUMBER_REPLACED"),
                eq("CUSTOMER"), anyString(), org.mockito.ArgumentMatchers.any());

        complete(owner, proof).andExpect(status().isInternalServerError());
        assertThat(upi(owner)).isEqualTo(before);
        assertThat(phone(owner) + "@mobile.test").isEqualTo(before.address());
        assertThat(scheduleExists(schedule)).isTrue();
        assertThat(proofStatus(proof)).isEqualTo("VERIFIED");
        assertThat(jdbc.sql("SELECT desired_state FROM scheduled_payment_sync WHERE scheduled_payment_id = :id")
                .param("id", schedule).query(String.class).single()).isEqualTo("PRESENT");
        complete(owner, proof).andExpect(status().isOk());
        assertThat(scheduleExists(schedule)).isFalse();
    }

    @Test
    void reservesReplacementWhenItsPreviouslyMappedAccountIsIneligible() throws Exception {
        for (String state : List.of("SUSPENDED", "CLOSURE_COOLING")) {
            Actor owner = actor(UserRole.CUSTOMER);
            UUID mapped = account(owner, AccountType.SAVINGS);
            account(owner, AccountType.CURRENT);
            String deadline = state.equals("SUSPENDED") ? "suspended_until" : "closure_cooling_ends_at";
            jdbc.sql("UPDATE account SET status = :state, " + deadline + " = greatest(created_at, updated_at) + interval '1 day' WHERE id = :id")
                    .param("state", state).param("id", mapped).update();
            var before = upi(owner);
            complete(owner, verified(owner, number(), false, key())).andExpect(status().isOk());
            assertThat(upi(owner).accountId()).isNull();
            assertThat(upi(owner).upiId()).isNotEqualTo(before.upiId());
        }
    }

    @Test
    void requiresNewProofAfterRemappingAndKeepsTheNewlySelectedAccount() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID savings = account(owner, AccountType.SAVINGS);
        UUID current = account(owner, AccountType.CURRENT);
        assertThat(upi(owner).accountId()).isEqualTo(savings);
        String replacement = number();
        var stale = verified(owner, replacement, false, key());

        remap.map(owner, current);
        complete(owner, stale).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_PROFILE_CHANGE"));
        assertThat(proofStatus(stale)).isEqualTo("VERIFIED");
        complete(owner, verified(owner, replacement, false, key())).andExpect(status().isOk());
        assertThat(upi(owner).accountId()).isEqualTo(current);
    }

    @Test
    void rejectsWrongOwnersInvalidInputExpiredProofsAndChangedEmail() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        Actor other = actor(UserRole.CUSTOMER);
        for (String invalid : List.of("", "799999999", "5999999999", " 7999999999", "７999999999", phone(owner))) {
            issue(owner, invalid, false, key()).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_MOBILE_NUMBER"));
        }
        issue(owner, phone(other), false, key()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("MOBILE_NUMBER_ALREADY_IN_USE"));
        issue(branchManager, number(), false, key()).andExpect(status().isForbidden());
        var before = upi(owner);
        var pending = issued(owner, number(), false, key());
        complete(owner, pending).andExpect(status().isForbidden());
        verifyCode(other, pending, mailCode(owner)).andExpect(status().isForbidden());
        verifyCode(owner, pending, mailCode(owner)).andExpect(status().isOk());
        complete(other, pending).andExpect(status().isForbidden());

        jdbc.sql("UPDATE customer SET email = :email WHERE user_account_id = :owner")
                .param("email", key() + "@example.test").param("owner", owner.userId()).update();
        complete(owner, pending).andExpect(status().isForbidden());
        assertThat(upi(owner)).isEqualTo(before);

        var verified = verified(owner, number(), false, key());
        clock.now.set(START.plusSeconds(120));
        complete(owner, verified).andExpect(status().isForbidden());
        assertThat(proofStatus(verified)).isEqualTo("VERIFIED");
    }

    @Test
    void failsClosedWhenRedisCannotAdmitTheFinalMutation() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        var before = upi(owner);
        var proof = verified(owner, number(), false, key());
        assertThat(mobileRedis.execInContainer("redis-cli", "CLIENT", "PAUSE", "6000", "ALL").getExitCode()).isZero();
        try {
            complete(owner, proof).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("OTP_RATE_LIMIT_UNAVAILABLE"));
            assertThat(upi(owner)).isEqualTo(before);
            assertThat(proofStatus(proof)).isEqualTo("VERIFIED");
        } finally {
            assertThat(mobileRedis.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        complete(owner, proof).andExpect(status().isOk());
    }

    @Test
    void serializesReplacementOfTheSameNumberAcrossCustomers() throws Exception {
        Actor firstOwner = actor(UserRole.CUSTOMER);
        Actor secondOwner = actor(UserRole.CUSTOMER);
        String proposed = number();
        var first = verified(firstOwner, proposed, false, key());
        var second = verified(secondOwner, proposed, false, key());
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> finishAfterBarrier(firstOwner, first, barrier));
            var right = pool.submit(() -> finishAfterBarrier(secondOwner, second, barrier));
            assertThat(List.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(jdbc.sql("SELECT count(*) FROM customer WHERE phone_number = :number")
                .param("number", proposed).query(Long.class).single()).isOne();
        assertThat(List.of(proofStatus(first), proofStatus(second))).containsExactlyInAnyOrder("CONSUMED", "VERIFIED");
    }

    @Test
    void registrationAndReplacementCompeteForTheSameDatabaseUniqueNumber() throws Exception {
        jdbc.sql("UPDATE bank_configuration SET initial_trust_score = 50 WHERE id = 1").update();
        var owner = actor(UserRole.CUSTOMER);
        String proposed = number();
        var proof = verified(owner, proposed, false, key());

        String login = "mobile-" + key().substring(0, 16);
        String email = login + "@example.test";
        var registration = json.createObjectNode().put("loginId", login).put("email", email).put("phoneNumber", proposed)
                .put("password", "Synthetic phrase " + key()).put("fullName", "Registration Fixture")
                .put("dateOfBirth", "1995-01-01");
        registration.putObject("address").put("line1", "Fixture address").put("city", "Indore")
                .put("state", "MP").put("postalCode", "452001").put("country", "IN");
        var started = result(mvc.perform(post("/api/v1/auth/register").contentType("application/json")
                .content(json.writeValueAsString(registration))), 202);
        String challenge = started.get("challengeId").asString();
        mvc.perform(post("/api/v1/auth/challenges/" + challenge + "/verify").contentType("application/json")
                        .content(json.writeValueAsString(json.createObjectNode().put("code", mailCode(email)))))
                .andExpect(status().isOk());

        var barrier = new CyclicBarrier(2);
        String registrationKey = key();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var replacement = pool.submit(() -> finishAfterBarrier(owner, proof, barrier));
            var registrationResult = pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return mvc.perform(post("/api/v1/auth/verify-registration").contentType("application/json")
                                .header("Idempotency-Key", registrationKey)
                                .content(json.writeValueAsString(json.createObjectNode().put("verificationChallengeId", challenge))))
                        .andReturn().getResponse().getStatus();
            });
            assertThat(List.of(replacement.get(15, TimeUnit.SECONDS), registrationResult.get(15, TimeUnit.SECONDS)))
                    .isIn(List.of(200, 409), List.of(409, 201));
        }
        assertThat(jdbc.sql("SELECT count(*) FROM customer WHERE phone_number = :number")
                .param("number", proposed).query(Long.class).single()).isOne();
        assertThat(jdbc.sql("SELECT count(*) FROM upi WHERE upi_address = :address")
                .param("address", proposed + "@mobile.test").query(Long.class).single()).isOne();
    }

    @Test
    void rejectsUnboundPhoneProofsAtTheSchemaBoundary() {
        Actor owner = actor(UserRole.CUSTOMER);
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO otp_challenge (id, challenge_reference, user_account_id, purpose, target_email, code_hash,
                    status, expires_at, attempt_count, request_fingerprint, idempotency_key, created_at, updated_at, last_code_issued_at)
                VALUES (gen_random_uuid(), gen_random_uuid(), :owner, 'CUSTOMER_PHONE_NUMBER_CHANGE',
                    'fixture@example.test', repeat('a',64), 'PENDING', now() + interval '1 minute', 0,
                    repeat('b',64), repeat('c',64), now(), now(), now())
                """).param("owner", owner.userId()).update())
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("Mobile replacement verification");
    }

    private int finishAfterBarrier(Actor owner, Proof proof, CyclicBarrier barrier) throws Exception {
        barrier.await(10, TimeUnit.SECONDS);
        return complete(owner, proof).andReturn().getResponse().getStatus();
    }

    private ResultActions issue(Actor actor, String number, boolean confirm, String key) throws Exception {
        return mvc.perform(post(CHALLENGES).with(as(actor)).header("Idempotency-Key", key)
                .contentType("application/json").content(json.writeValueAsString(proposal(number, confirm))));
    }

    private ResultActions verifyCode(Actor actor, Proof proof, String code) throws Exception {
        var body = proposal(proof.number(), proof.confirm()).put("code", code);
        return mvc.perform(post(CHALLENGES + "/" + proof.challenge() + "/verify").with(as(actor))
                .header("Idempotency-Key", proof.key()).contentType("application/json").content(json.writeValueAsString(body)));
    }

    private Proof issued(Actor owner, String number, boolean confirmation, String key) throws Exception {
        var result = result(issue(owner, number, confirmation, key), 202);
        return new Proof(number, confirmation, result.path("challengeId").asString(), key, result.path("expiresAt").asString());
    }

    private Proof verified(Actor owner, String number, boolean confirmation, String key) throws Exception {
        var proof = issued(owner, number, confirmation, key);
        verifyCode(owner, proof, mailCode(owner)).andExpect(status().isOk());
        return proof;
    }

    private ResultActions complete(Actor actor, Proof proof) throws Exception {
        var body = proposal(proof.number(), proof.confirm()).put("verificationChallengeId", proof.challenge());
        return mvc.perform(post(CHANGE).with(as(actor)).header("Idempotency-Key", proof.key())
                .contentType("application/json").content(json.writeValueAsString(body)));
    }

    private String mailCode(Actor owner) throws Exception {
        String email = jdbc.sql("SELECT email FROM customer WHERE user_account_id = :user").param("user", owner.userId())
                .query(String.class).single();
        return mailCode(email);
    }

    private String mailCode(String email) throws Exception {
        URI uri = new URI("http", null, MAIL.getHost(), MAIL.getMappedPort(8025), "/api/v1/message/latest/raw", null, null);
        try (var http = HttpClient.newHttpClient()) {
            var response = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains(email);
            var match = OTP.matcher(response.body());
            assertThat(match.find()).isTrue();
            return match.group(1);
        }
    }

    private tools.jackson.databind.node.ObjectNode proposal(String number, boolean confirm) {
        return json.createObjectNode().put("mobileNumber", number).put("confirmScheduledPaymentDeletion", confirm);
    }

    private JsonNode result(ResultActions action, int code) throws Exception {
        return json.readTree(action.andExpect(status().is(code)).andReturn().getResponse().getContentAsByteArray());
    }

    private String number() {
        return Integer.toString(730000000 + numbers.incrementAndGet()) + "7";
    }

    private String phone(Actor actor) {
        return jdbc.sql("SELECT phone_number FROM customer WHERE user_account_id = :user").param("user", actor.userId())
                .query(String.class).single();
    }

    private Party upi(Actor actor) {
        return jdbc.sql("""
                SELECT u.id, u.customer_id, u.account_id, u.upi_address FROM upi u JOIN customer c ON c.id = u.customer_id
                WHERE c.user_account_id = :user AND u.type = 'DEFAULT_PHONE'
                """).param("user", actor.userId()).query((row, index) -> new Party(row.getObject("customer_id", UUID.class),
                row.getObject("account_id", UUID.class), row.getObject("id", UUID.class), row.getString("upi_address"))).single();
    }

    private long authRevision(Actor actor) {
        return jdbc.sql("SELECT auth_revision FROM user_account WHERE id = :user").param("user", actor.userId())
                .query(Long.class).single();
    }

    private UUID pin(Actor actor) {
        UUID revision = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO customer_upi_pin (customer_id, revision, pin_hash, updated_at)
                SELECT id, :revision, '$argon2id$fixture', clock_timestamp() FROM customer WHERE user_account_id = :user
                """).param("user", actor.userId()).param("revision", revision).update();
        return revision;
    }

    private UUID schedule(Actor sender, Party source, Party target, String phone, UUID revision, int offset) {
        return new TransactionTemplate(transactions).execute(tx -> {
            Instant at = jdbc.sql("SELECT clock_timestamp() + :offset * interval '1 second'")
                    .param("offset", offset).query(OffsetDateTime.class).single().toInstant();
            return payments.saveAndFlush(ScheduledPayment.create(sender.userId(), source, target, phone, Money.positive(new BigDecimal("5.00")),
                    Money.nonnegative(BigDecimal.ZERO), null, revision, authRevision(sender), false, at, at.minusSeconds(60))).getId();
        });
    }

    private boolean scheduleExists(UUID id) {
        return jdbc.sql("SELECT EXISTS (SELECT FROM scheduled_payment WHERE id = :id)").param("id", id).query(Boolean.class).single();
    }

    private String proofStatus(Proof proof) {
        return jdbc.sql("SELECT status FROM otp_challenge WHERE challenge_reference = :id")
                .param("id", UUID.fromString(proof.challenge())).query(String.class).single();
    }

    private static RequestPostProcessor as(Actor actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    private record Proof(String number, boolean confirm, String challenge, String key, String expiresAt) {}

    @TestConfiguration
    static class Infrastructure {
        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> mobileRedis() {
            return new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);
        }

        @Bean
        @Primary
        MobileClock mobileClock() {
            return new MobileClock();
        }
    }

    static class MobileClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(START);
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return now.get(); }
    }
}
