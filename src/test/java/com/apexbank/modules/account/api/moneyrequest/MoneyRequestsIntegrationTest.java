package com.apexbank.modules.account.api.moneyrequest;

import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.branchtransfer.RelocateAccount;
import com.apexbank.modules.account.application.mapping.ChangeDefaultPhoneUpi;
import com.apexbank.modules.account.application.closure.AccountClosures;
import com.apexbank.modules.account.application.lifecycle.AccountLifecycle;
import com.apexbank.modules.account.application.mapping.ManageCustomUpis;
import com.apexbank.modules.account.application.scheduled.ExecuteScheduledPayment;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Operation;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.modules.account.application.moneyrequest.MoneyRequests;
import com.apexbank.modules.account.support.OpeningReconciliation;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.organization.application.branch.CreateBranch;
import com.apexbank.modules.organization.application.management.ManagerDeactivation;
import com.apexbank.modules.trustscore.application.initialization.TrustScoreInitializationService;
import com.apexbank.modules.upi.application.initialization.DefaultUpiReservationService;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.account.http-enabled=true", "apexbank.account.opening-retention=PT1H",
        "apexbank.organization.http-enabled=true",
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none",
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.organization.branch-creation-retention=PT1H", "apexbank.upi.bank-suffix=money-requests.test",
        "apexbank.auth.otp.enabled=true", "apexbank.upi.pin.max-attempts=3",
        "apexbank.auth.otp.rate-limit.issue-ip.max-requests=200",
        "apexbank.auth.otp.rate-limit.verify-ip.max-requests=200",
        "apexbank.auth.otp.rate-limit.issue-identity.max-requests=50",
        "apexbank.auth.otp.rate-limit.verify-identity.max-requests=50"
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, MoneyRequestsIntegrationTest.RedisInfrastructure.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MoneyRequestsIntegrationTest {
    private static final String PATH = "/api/v1/money-requests";
    private static final String TRANSFERS = "/api/v1/transfers";
    private static final String SCHEDULES = "/api/v1/scheduled-payments";
    private static final String PIN_PATH = "/api/v1/upis/pin";
    private static final String PIN = "064751";
    private static final String NEXT_PIN = "807429";
    private static final Pattern OTP_CODE = Pattern.compile("verification code is: ([0-9]{4,8})");
    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired private MockMvc mvc;
    @Autowired private JdbcClient jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private JsonMapper json;
    @Autowired private EntityManager entities;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private CustomerIdentityService customers;
    @Autowired private DefaultUpiReservationService reservations;
    @Autowired private CreateBranch createBranch;
    @Autowired private InjectCentralFunds inject;
    @Autowired private TokenOperations tokens;
    @Autowired private ChangeDefaultPhoneUpi phoneUpi;
    @Autowired private ManageCustomUpis customUpis;
    @Autowired private MoneyRequests moneyRequests;
    @Autowired private ExecuteScheduledPayment scheduledExecution;
    @Autowired private RelocateAccount relocation;
    @Autowired private AccountLifecycle accountLifecycle;
    @Autowired private AccountClosures accountClosures;
    @Autowired private ManagerDeactivation deactivation;
    @Autowired private TrustScoreInitializationService trustScores;
    @MockitoBean private EmailSender email;
    private final Map<String, String> codes = new ConcurrentHashMap<>();

    private UUID branch;
    private UUID secondBranch;
    private Fixture admin;
    private Fixture manager;
    private int phoneSuffix;

    @DynamicPropertySource
    static void jwtKeys(DynamicPropertyRegistry registry) {
        registry.add("apexbank.auth.jwt.access-signing-key", () -> JwtKeys.ACCESS);
        registry.add("apexbank.auth.jwt.refresh-signing-key", () -> JwtKeys.REFRESH);
        registry.add("apexbank.auth.otp.hmac-key", () -> JwtKeys.OTP);
        registry.add("apexbank.upi.pin.pepper", () -> JwtKeys.PIN_PEPPER);
    }

    @BeforeAll
    void prepareBranch() {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, initial_branch_funding,
                    initial_savings_account_funding, initial_current_account_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 5, 20, 20, now(), now())
                """).update();
        admin = actor(UserRole.ADMIN);
        manager = actor(UserRole.MANAGER);
        inject.inject(admin, key(), new BigDecimal("10000"), "Money request fixtures");
        branch = createBranch.create(admin, key(), "MONEY-REQ", "Money Request Branch", "Fixture Address",
                manager.employeeId()).branchId();
        secondBranch = createBranch.create(admin, key(), "MONEY-REQ-B", "Second Money Request Branch", "Fixture Address",
                actor(UserRole.MANAGER).employeeId()).branchId();
    }

    @BeforeEach
    void configurePolicies() {
        jdbc.sql("""
                UPDATE bank_configuration SET money_request_validity_hours = 24, transfer_minimum = .01,
                    transfer_maximum = 100, transfer_daily_maximum = 100, transfer_daily_count = NULL,
                    transfer_otp_threshold = 100, upi_maximum = 100, upi_fee = .25, account_ifsc_fee = 0, own_account_fee = 0,
                    scheduled_payment_min_lead_seconds = 1, scheduled_payment_max_lead_seconds = 7200,
                    scheduled_payment_max_amount = 100, scheduled_payment_max_count = 10,
                    account_closure_request_validity_hours = 24, account_closure_cooling_days = 90,
                    initial_savings_account_funding = 20, initial_current_account_funding = 20,
                    initial_branch_funding = 5, manager_deactivation_grace_days = 30, initial_trust_score = 50,
                    otp_length = 6, otp_validity_seconds = 300, otp_max_attempts = 5,
                    otp_consumption_seconds = 120, otp_resend_cooldown_seconds = 30,
                    max_beneficiaries = 3, max_custom_upis_per_account = 3
                """).update();
        codes.clear();
        doAnswer(invocation -> {
            String body = invocation.getArgument(2);
            var matcher = OTP_CODE.matcher(body);
            if (matcher.find()) {
                codes.put(invocation.getArgument(0), matcher.group(1));
            }
            return null;
        }).when(email).send(anyString(), anyString(), anyString());
    }

    @Test
    void updatedFundingAndScoreApplyOnlyToNewOpeningsAndInitializations() throws Exception {
        var old = openedCustomer();
        initializeTrustScore(old.actor());
        changePolicy("initialTrustScore", "72");
        changePolicy("initialBranchFunding", "12.34");
        changePolicy("openingFundingPolicy", """
                {"savings":23.45,"current":34.56}
                """);

        UUID newBranch = createBranch.create(admin, key(), "POLICY-BRANCH", "Policy Branch", "Fixture Address",
                actor(UserRole.MANAGER).employeeId()).branchId();
        assertThat(initialBranchPrincipal(newBranch)).isEqualByComparingTo("12.34");
        assertThat(initialBranchPrincipal(branch)).isEqualByComparingTo("5.00");
        var fresh = openedCustomer(newBranch);
        initializeTrustScore(fresh.actor());
        assertThat(score(old.actor())).isEqualTo(50);
        assertThat(score(fresh.actor())).isEqualTo(72);
        assertThat(balance(old.account())).isEqualByComparingTo("20.00");
        assertThat(balance(fresh.account())).isEqualByComparingTo("23.45");
        assertThat(balance(open(fresh.actor(), "CURRENT", newBranch))).isEqualByComparingTo("34.56");
    }

    @Test
    void newGraceAndValidityPeriodsPreserveStoredDeadlines() throws Exception {
        var oldManager = actor(UserRole.MANAGER);
        deactivation.schedule(admin, oldManager.employeeId(), "Fixture deactivation");
        var originalDeadline = deactivation.schedule(admin, oldManager.employeeId(), "Fixture deactivation").deactivationDeadline();
        changePolicy("managerDeactivationGraceDays", "15");
        var preSchedule = Instant.now();
        var fresh = deactivation.schedule(admin, actor(UserRole.MANAGER).employeeId(), "Fixture deactivation");
        assertThat(fresh.deactivationDeadline()).isBetween(preSchedule.plus(Duration.ofDays(15)),
                Instant.now().plus(Duration.ofDays(15)));
        assertThat(deactivation.schedule(admin, oldManager.employeeId(), "Fixture deactivation").deactivationDeadline())
                .isEqualTo(originalDeadline);

        var first = openedCustomer();
        var second = openedCustomer();
        UUID originalRequest = newRequest(first, second, "1.00");
        changePolicy("moneyRequestValidityHours", "7");
        UUID freshRequest = newRequest(first, second, "1.00");
        assertThat(requestValidityHours(originalRequest)).isEqualTo(24);
        assertThat(requestValidityHours(freshRequest)).isEqualTo(7);

        for (var person : List.of(first, second)) {
            UUID current = open(person.actor(), "CURRENT");
            ownTransfer(person, person.account(), current, "20.00").andExpect(status().isCreated());
        }
        var originalClosure = accountClosures.create(first.actor(), first.account(), "Fixture closure", key());
        changePolicy("accountClosurePolicy", """
                {"requestValidityHours":12,"coolingDays":25}
                """);
        var newClosure = accountClosures.create(second.actor(), second.account(), "Fixture closure", key());
        assertThat(Duration.between(newClosure.createdAt(), newClosure.validTill())).isEqualTo(Duration.ofHours(12));
        assertThat(accountClosures.customerDetails(first.actor(), originalClosure.requestId()).validTill())
                .isEqualTo(originalClosure.validTill());
        var approved = accountClosures.decide(manager, branch, originalClosure.requestId(),
                AccountClosures.Decision.APPROVE, null, key());
        assertThat(jdbc.sql("SELECT closure_cooling_ends_at FROM account WHERE id = :id")
                .param("id", first.account()).query(java.time.OffsetDateTime.class).single().toInstant())
                .isEqualTo(approved.reviewedAt().plus(Duration.ofDays(25)));
    }

    @Test
    void policyCapsApplyToNewUpisBeneficiariesAndSchedules() throws Exception {
        var sender = openedCustomer();
        var receiver = openedCustomer();
        var other = openedCustomer();
        UUID custom = customUpi(sender.actor(), sender.account());
        changePolicy("maxCustomUpisPerAccount", "1");
        request(sender.actor(), jsonPost("/api/v1/accounts/" + sender.account() + "/upis", Map.of("prefix", "another-policy-upi"))
                .header("Idempotency-Key", key())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CUSTOM_UPI_LIMIT_REACHED"));
        assertThat(upiAddress(custom)).isNotBlank();
        customUpi(receiver.actor(), receiver.account());

        String beneficiaryPath = "/api/v1/beneficiaries";
        var saved = body(saveBeneficiary(sender, receiver).andExpect(status().isCreated()));
        changePolicy("maxBeneficiaries", "1");
        saveBeneficiary(sender, other).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BENEFICIARY_LIMIT_EXCEEDED"));
        request(sender.actor(), get(beneficiaryPath + "/" + saved.path("beneficiaryId").asString())).andExpect(status().isOk());

        setPin(sender.actor());
        var late = Instant.now().plusSeconds(3600);
        UUID existing = scheduledId(sender, schedulePayload(sender, sender.address(), receiver.address(), late));
        var deadlineBefore = jdbc.sql("SELECT execution_deadline FROM scheduled_payment WHERE id = :id")
                .param("id", existing).query(java.time.OffsetDateTime.class).single();
        changePolicy("scheduledPaymentPolicy", """
                {"minimumLeadSeconds":10,"maximumLeadSeconds":600,"maximumAmount":6,"maximumCount":1}
                """);
        schedule(sender, schedulePayload(sender, sender.address(), receiver.address(), late), key())
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SCHEDULE_TIME_INVALID"));
        schedule(sender, schedulePayload(sender, sender.address(), receiver.address(), Instant.now().plusSeconds(300)), key())
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SCHEDULE_LIMIT_EXCEEDED"));
        schedule(sender, schedulePayload(sender, sender.address(), receiver.address(), Instant.now().plusSeconds(300))
                .put("amount", new BigDecimal("7.00")), key())
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SCHEDULE_LIMIT_EXCEEDED"));
        assertThat(jdbc.sql("SELECT execution_deadline FROM scheduled_payment WHERE id = :id")
                .param("id", existing).query(java.time.OffsetDateTime.class).single()).isEqualTo(deadlineBefore);
        request(sender.actor(), get(SCHEDULES + "/" + existing)).andExpect(status().isOk());
    }

    @Test
    void transferAndOtpWritesReachCurrentDecisionsAndPreserveIssuedChallengeExpiry() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        setPin(payer.actor());
        var request = newRequest(receiver, payer, "5.00");
        setOtpThreshold("1");
        UUID outstanding = openAcceptanceChallenge(payer, request, key());
        var expiryBefore = otpDeadline(outstanding);
        changePolicy("customerOtpPolicy", """
                {"length":7,"validitySeconds":150,"maxAttempts":3,"consumptionSeconds":75,"resendCooldownSeconds":15}
                """);
        var newPayer = openedCustomer();
        setPin(newPayer.actor());
        UUID later = openAcceptanceChallenge(newPayer, newRequest(receiver, newPayer, "5.00"), key());
        assertThat(latestCode(newPayer.actor()).length()).isEqualTo(7);
        assertThat(otpDeadline(later)).isBefore(expiryBefore);
        assertThat(otpDeadline(outstanding)).isEqualTo(expiryBefore);

        changePolicy("transferPolicy", """
                {"minimum":1,"maximum":10,"dailyMaximum":10,"dailyCount":1,"otpThreshold":10,
                 "accountIfsc":{"maximum":null,"fee":0},"ownAccount":{"maximum":null,"fee":0},
                 "upi":{"maximum":6,"fee":1.50}}
                """);
        directUpi(payer, receiver, "7.00", key(), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TRANSFER_LIMIT_EXCEEDED"));
        directUpi(payer, receiver, "5.00", key(), null).andExpect(status().isCreated());
        assertThat(balance(payer.account())).isEqualByComparingTo("13.50");
        assertThat(balance(receiver.account())).isEqualByComparingTo("25.00");
        directUpi(payer, receiver, "2.00", key(), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TRANSFER_LIMIT_EXCEEDED"));
    }

    private void changePolicy(String setting, String value) throws Exception {
        String path = "/api/v1/admin/configuration/settings/" + setting;
        long version = body(request(admin, get(path)).andExpect(status().isOk())).path("version").asLong();
        var payload = json.createObjectNode().put("expectedVersion", version).put("reason", "Test future workflow terms");
        payload.set("value", json.readTree(value));
        request(admin, patch(path).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", key())
                .content(json.writeValueAsBytes(payload))).andExpect(status().isOk());
    }

    private BigDecimal initialBranchPrincipal(UUID branchId) {
        return jdbc.sql("SELECT f.amount FROM branch_initial_funding b JOIN financial_transaction f ON f.id = b.financial_transaction_id WHERE b.branch_id = :id")
                .param("id", branchId).query(BigDecimal.class).single();
    }

    private void initializeTrustScore(Fixture customer) {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> trustScores.initialize(customer.customerId()));
    }

    private int score(Fixture customer) {
        return jdbc.sql("SELECT current_score FROM trust_score WHERE customer_id = :id")
                .param("id", customer.customerId()).query(Integer.class).single();
    }

    private long requestValidityHours(UUID id) {
        return jdbc.sql("SELECT (extract(epoch FROM valid_till - created_at) / 3600)::bigint FROM money_request WHERE id = :id")
                .param("id", id).query(Long.class).single();
    }

    private Instant otpDeadline(UUID challengeId) {
        return jdbc.sql("SELECT expires_at FROM otp_challenge WHERE challenge_reference = :id")
                .param("id", challengeId).query(java.time.OffsetDateTime.class).single().toInstant();
    }

    private ResultActions saveBeneficiary(Participant owner, Participant recipient) throws Exception {
        String path = "/api/v1/beneficiaries";
        var target = jdbc.sql("""
                SELECT a.account_number, b.ifsc FROM account a JOIN branch b ON a.branch_id = b.id WHERE a.id = :id
                """).param("id", recipient.account()).query((row, index) ->
                    Map.of("accountNumber", row.getString("account_number"), "ifsc", row.getString("ifsc"))).single();
        var verified = body(request(owner.actor(), jsonPost(path + "/verify-recipient", target)).andExpect(status().isOk()));
        var challengeId = UUID.fromString(verified.path("challengeId").asString());
        verifyOtp(owner.actor(), path, challengeId, latestCode(owner.actor())).andExpect(status().isOk());
        return request(owner.actor(), jsonPost(path, Map.of("verificationId", verified.path("verificationId").asString(),
                "verificationChallengeId", challengeId.toString())));
    }

    @Test
    void scheduledOtpVerificationAndReplayDoNotCreateAnotherInstruction() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        setPin(payer.actor());
        setOtpThreshold("1");
        var payload = schedulePayload(payer, payer.address(), receiver.address(), Instant.now().plusSeconds(3600));
        var key = key();
        var before = financialCounts();
        UUID challenge = challenge(body(schedule(payer, payload, key).andExpect(status().isAccepted()).andReturn()));

        verifyOtp(payer.actor(), SCHEDULES, challenge, latestCode(payer.actor())).andExpect(status().isOk());

        assertThat(otpStatus(challenge)).isEqualTo("VERIFIED");
        assertThat(jdbc.sql("SELECT count(*) FROM scheduled_payment WHERE source_customer_id = :customer")
                .param("customer", payer.actor().customerId()).query(Long.class).single()).isZero();
        var created = body(schedule(payer, payload.deepCopy().put("verificationChallengeId", challenge.toString()), key)
                .andExpect(status().isCreated()).andReturn());
        UUID id = UUID.fromString(created.path("id").asString());
        assertThat(otpStatus(challenge)).isEqualTo("CONSUMED");
        assertThat(desiredScheduleState(id)).isEqualTo("PRESENT:1");
        request(receiver.actor(), get(SCHEDULES + "/" + id)).andExpect(status().isNotFound());
        request(receiver.actor(), delete(SCHEDULES + "/" + id)).andExpect(status().isNotFound());
        request(manager, get(SCHEDULES + "/" + id)).andExpect(status().isForbidden());
        request(payer.actor(), delete(SCHEDULES + "/" + id)).andExpect(status().isNoContent());

        assertThat(body(schedule(payer, payload, key).andExpect(status().isCreated()).andReturn())).isEqualTo(created);
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.SCHEDULE_CREATED, id, payer.actor().userId());
        NotificationAssertions.expect(jdbc, NotificationType.SCHEDULE_REMOVED, id, payer.actor().userId());
        assertThat(desiredScheduleState(id)).isEqualTo("ABSENT:2");
        assertThat(financialCounts()).isEqualTo(before);
    }

    @Test
    void keepsTheScheduledPaymentBindingAndDeadlineWhenItsSourceAccountMoves() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        setPin(payer.actor());
        UUID id = scheduledId(payer, schedulePayload(payer, payer.address(), receiver.address(), Instant.now().plusSeconds(3600)));
        String snapshot = """
                SELECT to_jsonb(s)::text FROM scheduled_payment s WHERE id = :id
                """;
        String before = jdbc.sql(snapshot).param("id", id).query(String.class).single();
        var move = new TransactionTemplate(transactions).execute(tx ->
                relocation.relocate(null, payer.actor().customerId(), payer.account(), branch, secondBranch));
        assertThat(move).isInstanceOf(RelocateAccount.Relocated.class);
        scheduledExecution.execute(id);
        assertThat(jdbc.sql(snapshot).param("id", id).query(String.class).single()).isEqualTo(before);
        assertThat(desiredScheduleState(id)).isEqualTo("PRESENT:1");
        request(payer.actor(), get(SCHEDULES + "/" + id)).andExpect(status().isOk());
    }

    @Test
    void expiredScheduledPaymentProofCannotCreateAnInstruction() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        setPin(payer.actor());
        setOtpThreshold("1");
        var payload = schedulePayload(payer, payer.address(), receiver.address(), Instant.now().plusSeconds(3600));
        String key = key();
        UUID proof = challenge(body(schedule(payer, payload, key).andExpect(status().isAccepted()).andReturn()));
        verifyOtp(payer.actor(), SCHEDULES, proof, latestCode(payer.actor())).andExpect(status().isOk());
        jdbc.sql("UPDATE otp_challenge SET expires_at = verified_at + interval '1 microsecond' WHERE challenge_reference = :id")
                .param("id", proof).update();

        var replacement = schedule(payer, payload.put("verificationChallengeId", proof.toString()), key)
                .andExpect(status().isAccepted()).andReturn();

        assertThat(challenge(body(replacement))).isNotEqualTo(proof);
        assertThat(jdbc.sql("SELECT count(*) FROM scheduled_payment WHERE source_customer_id = :customer")
                .param("customer", payer.actor().customerId()).query(Long.class).single()).isZero();
    }

    @Test
    void suspensionAndClosureWriteDurableAbsenceOnlyForAffectedOutgoingPayments() throws Exception {
        var owner = openedCustomer();
        var peer = openedCustomer();
        setPin(owner.actor());
        setPin(peer.actor());
        var at = Instant.now().plusSeconds(1800);
        UUID outgoing = scheduledId(owner, schedulePayload(owner, owner.address(), peer.address(), at));
        UUID incoming = scheduledId(peer, schedulePayload(peer, peer.address(), owner.address(), at));
        assertThatThrownBy(() -> accountLifecycle.start(owner.actor(), owner.account(), Operation.SUSPEND,
                1, key(), "127.0.0.1")).isInstanceOfSatisfying(ApexBankException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo("ACCOUNT_SUSPENSION_NOT_ALLOWED"));

        accountLifecycle.changeManager(manager, branch, owner.account(), Operation.SUSPEND, Duration.ofHours(1),
                "Fixture suspension", key());
        assertThat(desiredScheduleState(outgoing)).isEqualTo("ABSENT:2");
        assertThat(desiredScheduleState(incoming)).isEqualTo("PRESENT:1");

        accountLifecycle.changeManager(manager, branch, owner.account(), Operation.REACTIVATE, null, null, key());
        UUID another = open(owner.actor(), "CURRENT");
        var internal = body(ownTransfer(owner, owner.account(), another, "20.00").andExpect(status().isCreated()));
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        NotificationAssertions.expect(jdbc, NotificationType.TRANSACTION_SUCCESS,
                NotificationAssertions.transaction(jdbc, internal.get("transactionReference").asString()), owner.actor().userId());
        UUID beforeClosure = scheduledId(owner, schedulePayload(owner, owner.address(), peer.address(), at));
        UUID request = accountClosures.create(owner.actor(), owner.account(), "Fixture closure", key()).requestId();
        assertThat(desiredScheduleState(beforeClosure)).isEqualTo("PRESENT:1");
        accountClosures.decide(manager, branch, request, AccountClosures.Decision.APPROVE, null, key());
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.ACCOUNT_SUSPENDED, owner.account(), owner.actor().userId());
        NotificationAssertions.expect(jdbc, NotificationType.ACCOUNT_REACTIVATED, owner.account(), owner.actor().userId());
        NotificationAssertions.expect(jdbc, NotificationType.ACCOUNT_CLOSURE_DECIDED, request, owner.actor().userId());

        assertThat(desiredScheduleState(beforeClosure)).isEqualTo("ABSENT:2");
        assertThat(desiredScheduleState(incoming)).isEqualTo("PRESENT:1");
    }

    @Test
    void confirmedSourceUpiDeletionWritesAbsenceAndReusedReceiverStaysInvalid() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        var unrelated = openedCustomer();
        setPin(payer.actor());
        String prefix = "schedule-" + key().substring(0, 10);
        UUID source = customUpi(payer.actor(), payer.account());
        UUID original = customUpi(receiver.actor(), receiver.account(), prefix);
        String sourceAddress = upiAddress(source);
        String recipientAddress = upiAddress(original);
        var at = Instant.now().plusSeconds(5);
        UUID outgoing = scheduledId(payer, schedulePayload(payer, sourceAddress, receiver.address(), at.plusSeconds(3600)));
        UUID incoming = scheduledId(payer, schedulePayload(payer, payer.address(), recipientAddress, at));

        request(payer.actor(), delete("/api/v1/upis/" + source)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCHEDULED_PAYMENT_DELETION_CONFIRMATION_REQUIRED"));
        assertThat(desiredScheduleState(outgoing)).isEqualTo("PRESENT:1");
        request(payer.actor(), delete("/api/v1/upis/" + source + "?confirmScheduledPaymentDeletion=true"))
                .andExpect(status().isNoContent());
        assertThat(desiredScheduleState(outgoing)).isEqualTo("ABSENT:2");
        customUpis.delete(receiver.actor(), original);
        assertThat(customUpi(unrelated.actor(), unrelated.account(), prefix)).isNotEqualTo(original);
        assertThat(desiredScheduleState(incoming)).isEqualTo("PRESENT:1");

        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql("""
                SELECT scheduled_at <= clock_timestamp() FROM scheduled_payment WHERE id = :id
                """).param("id", incoming).query(Boolean.class).single());
        var before = financialCounts();
        scheduledExecution.execute(incoming);
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.SCHEDULE_REMOVED, outgoing, payer.actor().userId());
        NotificationAssertions.expect(jdbc, NotificationType.SCHEDULE_RECIPIENT_INVALID, incoming, payer.actor().userId());
        assertThat(jdbc.sql("SELECT message FROM notification WHERE type = 'SCHEDULE_RECIPIENT_INVALID' AND reference_id = :id")
                .param("id", incoming).query(String.class).single()).contains("UPI ID or phone-based address")
                .doesNotContain(recipientAddress);
        assertThat(desiredScheduleState(incoming)).isEqualTo("ABSENT:2");
        assertThat(jdbc.sql("SELECT reason FROM audit_log WHERE entity_id = :id").param("id", incoming.toString())
                .query(String.class).list()).contains("RECIPIENT_ADDRESS_CHANGED");
        assertThat(financialCounts()).isEqualTo(before);
    }

    private UUID scheduledId(Participant payer, ObjectNode payload) throws Exception {
        var response = body(schedule(payer, payload, key()).andExpect(status().isCreated()).andReturn());
        return UUID.fromString(response.path("id").asString());
    }

    private ResultActions schedule(Participant payer, ObjectNode payload, String key) throws Exception {
        return request(payer.actor(), jsonPost(SCHEDULES, payload).header("Idempotency-Key", key));
    }

    private ObjectNode schedulePayload(Participant payer, String source, String recipient, Instant at) {
        var payload = json.createObjectNode().put("sourceAccountId", payer.account().toString())
                .put("sourceUpiId", source).put("scheduledAt", at.truncatedTo(ChronoUnit.MICROS).toString())
                .put("upiPin", PIN).put("amount", new BigDecimal("5.00"));
        payload.putObject("recipient").put("type", "UPI_ID").put("value", recipient);
        return payload;
    }

    private String desiredScheduleState(UUID id) {
        return jdbc.sql("SELECT desired_state || ':' || revision FROM scheduled_payment_sync WHERE scheduled_payment_id = :id")
                .param("id", id).query(String.class).single();
    }

    private String upiAddress(UUID id) {
        return jdbc.sql("SELECT upi_address FROM upi WHERE id = :id").param("id", id).query(String.class).single();
    }

    @Test
    void createsFromExplicitCustomUpiAndSupportsBothPayerAddressesWithoutFinancialEffects() throws Exception {
        var requester = openedCustomer();
        UUID receivingAccount = open(requester.actor(), "CURRENT");
        UUID receivingUpi = customUpi(requester.actor(), receivingAccount);
        var payer = openedCustomer();
        var counts = financialCounts();
        var balances = balances(requester.account(), receivingAccount, payer.account());

        var verification = json.createObjectNode().put("transferMethod", "UPI").put("upiAddress", payer.address());
        request(requester.actor(), post("/api/v1/transfers/verify-recipient").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(verification))).andExpect(status().isOk());
        var outgoing = body(create(requester.actor(), upiPayload(receivingUpi, payer.address()), key())
                .andExpect(status().isCreated()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store")));
        var receivingNumber = jdbc.sql("SELECT account_number FROM account WHERE id = :id")
                .param("id", receivingAccount).query(String.class).single();
        assertThat(outgoing.path("status").asString()).isEqualTo("PENDING");
        assertThat(outgoing.path("direction").asString()).isEqualTo("OUTGOING");
        assertThat(outgoing.path("active").asBoolean()).isTrue();
        assertThat(outgoing.path("remark").asString()).isEqualTo("Dinner share");
        assertThat(outgoing.path("amount").decimalValue()).isEqualByComparingTo("5.25");
        assertThat(outgoing.path("receiver").path("accountNumber").asString()).isEqualTo(receivingNumber);
        assertThat(outgoing.path("payer").path("customerId").asString()).isEqualTo(payer.actor().customerId().toString());
        assertThat(outgoing.path("payer").path("displayName").asString()).isNotBlank();
        UUID id = id(outgoing);
        assertThat(jdbc.sql("SELECT requester_upi_id FROM money_request WHERE id = :id")
                .param("id", id).query(UUID.class).single()).isEqualTo(receivingUpi);
        assertThat(jdbc.sql("SELECT requester_account_id FROM money_request WHERE id = :id")
                .param("id", id).query(UUID.class).single()).isEqualTo(receivingAccount);

        var phone = json.createObjectNode().put("requesterUpiId", receivingUpi.toString())
                .put("payerPhoneNumber", payer.actor().phone()).put("amount", new BigDecimal("1.10"));
        create(requester.actor(), phone, key()).andExpect(status().isCreated())
                .andExpect(jsonPath("$.payer.upiAddress").value(payer.address()));
        assertThat(financialCounts()).isEqualTo(counts);
        assertThat(balances(requester.account(), receivingAccount, payer.account())).isEqualTo(balances);
    }

    @Test
    void listsBothDirectionsByDefaultWithStablePagingAndScopesDetailReads() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        var stranger = openedCustomer();
        UUID first = id(body(create(requester.actor(), upiPayload(requester.upi(), payer.address()), key())
                .andExpect(status().isCreated())));
        UUID second = id(body(create(payer.actor(), upiPayload(payer.upi(), requester.address()), key())
                .andExpect(status().isCreated())));

        request(requester.actor(), get(PATH).param("status", "PENDING").param("pageSize", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.items[0].moneyRequestId").value(second.toString()))
                .andExpect(jsonPath("$.items[0].receiver.accountNumber").doesNotExist());
        request(requester.actor(), get(PATH).param("page", "1").param("pageSize", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].moneyRequestId").value(first.toString()));
        request(requester.actor(), get(PATH).param("direction", "OUTGOING"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].moneyRequestId").value(first.toString()));
        request(payer.actor(), get(PATH).param("direction", "INCOMING"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].moneyRequestId").value(first.toString()));
        request(payer.actor(), get(PATH + "/" + first)).andExpect(status().isOk())
                .andExpect(jsonPath("$.direction").value("INCOMING"))
                .andExpect(jsonPath("$.receiver.accountNumber").doesNotExist());
        request(requester.actor(), get(PATH + "/" + first)).andExpect(status().isOk())
                .andExpect(jsonPath("$.receiver.accountNumber").isString());
        request(stranger.actor(), get(PATH)).andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        for (UUID unknown : List.of(first, UUID.randomUUID())) {
            request(stranger.actor(), get(PATH + "/" + unknown)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("MONEY_REQUEST_NOT_FOUND"));
        }
    }

    @Test
    void retainsExactCreationResultThroughPolicyChangesExpiryAndDeletion() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        String key = key();
        var input = upiPayload(requester.upi(), payer.address());
        var original = body(create(requester.actor(), input, key).andExpect(status().isCreated()));
        Instant created = Instant.parse(original.path("createdAt").asString());
        assertThat(Instant.parse(original.path("validTill").asString())).isEqualTo(created.plus(24, ChronoUnit.HOURS));

        jdbc.sql("UPDATE bank_configuration SET money_request_validity_hours = NULL").update();
        create(requester.actor(), input, key()).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("MONEY_REQUEST_POLICY_UNAVAILABLE"));
        var equivalent = upiPayload(requester.upi(), payer.address().toUpperCase(Locale.ROOT))
                .put("amount", new BigDecimal("5.250")).put("remark", "Dinner share");
        assertThat(body(create(requester.actor(), equivalent, key).andExpect(status().isCreated()))).isEqualTo(original);
        create(requester.actor(), input.deepCopy().put("amount", 6), key).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        UUID id = id(original);
        jdbc.sql("UPDATE money_request SET created_at = now() - interval '2 days', valid_till = now() WHERE id = :id")
                .param("id", id).update();
        request(requester.actor(), get(PATH)).andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        request(payer.actor(), get(PATH + "/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false)).andExpect(jsonPath("$.status").value("PENDING"));
        jdbc.sql("DELETE FROM money_request WHERE id = :id").param("id", id).update();
        assertThat(body(create(requester.actor(), input, key).andExpect(status().isCreated()))).isEqualTo(original);
        request(requester.actor(), get(PATH + "/" + id)).andExpect(status().isNotFound());

        jdbc.sql("UPDATE bank_configuration SET money_request_validity_hours = 72").update();
        var newer = body(create(requester.actor(), input, key()).andExpect(status().isCreated()));
        Instant newerCreated = Instant.parse(newer.path("createdAt").asString());
        assertThat(Instant.parse(newer.path("validTill").asString())).isEqualTo(newerCreated.plus(72, ChronoUnit.HOURS));
    }

    @Test
    void validatesOwnershipPayerAvailabilityAndSelfRequestsAcrossDifferentAccounts() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        var reserved = actor(UserRole.CUSTOMER);
        create(requester.actor(), upiPayload(payer.upi(), payer.address()), key()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("UPI_NOT_FOUND"));
        UUID other = open(requester.actor(), "CURRENT");
        UUID custom = customUpi(requester.actor(), other);
        create(requester.actor(), upiPayload(custom, requester.address()), key()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MONEY_REQUEST_SELF_REQUEST"));
        create(requester.actor(), upiPayload(requester.upi(), reserved.phone() + "@money-requests.test"), key())
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("MONEY_REQUEST_PAYER_NOT_FOUND"));
        create(requester.actor(), upiPayload(requester.upi(), "not-a-upi"), key()).andExpect(status().isBadRequest());

        suspend(payer.account());
        create(requester.actor(), upiPayload(requester.upi(), payer.address()), key()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("MONEY_REQUEST_PAYER_NOT_FOUND"));
        var available = openedCustomer();
        suspend(requester.account());
        create(requester.actor(), upiPayload(requester.upi(), available.address()), key()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUESTER_ACCOUNT_UNAVAILABLE"));
        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :id").param("id", available.actor().userId()).update();
        create(requester.actor(), upiPayload(custom, available.address()), key()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("MONEY_REQUEST_PAYER_NOT_FOUND"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1.00", "0.001", "100000000000000000.00", "\"5.25\"", "null"})
    void rejectsInvalidAndOutOfRangeAmounts(String amount) throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        var input = upiPayload(requester.upi(), payer.address()).set("amount", json.readTree(amount));
        create(requester.actor(), input, key()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MONEY_REQUEST_INVALID_AMOUNT"));
    }

    @Test
    void enforcesStrictParametersIdempotencyHeaderAndCustomerRole() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        var input = upiPayload(requester.upi(), payer.address());
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(input)))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        for (Fixture employee : List.of(admin, manager)) {
            create(employee, input, key()).andExpect(status().isForbidden());
            request(employee, get(PATH)).andExpect(status().isForbidden());
            request(employee, get(PATH + "/" + key())).andExpect(status().isForbidden());
        }
        create(requester.actor(), input.deepCopy().put("payerPhoneNumber", payer.actor().phone()), key())
                .andExpect(status().isBadRequest());
        create(requester.actor(), input, "with spaces").andExpect(status().isBadRequest());
        request(requester.actor(), post(PATH).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(input)))
                .andExpect(status().isBadRequest());
        request(requester.actor(), get(PATH).param("direction", "INCOMING", "OUTGOING"))
                .andExpect(status().isBadRequest());
        request(requester.actor(), get(PATH).param("status", "EXPIRED")).andExpect(status().isBadRequest());
    }

    @Test
    void concurrentIdenticalCreatesCommitOneRowAndOneAuditEvent() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        var input = upiPayload(requester.upi(), payer.address());
        String key = key();
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> {
                start.await();
                return body(create(requester.actor(), input, key).andExpect(status().isCreated()));
            });
            var second = workers.submit(() -> {
                start.await();
                return body(create(requester.actor(), input, key).andExpect(status().isCreated()));
            });
            start.countDown();
            var result = first.get(15, TimeUnit.SECONDS);
            assertThat(second.get(15, TimeUnit.SECONDS)).isEqualTo(result);
            assertThat(jdbc.sql("SELECT count(*) FROM money_request WHERE requester_customer_id = :id")
                    .param("id", requester.actor().customerId()).query(Long.class).single()).isOne();
            assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_type = 'MONEY_REQUEST' AND entity_id = :id")
                    .param("id", id(result).toString()).query(Long.class).single()).isOne();
        }
    }

    @Test
    void requestsInOppositeDirectionsShareTheSameLockOrder() throws Exception {
        var first = openedCustomer();
        var second = openedCustomer();
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var fromFirst = workers.submit(() -> {
                start.await();
                return id(body(create(first.actor(), upiPayload(first.upi(), second.address()), key())
                        .andExpect(status().isCreated())));
            });
            var fromSecond = workers.submit(() -> {
                start.await();
                return id(body(create(second.actor(), upiPayload(second.upi(), first.address()), key())
                        .andExpect(status().isCreated())));
            });
            start.countDown();
            assertThat(fromFirst.get(15, TimeUnit.SECONDS)).isNotEqualTo(fromSecond.get(15, TimeUnit.SECONDS));
        }
    }

    @Test
    void rejectsAnAddressRemappedWhileTheCreationWaitsForThePayer() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        UUID newDestination = open(payer.actor(), "CURRENT");
        var input = upiPayload(requester.upi(), payer.address());
        String key = key();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var waiting = new TransactionTemplate(transactions).execute(tx -> {
                phoneUpi.map(payer.actor(), newDestination);
                var future = worker.submit(() -> create(requester.actor(), input, key));
                awaitBlockedDatabaseOperation();
                return future;
            });
            waiting.get(15, TimeUnit.SECONDS).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("MONEY_REQUEST_PAYER_NOT_FOUND"));
        }

        request(requester.actor(), get(PATH)).andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        create(requester.actor(), input, key).andExpect(status().isCreated());
    }

    private void awaitBlockedDatabaseOperation() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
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
        throw new AssertionError("The competing operation did not wait for the fixture transaction");
    }

    @Test
    void deletionOfCustomUpiClearsReferenceAndConstraintsProtectPendingSnapshots() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        UUID custom = customUpi(requester.actor(), requester.account());
        UUID id = id(body(create(requester.actor(), upiPayload(custom, payer.address()), key()).andExpect(status().isCreated())));
        for (String invalid : List.of("amount = 0", "amount = 'NaN'", "payer_customer_id = requester_customer_id",
                "valid_till = 'infinity'", "created_at = '-infinity'", "requester_upi_snapshot = ' '", "status = 'PAID'")) {
            assertThatThrownBy(() -> jdbc.sql("UPDATE money_request SET " + invalid + " WHERE id = :id")
                    .param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> jdbc.sql("UPDATE money_request SET requester_upi_id = :foreign WHERE id = :id")
                .param("foreign", payer.upi()).param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE money_request SET requester_account_id = :foreign WHERE id = :id")
                .param("foreign", payer.account()).param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);

        request(requester.actor(), delete("/api/v1/upis/" + custom)).andExpect(status().isNoContent());
        assertThat(jdbc.sql("""
                SELECT requester_upi_id IS NULL AND requester_upi_snapshot LIKE 'fixture-%'
                    AND requester_account_id = :account FROM money_request WHERE id = :id
                """).param("id", id).param("account", requester.account()).query(Boolean.class).single()).isTrue();
    }

    @Test
    void migratesAnExistingV40SchemaAndValidatesAPristineSchema() {
        String schema = "money_request_upgrade_" + key().replace("-", "");
        var config = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            var original = config.target("40").load();
            assertThat(original.migrate().migrationsExecuted).isEqualTo(40);
            jdbc.sql("""
                    INSERT INTO %s.bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                        otp_consumption_seconds, otp_resend_cooldown_seconds, created_at, updated_at)
                    VALUES (1, 7, 300, 5, 120, 30, now(), now())
                    """.formatted(schema)).update();
            var latest = config.target("41").load();
            assertThat(latest.migrate().migrationsExecuted).isOne();
            latest.validate();
            assertThat(jdbc.sql("SELECT otp_length = 7 AND money_request_validity_hours IS NULL FROM "
                    + schema + ".bank_configuration").query(Boolean.class).single()).isTrue();
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".money_request").query(Long.class).single()).isZero();
            var pristine = Flyway.configure().dataSource(dataSource).load();
            pristine.validate();
            var pristineHistory = pristine.info();
            assertThat(pristineHistory.pending()).isEmpty();
            var latestVersion = java.util.Arrays.stream(pristineHistory.all())
                    .map(org.flywaydb.core.api.MigrationInfo::getVersion)
                    .filter(java.util.Objects::nonNull)
                    .max(java.util.Comparator.naturalOrder()).orElseThrow();
            assertThat(jdbc.sql("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank DESC LIMIT 1")
                    .query(String.class).single()).isEqualTo(latestVersion.getVersion());
        } finally {
            jdbc.sql("DROP SCHEMA " + schema + " CASCADE").update();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void paysFullPrincipalWithFeeAndReplaysAfterDeletion(boolean crossBranch) throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer(crossBranch ? secondBranch : branch);
        String amount = crossBranch ? "5.25" : "4.00";
        jdbc.sql("UPDATE bank_configuration SET transfer_otp_threshold = 5.25").update();
        UUID id = newRequest(receiver, payer, amount);
        UUID source = open(payer.actor(), "CURRENT");
        setPin(payer.actor());
        var reconciliation = new OpeningReconciliation(jdbc);
        var before = reconciliation.state(branch);
        var receiverBefore = reconciliation.state(crossBranch ? secondBranch : branch);
        BigDecimal payerBalance = balance(source);
        BigDecimal receiverBalance = balance(receiver.account());
        String key = key();

        var paid = body(accept(payer.actor(), id, source, PIN, key, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAID")).andExpect(jsonPath("$.processedAt").isString())
                .andExpect(jsonPath("$.failureReason").doesNotExist()).andExpect(jsonPath("$.upiPin").doesNotExist()));
        String transaction = paid.path("transactionId").asString();
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.MONEY_REQUEST_CREATED, id, payer.actor().userId());
        NotificationAssertions.expect(jdbc, NotificationType.MONEY_REQUEST_RESOLVED, id, receiver.actor().userId());
        assertThat(paid.path("amount").decimalValue()).isEqualByComparingTo(amount);
        assertThat(balance(source)).isEqualByComparingTo(payerBalance.subtract(new BigDecimal(amount)).subtract(new BigDecimal(".25")));
        assertThat(balance(receiver.account())).isEqualByComparingTo(receiverBalance.add(new BigDecimal(amount)));
        assertThat(balance(payer.account())).isEqualByComparingTo("20");
        assertThat(jdbc.sql("""
                SELECT transaction_type = 'ACCOUNT_TRANSFER' AND payment_method = 'UPI' AND fee_amount = .25
                    AND amount = :amount AND remark = 'Dinner share'
                FROM financial_transaction WHERE transaction_reference = :ref
                """).param("ref", transaction).param("amount", new BigDecimal(amount)).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("""
                SELECT count(*) FROM transaction_account_effect effect
                JOIN financial_transaction f ON f.id = effect.financial_transaction_id
                WHERE f.transaction_reference = :ref
                """).param("ref", transaction).query(Long.class).single()).isEqualTo(2);
        assertThat(reconciliation.state(branch).branchMovements()).isEqualTo(before.branchMovements() + (crossBranch ? 2 : 1));
        assertThat(reconciliation.state(branch).deposits()).isEqualByComparingTo(before.deposits()
                .subtract(crossBranch ? new BigDecimal(amount).add(new BigDecimal(".25")) : new BigDecimal(".25")));
        if (crossBranch) {
            assertThat(reconciliation.state(secondBranch).deposits())
                    .isEqualByComparingTo(receiverBefore.deposits().add(new BigDecimal(amount)));
        }
        assertThat(reconciliation.state(branch).central()).isEqualByComparingTo(before.central());
        assertThat(reconciliation.state(branch).branchFunds()).isEqualByComparingTo(before.branchFunds());
        request(receiver.actor(), get(PATH + "/" + id)).andExpect(status().isNotFound());
        request(receiver.actor(), get("/api/v1/transactions/" + transaction)).andExpect(status().isOk())
                .andExpect(jsonPath("$.accountEffects[0].direction").value("CREDIT"));
        request(payer.actor(), get("/api/v1/transactions/" + transaction)).andExpect(status().isOk())
                .andExpect(jsonPath("$.accountEffects[0].direction").value("DEBIT"));

        assertThat(body(accept(payer.actor(), id, source, PIN, key, null).andExpect(status().isOk()))).isEqualTo(paid);
        accept(payer.actor(), id, source, PIN, key(), null).andExpect(status().isNotFound());
        accept(payer.actor(), id, payer.account(), PIN, key, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        reconciliation.verifyTransfers();
    }

    @Test
    void bindsOtpToTheRequestSourceKeyAndAcceptanceIntent() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer(secondBranch);
        setPin(payer.actor());
        UUID otherSource = open(payer.actor(), "CURRENT");
        UUID id = newRequest(receiver, payer, "5.01");
        UUID otherId = newRequest(receiver, payer, "5.01");
        setOtpThreshold("5.00");
        String key = key();
        var before = financialCounts();
        UUID challenge = openAcceptanceChallenge(payer, id, key);
        String acceptanceCode = latestCode(payer.actor());

        var immediate = directUpi(payer, receiver, "5.01", key, null);
        UUID immediateChallenge = challenge(body(immediate.andExpect(status().isAccepted())));
        assertThat(immediateChallenge).isNotEqualTo(challenge);
        String immediateCode = latestCode(payer.actor());
        verifyOtp(payer.actor(), "/api/v1/transfers", challenge, acceptanceCode).andExpect(status().isForbidden());
        verifyOtp(payer.actor(), PATH, immediateChallenge, immediateCode).andExpect(status().isForbidden());
        accept(payer.actor(), id, payer.account(), PIN, key, challenge).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSFER_AUTHENTICATION"));
        verifyOtp(payer.actor(), PATH, challenge, wrongCode(acceptanceCode)).andExpect(status().isBadRequest());
        verifyOtp(payer.actor(), PATH, challenge, acceptanceCode).andExpect(status().isOk());
        verifyOtp(payer.actor(), "/api/v1/transfers", immediateChallenge, immediateCode).andExpect(status().isOk());

        accept(payer.actor(), id, otherSource, PIN, key, challenge).andExpect(status().isForbidden());
        accept(payer.actor(), otherId, payer.account(), PIN, key, challenge).andExpect(status().isForbidden());
        accept(payer.actor(), id, payer.account(), PIN, key(), challenge).andExpect(status().isForbidden());
        accept(payer.actor(), id, payer.account(), PIN, key, immediateChallenge).andExpect(status().isForbidden());
        directUpi(payer, receiver, "5.01", key, challenge).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRANSFER_AUTHENTICATION_REQUIRED"));
        assertThat(financialCounts()).isEqualTo(before);

        var paid = body(accept(payer.actor(), id, payer.account(), PIN, key, challenge).andExpect(status().isOk()));
        assertThat(otpStatus(challenge)).isEqualTo("CONSUMED");
        assertThat(otpStatus(immediateChallenge)).isEqualTo("VERIFIED");
        assertThat(body(accept(payer.actor(), id, payer.account(), PIN, key, null).andExpect(status().isOk()))).isEqualTo(paid);
        accept(payer.actor(), otherId, payer.account(), PIN, key(), challenge).andExpect(status().isForbidden());
        request(receiver.actor(), get(PATH + "/" + otherId)).andExpect(status().isOk());
        new OpeningReconciliation(jdbc).verifyTransfers();
    }

    @Test
    void rejectsExpiredOtpAndProofsPredatingAuthenticationOrPinChanges() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        setPin(payer.actor());
        UUID id = newRequest(receiver, payer, "2");
        setOtpThreshold("1");
        var before = financialCounts();

        String expiredKey = key();
        UUID expired = verifiedAcceptanceChallenge(payer, id, expiredKey);
        jdbc.sql("UPDATE otp_challenge SET expires_at = verified_at + interval '1 microsecond' WHERE challenge_reference = :id")
                .param("id", expired).update();
        accept(payer.actor(), id, payer.account(), PIN, expiredKey, expired).andExpect(status().isForbidden());

        String authKey = key();
        UUID oldAuth = verifiedAcceptanceChallenge(payer, id, authKey);
        jdbc.sql("UPDATE user_account SET auth_revision = auth_revision + 1 WHERE id = :id")
                .param("id", payer.actor().userId()).update();
        accept(payer.actor(), id, payer.account(), PIN, authKey, oldAuth).andExpect(status().isForbidden());

        String pinKey = key();
        UUID oldPin = verifiedAcceptanceChallenge(payer, id, pinKey);
        configurePin(payer.actor(), "change", Map.of("currentPin", PIN, "newPin", NEXT_PIN));
        accept(payer.actor(), id, payer.account(), NEXT_PIN, pinKey, oldPin).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSFER_AUTHENTICATION"));
        assertThat(financialCounts()).isEqualTo(before);
        request(payer.actor(), get(PATH + "/" + id)).andExpect(status().isOk());
    }

    @Test
    void usesTheExistingPinAttemptBlockBeforeAnyFinancialWork() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        setPin(payer.actor());
        UUID id = newRequest(receiver, payer, "2");
        var before = financialCounts();
        for (int i = 0; i < 2; i++) {
            accept(payer.actor(), id, payer.account(), NEXT_PIN, key(), null).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("INVALID_UPI_PIN"));
        }
        accept(payer.actor(), id, payer.account(), NEXT_PIN, key(), null).andExpect(status().isTooManyRequests());
        accept(payer.actor(), id, payer.account(), PIN, key(), null).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("UPI_PIN_TEMPORARILY_BLOCKED"));
        assertThat(financialCounts()).isEqualTo(before);
    }

    @Test
    void verifiesOwnershipAndDoesNotResolveAnUnavailableOrExpiredRequest() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        var stranger = openedCustomer();
        setPin(payer.actor());
        setPin(receiver.actor());
        setPin(stranger.actor());
        UUID id = newRequest(receiver, payer, "2");
        var before = financialCounts();
        accept(receiver.actor(), id, receiver.account(), PIN, key(), null).andExpect(status().isNotFound());
        accept(stranger.actor(), id, stranger.account(), PIN, key(), null).andExpect(status().isNotFound());
        accept(payer.actor(), id, receiver.account(), PIN, key(), null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOURCE_ACCOUNT_NOT_FOUND"));

        suspend(payer.account());
        accept(payer.actor(), id, payer.account(), PIN, key(), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOURCE_ACCOUNT_NOT_ELIGIBLE"));
        jdbc.sql("UPDATE account SET status = 'ACTIVE', suspended_until = NULL, updated_at = now() WHERE id = :id")
                .param("id", payer.account()).update();
        suspend(receiver.account());
        accept(payer.actor(), id, payer.account(), PIN, key(), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUESTER_ACCOUNT_UNAVAILABLE"));
        request(payer.actor(), get(PATH + "/" + id)).andExpect(status().isOk());
        expireRequest(id);
        accept(payer.actor(), id, payer.account(), PIN, key(), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("MONEY_REQUEST_EXPIRED"));
        accept(stranger.actor(), id, stranger.account(), PIN, key(), null).andExpect(status().isNotFound());
        assertThat(financialCounts()).isEqualTo(before);
    }

    @Test
    void keepsAnInsufficientFundsRequestPendingAndReplaysTheFailedEvent() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        setPin(payer.actor());
        UUID current = open(payer.actor(), "CURRENT");
        UUID id = newRequest(receiver, payer, "21");
        String key = key();
        var reconciliation = new OpeningReconciliation(jdbc);
        var before = reconciliation.state(branch);
        var failed = body(accept(payer.actor(), id, payer.account(), PIN, key, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("FAILED")).andExpect(jsonPath("$.failureReason").value("INSUFFICIENT_FUNDS")));
        request(receiver.actor(), get(PATH + "/" + id)).andExpect(status().isOk());
        assertThat(reconciliation.state(branch)).isEqualTo(before);
        assertThat(body(accept(payer.actor(), id, payer.account(), PIN, key, null).andExpect(status().isConflict()))).isEqualTo(failed);
        ownTransfer(payer, current, payer.account(), "2").andExpect(status().isCreated());
        assertThat(body(accept(payer.actor(), id, payer.account(), PIN, key, null).andExpect(status().isConflict()))).isEqualTo(failed);
        accept(payer.actor(), id, payer.account(), PIN, key(), null).andExpect(status().isOk());
        jdbc.sql("SELECT id FROM financial_transaction WHERE transaction_reference = :ref AND status = 'FAILED'")
                .param("ref", failed.path("transactionId").asString()).query(UUID.class).single();
        reconciliation.verifyTransfers();
    }

    @Test
    void rollsBackPostingOtpConsumptionAndDeletionWhenResolutionAuditFails() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer(secondBranch);
        setPin(payer.actor());
        UUID id = newRequest(receiver, payer, "2");
        setOtpThreshold("1");
        String key = key();
        UUID proof = verifiedAcceptanceChallenge(payer, id, key);
        var before = financialCounts();
        var balances = balances(payer.account(), receiver.account());
        jdbc.sql("""
                CREATE FUNCTION fixture_reject_request_resolution() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.action = 'MONEY_REQUEST_PAID' THEN
                        RAISE EXCEPTION 'fixture rejection of money request resolution audit';
                    END IF;
                    RETURN NEW;
                END;
                $$
                """).update();
        jdbc.sql("""
                CREATE TRIGGER fixture_reject_request_resolution BEFORE INSERT ON audit_log
                FOR EACH ROW EXECUTE FUNCTION fixture_reject_request_resolution()
                """).update();
        try {
            accept(payer.actor(), id, payer.account(), PIN, key, proof).andExpect(status().is5xxServerError());
        } finally {
            jdbc.sql("DROP TRIGGER fixture_reject_request_resolution ON audit_log").update();
            jdbc.sql("DROP FUNCTION fixture_reject_request_resolution()").update();
        }
        assertThat(financialCounts()).isEqualTo(before);
        assertThat(balances(payer.account(), receiver.account())).isEqualTo(balances);
        assertThat(otpStatus(proof)).isEqualTo("VERIFIED");
        request(receiver.actor(), get(PATH + "/" + id)).andExpect(status().isOk());
        accept(payer.actor(), id, payer.account(), PIN, key, proof).andExpect(status().isOk());
        assertThat(otpStatus(proof)).isEqualTo("CONSUMED");
        new OpeningReconciliation(jdbc).verifyTransfers();
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancel", "decline"})
    void resolvesOnlyForTheAuthorizedActorAndReplaysWithoutFinancialEffects(String action) throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        Fixture actor = "cancel".equals(action) ? receiver.actor() : payer.actor();
        Fixture other = actor == receiver.actor() ? payer.actor() : receiver.actor();
        UUID id = newRequest(receiver, payer, "2");
        UUID second = newRequest(receiver, payer, "2");
        var before = financialCounts();
        String key = key();

        terminal(other, id, action, key()).andExpect(status().isNotFound());
        terminal(actor, id, action, key).andExpect(status().isNoContent());
        terminal(actor, id, action, key).andExpect(status().isNoContent());
        terminal(actor, id, action, key()).andExpect(status().isNotFound());
        terminal(actor, second, action, key).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        assertThat(financialCounts()).isEqualTo(before);
        request(actor, get(PATH + "/" + id)).andExpect(status().isNotFound());
    }

    @Test
    void aPayerMappingChangeDoesNotChangeWhoMayPay() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        UUID id = newRequest(receiver, payer, "2");
        UUID newAccount = open(payer.actor(), "CURRENT");
        phoneUpi.map(payer.actor(), newAccount);
        setPin(payer.actor());
        accept(payer.actor(), id, payer.account(), PIN, key(), null).andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void waitsForTheReceivingUpiChangeThenCommitsInvalidation(boolean delete) throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        setPin(payer.actor());
        UUID target = open(receiver.actor(), "CURRENT");
        String prefix = "reuse-" + key().substring(0, 12);
        UUID oldUpi = delete ? customUpi(receiver.actor(), receiver.account(), prefix) : receiver.upi();
        UUID id = id(body(create(receiver.actor(), upiPayload(oldUpi, payer.address()), key()).andExpect(status().isCreated())));
        var before = financialCounts();
        try (var workers = Executors.newSingleThreadExecutor()) {
            var accepting = new TransactionTemplate(transactions).execute(tx -> {
                if (delete) {
                    customUpis.delete(receiver.actor(), oldUpi);
                } else {
                    phoneUpi.map(receiver.actor(), target);
                }
                var pending = workers.submit(() -> accept(payer.actor(), id, payer.account(), PIN, key(), null));
                awaitBlockedDatabaseOperation();
                return pending;
            });
            accepting.get(15, TimeUnit.SECONDS).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("REQUESTER_UPI_CHANGED"));
        }
        request(payer.actor(), get(PATH + "/" + id)).andExpect(status().isNotFound());
        assertThat(financialCounts()).isEqualTo(before);
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.MONEY_REQUEST_RECIPIENT_INVALID, id, receiver.actor().userId());
    }

    @Test
    void cannotRedirectAnOldRequestByReusingTheExactUpiAddress() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        var other = openedCustomer();
        setPin(payer.actor());
        String prefix = "reused-" + key().substring(0, 12);
        UUID original = customUpi(receiver.actor(), receiver.account(), prefix);
        UUID id = id(body(create(receiver.actor(), upiPayload(original, payer.address()), key()).andExpect(status().isCreated())));
        customUpis.delete(receiver.actor(), original);
        assertThat(customUpi(other.actor(), other.account(), prefix)).isNotEqualTo(original);
        var before = financialCounts();
        accept(payer.actor(), id, payer.account(), PIN, key(), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUESTER_UPI_CHANGED"));
        request(receiver.actor(), get(PATH + "/" + id)).andExpect(status().isNotFound());
        assertThat(financialCounts()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"accept", "decline", "cancel"})
    void exactlyOneConcurrentTerminalActionWins(String competingAction) throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        setPin(payer.actor());
        UUID id = newRequest(receiver, payer, "2");
        long before = successfulTransfers();
        var results = race(() -> accept(payer.actor(), id, payer.account(), PIN, key(), null).andReturn(), () -> {
            if ("accept".equals(competingAction)) {
                return accept(payer.actor(), id, payer.account(), PIN, key(), null).andReturn();
            }
            Fixture actor = "cancel".equals(competingAction) ? receiver.actor() : payer.actor();
            return terminal(actor, id, competingAction, key()).andReturn();
        });
        var codes = results.stream().map(result -> result.getResponse().getStatus()).toList();
        assertThat(codes).contains(404);
        assertThat(codes.stream().filter(code -> code == 200 || code == 204)).hasSize(1);
        assertThat(successfulTransfers()).isEqualTo(before + (codes.contains(200) ? 1 : 0));
        request(receiver.actor(), get(PATH + "/" + id)).andExpect(status().isNotFound());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptanceAndOrdinaryTransferShareTheCustomerLimit(boolean countLimit) throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        setPin(payer.actor());
        UUID id = newRequest(receiver, payer, "3");
        if (countLimit) {
            jdbc.sql("UPDATE bank_configuration SET transfer_daily_count = 1").update();
        } else {
            jdbc.sql("UPDATE bank_configuration SET transfer_daily_maximum = 5").update();
        }
        long before = successfulTransfers();
        var results = race(() -> accept(payer.actor(), id, payer.account(), PIN, key(), null).andReturn(),
                () -> directUpi(payer, receiver, "3", key(), null).andReturn());
        int acceptance = results.getFirst().getResponse().getStatus();
        int transfer = results.getLast().getResponse().getStatus();
        assertThat(List.of(acceptance, transfer)).contains(409);
        assertThat((acceptance == 200) ^ (transfer == 201)).isTrue();
        assertThat(body(results.stream().filter(result -> result.getResponse().getStatus() == 409).findFirst().orElseThrow())
                .path("code").asString()).isEqualTo("TRANSFER_LIMIT_EXCEEDED");
        assertThat(successfulTransfers()).isEqualTo(before + 1);
        assertThat(balance(payer.account())).isEqualByComparingTo("16.75");
        assertThat(balance(receiver.account())).isEqualByComparingTo("23");
        new OpeningReconciliation(jdbc).verifyTransfers();
    }

    @Test
    void concurrentAcceptanceAndTransferCannotOverdrawTheSameAccount() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        setPin(payer.actor());
        UUID id = newRequest(receiver, payer, "11");
        long before = successfulTransfers();
        var results = race(() -> accept(payer.actor(), id, payer.account(), PIN, key(), null).andReturn(),
                () -> directUpi(payer, receiver, "11", key(), null).andReturn());
        int acceptance = results.getFirst().getResponse().getStatus();
        int transfer = results.getLast().getResponse().getStatus();
        assertThat(List.of(acceptance, transfer)).contains(409);
        assertThat((acceptance == 200) ^ (transfer == 201)).isTrue();
        assertThat(body(results.stream().filter(result -> result.getResponse().getStatus() == 409).findFirst().orElseThrow())
                .path("failureReason").asString()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(successfulTransfers()).isEqualTo(before + 1);
        assertThat(balance(payer.account())).isEqualByComparingTo("8.75");
        assertThat(balance(receiver.account())).isEqualByComparingTo("31");
        request(receiver.actor(), get(PATH + "/" + id)).andExpect(acceptance == 200 ? status().isNotFound() : status().isOk());
        new OpeningReconciliation(jdbc).verifyTransfers();
    }

    @Test
    void requiresCustomerAuthenticationOnAllResolutionAndVerificationRoutes() throws Exception {
        for (String endpoint : List.of("/" + key() + "/accept", "/" + key() + "/decline",
                "/" + key() + "/cancel", "/challenges/" + key() + "/verify")) {
            mvc.perform(post(PATH + endpoint)).andExpect(status().isUnauthorized());
            for (Fixture employee : List.of(admin, manager)) {
                request(employee, post(PATH + endpoint)).andExpect(status().isForbidden());
            }
        }
    }

    @Test
    void cleanupHonorsBatchSizeSkipsLockedRowsAndPreservesCreationReplay() throws Exception {
        moneyRequests.removeExpiredBatch(MoneyRequests.MAX_EXPIRY_BATCH_SIZE);
        var receiver = openedCustomer();
        var payer = openedCustomer();
        var input = upiPayload(receiver.upi(), payer.address());
        String key = key();
        var original = body(create(receiver.actor(), input, key).andExpect(status().isCreated()));
        UUID oldest = id(original);
        UUID next = newRequest(receiver, payer, "2");
        UUID third = newRequest(receiver, payer, "3");
        UUID live = newRequest(receiver, payer, "4");
        jdbc.sql("""
                UPDATE money_request SET created_at = now() - interval '4 days',
                    valid_till = now() - CASE WHEN id = :oldest THEN interval '3 days'
                        WHEN id = :next THEN interval '2 days' ELSE interval '1 day' END
                WHERE id IN (:ids)
                """).param("oldest", oldest).param("next", next).param("ids", List.of(oldest, next, third)).update();
        var financialBefore = financialCounts();

        try (var workers = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                lockRow("money_request", oldest);
                var cleanup = workers.submit(() -> moneyRequests.removeExpiredBatch(1));
                await().pollInSameThread().atMost(Duration.ofSeconds(8))
                        .until(cleanup::isDone);
                assertThat(cleanup.resultNow()).isOne();
                assertThat(requestExists(oldest)).isTrue();
                assertThat(requestExists(next)).isFalse();
                assertThat(requestExists(third)).isTrue();
            });
        }
        assertThat(moneyRequests.removeExpiredBatch(1)).isOne();
        assertThat(requestExists(oldest)).isFalse();
        assertThat(requestExists(third)).isTrue();
        assertThat(moneyRequests.removeExpiredBatch(MoneyRequests.MAX_EXPIRY_BATCH_SIZE)).isOne();
        assertThat(moneyRequests.removeExpiredBatch(1)).isZero();
        assertThat(requestExists(live)).isTrue();
        assertThat(financialCounts()).isEqualTo(financialBefore);
        assertThat(body(create(receiver.actor(), input, key).andExpect(status().isCreated()))).isEqualTo(original);
        assertThat(requestExists(oldest)).isFalse();
        for (int invalid : List.of(0, MoneyRequests.MAX_EXPIRY_BATCH_SIZE + 1)) {
            assertThatThrownBy(() -> moneyRequests.removeExpiredBatch(invalid)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void acceptanceRechecksExpiryAfterWaitingForTheRequestLock() throws Exception {
        var receiver = openedCustomer();
        var payer = openedCustomer();
        setPin(payer.actor());
        UUID id = newRequest(receiver, payer, "2");
        var before = financialCounts();
        try (var workers = Executors.newSingleThreadExecutor()) {
            var result = new TransactionTemplate(transactions).execute(tx -> {
                lockRow("money_request", id);
                var pending = workers.submit(() -> accept(payer.actor(), id, payer.account(), PIN, key(), null));
                awaitBlockedDatabaseOperation();
                expireRequest(id);
                return pending;
            });
            result.get(15, TimeUnit.SECONDS).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("MONEY_REQUEST_EXPIRED"));
        }
        assertThat(requestExists(id)).isTrue();
        assertThat(financialCounts()).isEqualTo(before);
    }

    @Test
    void cleanupCanWinWhileAcceptanceWaitsForTheReceivingAccount() throws Exception {
        moneyRequests.removeExpiredBatch(MoneyRequests.MAX_EXPIRY_BATCH_SIZE);
        var receiver = openedCustomer();
        var payer = openedCustomer();
        setPin(payer.actor());
        UUID id = newRequest(receiver, payer, "2");
        var before = financialCounts();
        try (var workers = Executors.newSingleThreadExecutor()) {
            var result = new TransactionTemplate(transactions).execute(tx -> {
                lockRow("account", receiver.account());
                var pending = workers.submit(() -> accept(payer.actor(), id, payer.account(), PIN, key(), null));
                awaitBlockedDatabaseOperation();
                expireRequest(id);
                assertThat(moneyRequests.removeExpiredBatch(MoneyRequests.MAX_EXPIRY_BATCH_SIZE)).isOne();
                return pending;
            });
            result.get(15, TimeUnit.SECONDS).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("MONEY_REQUEST_NOT_FOUND"));
        }
        assertThat(requestExists(id)).isFalse();
        assertThat(financialCounts()).isEqualTo(before);
    }

    @Test
    void concurrentAccountSuspensionPreventsSettlementAndPreservesTheRequest() throws Exception {
        var receiver = openedCustomer();
        var payer = openedCustomer();
        setPin(payer.actor());
        UUID id = newRequest(receiver, payer, "2");
        var before = financialCounts();
        try (var workers = Executors.newSingleThreadExecutor()) {
            var result = new TransactionTemplate(transactions).execute(tx -> {
                suspend(receiver.account());
                var pending = workers.submit(() -> accept(payer.actor(), id, payer.account(), PIN, key(), null));
                awaitBlockedDatabaseOperation();
                return pending;
            });
            result.get(15, TimeUnit.SECONDS).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("REQUESTER_ACCOUNT_UNAVAILABLE"));
        }
        assertThat(requestExists(id)).isTrue();
        assertThat(financialCounts()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"account-ifsc", "beneficiary", "own-account", "upi", "phone"})
    void quotesAndSettlesEachImmediatePaymentRail(String method) throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        UUID destination = receiver.account();
        String path = TRANSFERS + "/" + ("beneficiary".equals(method) ? "account-ifsc" : method);
        var fields = paymentFields(payer, "4.25");
        String expectedFee = ".25";
        switch (method) {
            case "account-ifsc" -> {
                jdbc.sql("UPDATE bank_configuration SET account_ifsc_fee = .50").update();
                expectedFee = ".50";
                jdbc.sql("""
                        SELECT a.account_number, b.ifsc FROM account a JOIN branch b ON a.branch_id = b.id WHERE a.id = :id
                        """).param("id", destination).query((row, index) ->
                        fields.put("destinationAccountNumber", row.getString("account_number"))
                                .put("destinationIfsc", row.getString("ifsc"))).single();
            }
            case "beneficiary" -> {
                expectedFee = "0";
                var saved = body(saveBeneficiary(payer, receiver).andExpect(status().isCreated()));
                fields.put("beneficiaryId", saved.path("beneficiaryId").asString());
                request(payer.actor(), jsonPost(path + "/quote", fields)).andExpect(status().isConflict())
                        .andExpect(jsonPath("$.code").value("BENEFICIARY_COOLING"));
                request(receiver.actor(), jsonPost(path + "/quote",
                        fields.deepCopy().put("sourceAccountId", receiver.account().toString())))
                        .andExpect(status().isNotFound());
                jdbc.sql("""
                        UPDATE beneficiary SET created_at = now() - interval '31 minutes',
                            usable_at = now() - interval '1 minute' WHERE id = :id
                        """).param("id", UUID.fromString(saved.path("beneficiaryId").asString())).update();
            }
            case "own-account" -> {
                expectedFee = "0";
                request(payer.actor(), jsonPost(path + "/quote",
                        fields.deepCopy().put("destinationAccountId", receiver.account().toString())))
                        .andExpect(status().isNotFound());
                destination = open(payer.actor(), "CURRENT");
                fields.put("destinationAccountId", destination.toString());
            }
            case "upi" -> fields.put("destinationUpiAddress", receiver.address());
            case "phone" -> fields.put("destinationPhoneNumber", receiver.actor().phone());
            default -> throw new AssertionError(method);
        }
        var before = financialCounts();
        long otpBefore = countOtpChallenges();
        var quote = paymentQuote(payer.actor(), path + "/quote", fields, "4.25", expectedFee);
        assertThat(countOtpChallenges()).isEqualTo(otpBefore);
        assertThat(financialCounts()).isEqualTo(before);

        if ("upi".equals(method) || "phone".equals(method)) {
            setPin(payer.actor());
            fields.put("upiPin", PIN);
        }
        String key = key();
        var receipt = body(quotedPayment(payer.actor(), path, fields, quote, key).andExpect(status().isCreated()));
        assertThat(receipt.path("fees").decimalValue()).isEqualByComparingTo(expectedFee);
        assertThat(balance(payer.account())).isEqualByComparingTo(new BigDecimal("15.75").subtract(new BigDecimal(expectedFee)));
        assertThat(balance(destination)).isEqualByComparingTo("24.25");

        expireQuote(quote);
        assertThat(body(quotedPayment(payer.actor(), path, fields, quote, key).andExpect(status().isCreated()))).isEqualTo(receipt);
        quotedPayment(payer.actor(), path, fields, quote, key()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_QUOTE_REVIEW_REQUIRED"));
    }

    @Test
    void rejectsChangedOrForeignInstructionsAndRevalidatesRecipientMappings() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        var other = openedCustomer();
        String path = TRANSFERS + "/phone";
        var fields = paymentFields(payer, "4.25").put("destinationPhoneNumber", receiver.actor().phone());
        var quote = paymentQuote(payer.actor(), path + "/quote", fields, "4.25", ".25");
        request(manager, jsonPost(path + "/quote", fields)).andExpect(status().isForbidden());
        mvc.perform(jsonPost(path + "/quote", fields)).andExpect(status().isUnauthorized());
        request(payer.actor(), jsonPost(path + "/quote", fields.deepCopy().put("upiPin", PIN)))
                .andExpect(status().isBadRequest());
        request(other.actor(), jsonPost(path + "/quote", fields)).andExpect(status().isNotFound());
        request(payer.actor(), jsonPost(path + "/quote", fields.deepCopy().put("amount", new BigDecimal("4.251"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_TRANSFER_AMOUNT"));

        setPin(payer.actor());
        setPin(other.actor());
        fields.put("upiPin", PIN);
        long before = successfulTransfers();
        for (var changed : List.of(fields.deepCopy().put("amount", 5), fields.deepCopy().put("remark", "Changed"),
                fields.deepCopy().put("destinationPhoneNumber", other.actor().phone()))) {
            requireFreshQuote(quotedPayment(payer.actor(), path, changed, quote, key()));
        }
        requireFreshQuote(quotedPayment(payer.actor(), path, fields, UUID.randomUUID().toString(), key()));
        requireFreshQuote(quotedPayment(other.actor(), path,
                fields.deepCopy().put("sourceAccountId", other.account().toString()), quote, key()));
        phoneUpi.map(receiver.actor(), open(receiver.actor(), "CURRENT"));
        requireFreshQuote(quotedPayment(payer.actor(), path, fields, quote, key()));
        var current = fields.deepCopy();
        current.remove("upiPin");
        String remapped = paymentQuote(payer.actor(), path + "/quote", current, "4.25", ".25");
        suspend(jdbc.sql("SELECT account_id FROM upi WHERE id = :id").param("id", receiver.upi()).query(UUID.class).single());
        quotedPayment(payer.actor(), path, fields, remapped, key()).andExpect(status().isNotFound());
        assertThat(successfulTransfers()).isEqualTo(before);
    }

    @Test
    void rejectsChangedFeesAndExpiredQuotesBeforeConsumingTransferProof() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        setPin(payer.actor());
        String path = TRANSFERS + "/upi";
        var fields = paymentFields(payer, "5.00").put("destinationUpiAddress", receiver.address());
        String quote = paymentQuote(payer.actor(), path + "/quote", fields, "5.00", ".25");
        var submission = fields.deepCopy().put("upiPin", PIN);
        setOtpThreshold("4");
        String key = key();
        var before = financialCounts();
        UUID proof = challenge(body(quotedPayment(payer.actor(), path, submission, quote, key).andExpect(status().isAccepted())));
        verifyOtp(payer.actor(), TRANSFERS, proof, latestCode(payer.actor())).andExpect(status().isOk());
        var authorized = submission.deepCopy().put("verificationChallengeId", proof.toString());

        jdbc.sql("UPDATE bank_configuration SET upi_fee = .50").update();
        requireFreshQuote(quotedPayment(payer.actor(), path, authorized, quote, key));
        jdbc.sql("UPDATE bank_configuration SET upi_fee = .25").update();
        expireQuote(quote);
        requireFreshQuote(quotedPayment(payer.actor(), path, authorized, quote, key));
        assertThat(otpStatus(proof)).isEqualTo("VERIFIED");
        assertThat(financialCounts()).isEqualTo(before);

        String refreshed = paymentQuote(payer.actor(), path + "/quote", fields, "5.00", ".25");
        String newKey = key();
        quotedPayment(payer.actor(), path, authorized, refreshed, newKey).andExpect(status().isForbidden());
        UUID newProof = challenge(body(quotedPayment(payer.actor(), path, submission, refreshed, newKey)
                .andExpect(status().isAccepted())));
        verifyOtp(payer.actor(), TRANSFERS, newProof, latestCode(payer.actor())).andExpect(status().isOk());
        quotedPayment(payer.actor(), path, submission.put("verificationChallengeId", newProof.toString()), refreshed, newKey)
                .andExpect(status().isCreated());
        assertThat(otpStatus(newProof)).isEqualTo("CONSUMED");
        assertThat(balance(payer.account())).isEqualByComparingTo("14.75");
    }

    @Test
    void quotesMoneyRequestPrincipalWithoutPinAndReplaysOtpAcceptanceAfterDeletion() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        String path = PATH + "/" + newRequest(receiver, payer, "5.25") + "/accept";
        var fields = json.createObjectNode().put("sourceAccountId", payer.account().toString());
        var before = financialCounts();
        request(receiver.actor(), jsonPost(path + "/quote", fields)).andExpect(status().isNotFound());
        String quote = paymentQuote(payer.actor(), path + "/quote", fields, "5.25", ".25");
        assertThat(financialCounts()).isEqualTo(before);
        setPin(payer.actor());
        setOtpThreshold("5");
        fields.put("upiPin", PIN);
        String key = key();
        UUID proof = challenge(body(quotedPayment(payer.actor(), path, fields, quote, key).andExpect(status().isAccepted())));
        verifyOtp(payer.actor(), PATH, proof, latestCode(payer.actor())).andExpect(status().isOk());
        var paid = body(quotedPayment(payer.actor(), path, fields.deepCopy().put("verificationChallengeId", proof.toString()),
                quote, key).andExpect(status().isOk()));
        assertThat(otpStatus(proof)).isEqualTo("CONSUMED");
        assertThat(balance(payer.account())).isEqualByComparingTo("14.50");
        expireQuote(quote);
        assertThat(body(quotedPayment(payer.actor(), path, fields, quote, key).andExpect(status().isOk()))).isEqualTo(paid);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void quotesScheduledAuthorizationAndPersistsOnlyTheReviewedFee(boolean useOtp) throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        Instant at = Instant.now().plusSeconds(1200);
        var fields = schedulePayload(payer, payer.address(), receiver.address(), at);
        fields.remove("upiPin");
        if (!useOtp) {
            ((ObjectNode) fields.path("recipient")).put("type", "PHONE_NUMBER").put("value", receiver.actor().phone());
        }
        var before = financialCounts();
        long schedules = jdbc.sql("SELECT count(*) FROM scheduled_payment").query(Long.class).single();
        long otpBefore = countOtpChallenges();
        jdbc.sql("UPDATE bank_configuration SET scheduled_payment_min_lead_seconds = 1000").update();
        String quote = paymentQuote(payer.actor(), SCHEDULES + "/quote", fields, "5.00", ".25");
        assertThat(jdbc.sql("SELECT expires_at FROM payment_quote WHERE id = :id")
                .param("id", UUID.fromString(quote)).query(java.time.OffsetDateTime.class).single().toInstant())
                .isAfter(at.minusSeconds(1000));
        assertThat(jdbc.sql("SELECT count(*) FROM scheduled_payment").query(Long.class).single()).isEqualTo(schedules);
        assertThat(countOtpChallenges()).isEqualTo(otpBefore);
        setPin(payer.actor());
        String key = key();
        fields.put("upiPin", PIN);
        requireFreshQuote(quotedPayment(payer.actor(), SCHEDULES,
                fields.deepCopy().put("scheduledAt", at.plusSeconds(1).truncatedTo(ChronoUnit.MICROS).toString()), quote, key));
        jdbc.sql("UPDATE bank_configuration SET upi_fee = .10").update();
        requireFreshQuote(quotedPayment(payer.actor(), SCHEDULES, fields, quote, key));
        jdbc.sql("UPDATE bank_configuration SET upi_fee = .25").update();
        var authorized = fields.deepCopy();
        if (useOtp) {
            setOtpThreshold("4");
            UUID proof = challenge(body(quotedPayment(payer.actor(), SCHEDULES, fields, quote, key)
                    .andExpect(status().isAccepted())));
            verifyOtp(payer.actor(), SCHEDULES, proof, latestCode(payer.actor())).andExpect(status().isOk());
            authorized.put("verificationChallengeId", proof.toString());
        }
        var created = body(quotedPayment(payer.actor(), SCHEDULES, authorized, quote, key).andExpect(status().isCreated()));
        assertThat(jdbc.sql("SELECT authorized_fee FROM scheduled_payment WHERE id = :id")
                .param("id", UUID.fromString(created.path("id").asString())).query(BigDecimal.class).single())
                .isEqualByComparingTo(".25");
        expireQuote(quote);
        assertThat(body(quotedPayment(payer.actor(), SCHEDULES, fields, quote, key).andExpect(status().isCreated()))).isEqualTo(created);
        assertThat(financialCounts()).isEqualTo(before);
    }

    @Test
    void concurrentSubmissionsUsingDifferentKeysCannotSpendOneQuoteTwice() throws Exception {
        var payer = openedCustomer();
        UUID destination = open(payer.actor(), "CURRENT");
        String path = TRANSFERS + "/own-account";
        var fields = paymentFields(payer, "6.00").put("destinationAccountId", destination.toString());
        String quote = paymentQuote(payer.actor(), path + "/quote", fields, "6.00", "0");
        long before = successfulTransfers();
        var outcomes = race(() -> quotedPayment(payer.actor(), path, fields, quote, key()).andReturn(),
                () -> quotedPayment(payer.actor(), path, fields, quote, key()).andReturn());
        assertThat(outcomes).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(201, 409);
        var conflict = outcomes.stream().filter(result -> result.getResponse().getStatus() == 409).findFirst().orElseThrow();
        assertThat(body(conflict).path("code").asString()).isEqualTo("PAYMENT_QUOTE_REVIEW_REQUIRED");
        assertThat(successfulTransfers()).isEqualTo(before + 1);
        assertThat(balance(payer.account())).isEqualByComparingTo("14.00");
        assertThat(balance(destination)).isEqualByComparingTo("26.00");
    }

    @Test
    void quotedInsufficientFundsRetainsOneFailedReceiptAndLeavesTheRequestPending() throws Exception {
        var payer = openedCustomer();
        var receiver = openedCustomer();
        var requestId = newRequest(receiver, payer, "21");
        String path = PATH + "/" + requestId + "/accept";
        var fields = json.createObjectNode().put("sourceAccountId", payer.account().toString());
        String quote = paymentQuote(payer.actor(), path + "/quote", fields, "21", ".25");
        setPin(payer.actor());
        fields.put("upiPin", PIN);
        String key = key();
        var before = financialCounts();
        var failed = body(quotedPayment(payer.actor(), path, fields, quote, key).andExpect(status().isConflict())
                .andExpect(jsonPath("$.failureReason").value("INSUFFICIENT_FUNDS")));
        assertThat(requestExists(requestId)).isTrue();
        assertThat(balance(payer.account())).isEqualByComparingTo("20");
        assertThat(balance(receiver.account())).isEqualByComparingTo("20");
        requireFreshQuote(quotedPayment(payer.actor(), path, fields, quote, key()));
        expireQuote(quote);
        jdbc.sql("DELETE FROM payment_quote WHERE id = :id").param("id", UUID.fromString(quote)).update();
        assertThat(body(quotedPayment(payer.actor(), path, fields, quote, key).andExpect(status().isConflict())))
                .isEqualTo(failed);
        var after = financialCounts();
        assertThat(after).containsEntry("transactions", ((Number) before.get("transactions")).longValue() + 1);
        assertThat(after).containsEntry("effects", before.get("effects")).containsEntry("ledger", before.get("ledger"));
    }

    @Test
    void rejectsAQuoteThatExpiresWhilePostingWaitsForTheBranchPosition() throws Exception {
        var payer = openedCustomer();
        UUID destination = open(payer.actor(), "CURRENT");
        String path = TRANSFERS + "/own-account";
        var fields = paymentFields(payer, "6.00").put("destinationAccountId", destination.toString());
        String quote = paymentQuote(payer.actor(), path + "/quote", fields, "6.00", "0");
        var before = financialCounts();
        try (var workers = Executors.newSingleThreadExecutor()) {
            var result = new TransactionTemplate(transactions).execute(tx -> {
                jdbc.sql("SELECT branch_id FROM branch_financial_position WHERE branch_id = :id FOR UPDATE")
                        .param("id", branch).query(UUID.class).single();
                var pending = workers.submit(() -> quotedPayment(payer.actor(), path, fields, quote, key()));
                awaitBlockedDatabaseOperation();
                expireQuote(quote);
                return pending;
            });
            requireFreshQuote(result.get(15, TimeUnit.SECONDS));
        }
        assertThat(financialCounts()).isEqualTo(before);
    }

    private ObjectNode paymentFields(Participant payer, String amount) {
        return json.createObjectNode().put("sourceAccountId", payer.account().toString()).put("amount", new BigDecimal(amount));
    }

    private String paymentQuote(Fixture customer, String path, ObjectNode fields, String principal, String fee) throws Exception {
        var quote = body(request(customer, jsonPost(path, fields)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")));
        assertThat(quote.propertyNames()).containsExactlyInAnyOrder("quoteId", "principal", "fee", "totalDebit",
                "recipientName", "expiresAt");
        assertThat(quote.path("principal").decimalValue()).isEqualByComparingTo(principal);
        assertThat(quote.path("fee").decimalValue()).isEqualByComparingTo(fee);
        assertThat(quote.path("totalDebit").decimalValue()).isEqualByComparingTo(new BigDecimal(principal).add(new BigDecimal(fee)));
        assertThat(quote.path("recipientName").asString()).isNotBlank();
        assertThat(Instant.parse(quote.path("expiresAt").asString())).isAfter(Instant.now());
        return quote.path("quoteId").asString();
    }

    private ResultActions quotedPayment(Fixture actor, String path, ObjectNode fields, String quote, String key) throws Exception {
        return request(actor, jsonPost(path, fields.deepCopy().put("quoteId", quote)).header("Idempotency-Key", key));
    }

    private static void requireFreshQuote(ResultActions result) throws Exception {
        result.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PAYMENT_QUOTE_REVIEW_REQUIRED"));
    }

    private void expireQuote(String id) {
        jdbc.sql("UPDATE payment_quote SET expires_at = clock_timestamp() WHERE id = :id")
                .param("id", UUID.fromString(id)).update();
    }

    private long countOtpChallenges() {
        return jdbc.sql("SELECT count(*) FROM otp_challenge").query(Long.class).single();
    }

    private boolean requestExists(UUID request) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM money_request WHERE id = :id)").param("id", request)
                .query(Boolean.class).single();
    }

    private void lockRow(String table, UUID id) {
        jdbc.sql("SELECT id FROM " + table + " WHERE id = :id FOR UPDATE").param("id", id).query(UUID.class).single();
    }

    private long successfulTransfers() {
        return jdbc.sql("SELECT count(*) FROM financial_transaction WHERE transaction_type = 'ACCOUNT_TRANSFER' AND status = 'SUCCESS'")
                .query(Long.class).single();
    }

    private static List<MvcResult> race(Callable<MvcResult> first, Callable<MvcResult> second) throws Exception {
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var left = workers.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return first.call();
            });
            var right = workers.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return second.call();
            });
            start.countDown();
            return List.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
        }
    }

    private void expireRequest(UUID id) {
        jdbc.sql("UPDATE money_request SET created_at = now() - interval '2 days', valid_till = now() WHERE id = :id")
                .param("id", id).update();
    }

    private void setOtpThreshold(String amount) {
        jdbc.sql("UPDATE bank_configuration SET transfer_otp_threshold = :threshold")
                .param("threshold", new BigDecimal(amount)).update();
    }

    private BigDecimal balance(UUID account) {
        return jdbc.sql("SELECT balance FROM account WHERE id = :id").param("id", account).query(BigDecimal.class).single();
    }

    private UUID newRequest(Participant receiver, Participant payer, String amount) throws Exception {
        var input = upiPayload(receiver.upi(), payer.address()).put("amount", new BigDecimal(amount));
        return id(body(create(receiver.actor(), input, key()).andExpect(status().isCreated())));
    }

    private ResultActions accept(Fixture actor, UUID id, UUID source, String pin, String key, UUID proof) throws Exception {
        var fields = json.createObjectNode().put("sourceAccountId", source.toString()).put("upiPin", pin);
        if (proof != null) {
            fields.put("verificationChallengeId", proof.toString());
        }
        return request(actor, jsonPost(PATH + "/" + id + "/accept", fields).header("Idempotency-Key", key));
    }

    private ResultActions terminal(Fixture actor, UUID id, String action, String key) throws Exception {
        return request(actor, post(PATH + "/" + id + "/" + action).header("Idempotency-Key", key));
    }

    private ResultActions directUpi(Participant payer, Participant recipient, String amount, String key, UUID proof) throws Exception {
        var fields = json.createObjectNode().put("sourceAccountId", payer.account().toString())
                .put("destinationUpiAddress", recipient.address()).put("upiPin", PIN)
                .put("amount", new BigDecimal(amount));
        if (proof != null) {
            fields.put("verificationChallengeId", proof.toString());
        }
        return request(payer.actor(), jsonPost("/api/v1/transfers/upi", fields).header("Idempotency-Key", key));
    }

    private ResultActions ownTransfer(Participant payer, UUID source, UUID destination, String amount) throws Exception {
        return request(payer.actor(), jsonPost("/api/v1/transfers/own-account",
                Map.of("sourceAccountId", source, "destinationAccountId", destination, "amount", new BigDecimal(amount)))
                .header("Idempotency-Key", key()));
    }

    private void setPin(Fixture actor) throws Exception {
        configurePin(actor, "setup", Map.of("newPin", PIN));
    }

    private void configurePin(Fixture actor, String operation, Map<String, String> fields) throws Exception {
        String path = PIN_PATH + "/" + operation;
        UUID proof = challenge(body(request(actor, jsonPost(path, fields)).andExpect(status().isAccepted())));
        verifyOtp(actor, PIN_PATH, proof, latestCode(actor)).andExpect(status().isOk());
        var submission = new java.util.HashMap<>(fields);
        submission.put("verificationChallengeId", proof.toString());
        request(actor, jsonPost(path, submission)).andExpect(status().isNoContent());
    }

    private UUID openAcceptanceChallenge(Participant payer, UUID id, String key) throws Exception {
        return challenge(body(accept(payer.actor(), id, payer.account(), PIN, key, null).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED")).andExpect(jsonPath("$.expiresAt").isString())));
    }

    private UUID verifiedAcceptanceChallenge(Participant payer, UUID id, String key) throws Exception {
        UUID challenge = openAcceptanceChallenge(payer, id, key);
        verifyOtp(payer.actor(), PATH, challenge, latestCode(payer.actor())).andExpect(status().isOk());
        return challenge;
    }

    private ResultActions verifyOtp(Fixture actor, String path, UUID challenge, String code) throws Exception {
        return request(actor, jsonPost(path + "/challenges/" + challenge + "/verify", Map.of("code", code)));
    }

    private String latestCode(Fixture actor) {
        String address = jdbc.sql("SELECT email FROM customer WHERE id = :id").param("id", actor.customerId())
                .query(String.class).single();
        String code = codes.get(address);
        assertThat(code).as("verification email captured").isNotNull();
        return code;
    }

    private String otpStatus(UUID challenge) {
        return jdbc.sql("SELECT status FROM otp_challenge WHERE challenge_reference = :id")
                .param("id", challenge).query(String.class).single();
    }

    private MockHttpServletRequestBuilder jsonPost(String path, Object payload) {
        return post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload));
    }

    private JsonNode body(MvcResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private static UUID challenge(JsonNode response) {
        return UUID.fromString(response.path("challengeId").asString());
    }

    private static String wrongCode(String code) {
        return (code.startsWith("0") ? "1" : "0") + code.substring(1);
    }

    private void suspend(UUID account) {
        jdbc.sql("""
                UPDATE account SET status = 'SUSPENDED', suspended_until = now() + interval '1 day', updated_at = now()
                WHERE id = :id
                """).param("id", account).update();
    }

    private Map<String, Object> financialCounts() {
        return jdbc.sql("""
                SELECT (SELECT count(*) FROM financial_transaction) AS transactions,
                       (SELECT count(*) FROM transaction_account_effect) AS effects,
                       (SELECT count(*) FROM ledger_entry) AS ledger,
                       (SELECT count(*) FROM branch_financial_movement) AS movements
                """).query().singleRow();
    }

    private List<BigDecimal> balances(UUID... ids) {
        return jdbc.sql("SELECT balance FROM account WHERE id IN (:ids) ORDER BY id")
                .param("ids", List.of(ids)).query(BigDecimal.class).list();
    }

    private ObjectNode upiPayload(UUID receiver, String payer) {
        return json.createObjectNode().put("requesterUpiId", receiver.toString()).put("payerUpiId", payer)
                .put("amount", new BigDecimal("5.25")).put("remark", "  Dinner share  ");
    }

    private ResultActions create(Fixture actor, JsonNode input, String key) throws Exception {
        return request(actor, post(PATH).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", key)
                .content(json.writeValueAsBytes(input)));
    }

    private ResultActions request(Fixture actor, MockHttpServletRequestBuilder request) throws Exception {
        String token = tokens.issueAccessToken(actor.userId(), actor.userRole()).tokenValue();
        return mvc.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    private static UUID id(JsonNode body) {
        return UUID.fromString(body.path("moneyRequestId").asString());
    }

    private Participant openedCustomer() throws Exception {
        return openedCustomer(branch);
    }

    private Participant openedCustomer(UUID branchId) throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID account = open(customer, "SAVINGS", branchId);
        return jdbc.sql("SELECT id, upi_address FROM upi WHERE customer_id = :id AND type = 'DEFAULT_PHONE'")
                .param("id", customer.customerId()).query((row, index) -> new Participant(customer, account,
                        row.getObject("id", UUID.class), row.getString("upi_address"))).single();
    }

    private UUID open(Fixture actor, String accountType) throws Exception {
        return open(actor, accountType, branch);
    }

    private UUID open(Fixture actor, String accountType, UUID branchId) throws Exception {
        var result = body(request(actor, post("/api/v1/accounts").contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", key()).content(json.writeValueAsBytes(Map.of("accountType", accountType, "branchId", branchId))))
                .andExpect(status().isCreated()));
        return UUID.fromString(result.path("accountId").asString());
    }

    private UUID customUpi(Fixture actor, UUID account) throws Exception {
        return customUpi(actor, account, "fixture-" + key().substring(0, 12));
    }

    private UUID customUpi(Fixture actor, UUID account, String prefix) throws Exception {
        var result = body(request(actor, post("/api/v1/accounts/" + account + "/upis").contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", key()).content(json.writeValueAsBytes(Map.of("prefix", prefix))))
                .andExpect(status().isCreated()));
        return UUID.fromString(result.path("upiId").asString());
    }

    private Fixture actor(UserRole role) {
        return new TransactionTemplate(transactions).execute(tx -> {
            String label = key().substring(0, 24);
            Instant now = Instant.now();
            var user = UserAccount.create("money-request-" + label, "fixture-hash", role, now);
            entities.persist(user);
            if (role == UserRole.CUSTOMER) {
                entities.flush();
                String phone = Long.toString(7_000_000_000L + ++phoneSuffix);
                var profile = new CustomerIdentityService.Profile("Money Request Customer " + phone,
                        LocalDate.of(1990, 1, 1), label + "@example.test", phone,
                        new CustomerIdentityService.Address("Fixture Address", null, "Indore", "Madhya Pradesh", "452001", "IN"),
                        null);
                UUID customer = customers.create(user.getId(), profile, false, false);
                reservations.reserve(customer);
                return new Fixture(user.getId(), role, customer, phone, null);
            }
            var employee = Employee.create(user, label, "Money Request Staff", label + "@example.test", now);
            entities.persist(employee);
            return new Fixture(user.getId(), role, null, null, employee.getId());
        });
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String signingKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static final class JwtKeys {
        private static final String ACCESS = signingKey();
        private static final String REFRESH = signingKey();
        private static final String OTP = signingKey();
        private static final String PIN_PEPPER = signingKey();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RedisInfrastructure {
        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> moneyRequestRedis() {
            return new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);
        }
    }

    private record Participant(Fixture actor, UUID account, UUID upi, String address) {}

    private record Fixture(UUID userId, UserRole userRole, UUID customerId, String phone, UUID employeeId)
            implements AuthenticatedIdentity {
        @Override public String role() { return userRole.name(); }
        @Override public String getName() { return userId.toString(); }
    }
}
