package com.apexbank.modules.auth.api.login;

import com.apexbank.shared.security.ProductionHttpFixture;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.branchtransfer.RelocateAccount;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.application.mapping.ChangeDefaultPhoneUpi;
import com.apexbank.modules.account.application.moneyrequest.MoneyRequests;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.support.OpeningReconciliation;
import com.apexbank.modules.auth.application.bootstrap.FirstAdminProvisioningService;
import com.apexbank.modules.auth.application.otp.UpiPinOperations;
import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.idempotency.application.cleanup.IdempotencyRetentionCleanup;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@SpringBootTest(properties = {
        "apexbank.auth.login.enabled=true",
        "apexbank.auth.login.http-enabled=true",
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.http-enabled=true",
        "apexbank.auth.otp.rate-limit.issue-identity.max-requests=24",
        "apexbank.auth.otp.rate-limit.issue-ip.max-requests=90",
        "apexbank.auth.otp.rate-limit.verify-identity.max-requests=40",
        "apexbank.auth.otp.rate-limit.verify-ip.max-requests=120",
        "apexbank.auth.jwt.enabled=true",
        "apexbank.auth.employee-security.http-enabled=true",
        "apexbank.organization.http-enabled=true",
        "apexbank.account.http-enabled=true",
        "apexbank.account.opening-retention=PT1H",
        "apexbank.organization.branch-creation-retention=24h",
        "apexbank.finance.central-ledger.http-enabled=true",
        "apexbank.finance.central-ledger.injection-retention=24h",
        "apexbank.auth.session.enabled=true",
        "apexbank.auth.session.rate-limit.hmac-key=R0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0c=",
        "apexbank.auth.session.rate-limit.max-requests=30",
        "apexbank.auth.session.rate-limit.window=1m",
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
        "apexbank.auth.registration.initial-marketing-email-enabled=false",
        "apexbank.auth.registration.initial-non-critical-telegram-enabled=false",
        "apexbank.auth.registration.idempotency-retention=10m",
        "apexbank.upi.bank-suffix=upi-test",
        "apexbank.upi.pin.pepper=" + LoginHttpLifecycleIntegrationTest.PIN_TEST_PEPPER,
        "apexbank.upi.pin.max-attempts=3"
})
@ActiveProfiles("test")
@TestPropertySource("/employee-security-test.properties")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import({TestcontainersConfiguration.class, LoginHttpLifecycleIntegrationTest.Infrastructure.class,
        FirstAdminProvisioningService.class})
@DirtiesContext
class LoginHttpLifecycleIntegrationTest {
    private static final String AUTH = "/api/v1/auth";
    private static final String CHALLENGES = AUTH + "/challenges/";
    private static final String LOGIN = AUTH + "/login";
    private static final String COMPLETE = AUTH + "/verify-second-factor";
    private static final String ME = AUTH + "/me";
    private static final String EMPLOYEE = AUTH + "/employee";
    private static final String STEP_UP = "/api/v1/admin/employee-provisioning/step-up";
    private static final String LEDGER = "/api/v1/admin/ledger/central";
    private static final String ACCOUNTS = "/api/v1/accounts";
    private static Map<String, Object> pinReadState(JdbcClient jdbc, UUID owner) {
        return jdbc.sql("""
                SELECT u.auth_revision,
                    (SELECT count(*) FROM account WHERE customer_id = c.id) AS accounts,
                    (SELECT count(*) FROM customer_upi_pin WHERE customer_id = c.id) AS credentials,
                    (SELECT count(*) FROM audit_log) AS audits,
                    (SELECT count(*) FROM notification) AS notices,
                    (SELECT count(*) FROM financial_transaction) AS transactions,
                    (SELECT count(*) FROM idempotency_record) AS receipts,
                    (SELECT count(*) FROM otp_challenge) AS challenges,
                    (SELECT sum(attempt_count) FROM otp_challenge) AS attempts
                FROM user_account u JOIN customer c ON c.user_account_id = u.id WHERE u.id = :owner
                """).param("owner", owner).query().singleRow();
    }

    private void assertPinStatus(String bearer, boolean configured) throws Exception {
        mvc.perform(get(PINS + "/status").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk()).andExpect(content().contentType("application/json"))
                .andExpect(header().string("Cache-Control", "no-store, private"))
                .andExpect(content().string("{\"configured\":" + configured + "}"));
    }

    private static final String PINS = "/api/v1/upis/pin";
    private static final String MONEY_REQUESTS = "/api/v1/money-requests";
    static final String PIN_TEST_PEPPER = "UFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFA=";
    private static final Staff FIRST_ADMIN = new Staff("http-first-admin", "HTTP-FIRST-ADMIN",
            "Synthetic Administrator", "admin-http@example.com", "local fixture");
    private static final Staff FIRST_MANAGER = new Staff("mailpit-manager", "MAILPIT-MANAGER",
            "Mailpit Manager", "target-manager@example.com", "Mailpit Synthetic Manager Credential");
    private static final Staff ADDITIONAL_ADMIN = new Staff("mailpit-admin", "MAILPIT-ADMIN",
            "Mailpit Additional Admin", "target-admin@example.com", "Mailpit Synthetic Admin Credential");
    private static final Staff SECOND_MANAGER = new Staff("mailpit-second-manager", "MAILPIT-SECOND-MGR",
            "Mailpit Other Manager", "other-manager@example.com", "Mailpit Other Manager Credential");
    private static final String CREDENTIALS = """
            {"loginId":"http-test-customer","password":"Synthetic Customer Password 9!"}
            """;

    @Container
    static final GenericContainer<?> MAILPIT = new GenericContainer<>("axllent/mailpit:v1.33.1")
            .withExposedPorts(1025, 8025).waitingFor(Wait.forHttp("/readyz").forPort(8025));

    @DynamicPropertySource
    static void mailpit(DynamicPropertyRegistry properties) {
        properties.add("spring.mail.host", MAILPIT::getHost);
        properties.add("spring.mail.port", () -> MAILPIT.getMappedPort(1025));
    }

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired TestClock clock;
    @Autowired TokenOperations tokens;
    @Autowired JwtDecoder accessJwtDecoder;
    @Autowired JwtAuthenticationConverter jwtConverter;
    @Autowired ManagerBranchAccess branchAccess;
    @Autowired ChangeDefaultPhoneUpi defaultUpi;
    @Autowired MoneyRequests moneyRequests;
    @Autowired PlatformTransactionManager transactions;
    @Autowired RelocateAccount relocation;

    @BeforeAll
    static void setPolicy(@Autowired JdbcClient jdbc) {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, initial_trust_score,
                    manager_deactivation_grace_days, initial_branch_funding, created_at, updated_at)
                VALUES (1, 6, 300, 3, 120, 60, 50, 30, 25.00, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """).update();
    }

    @Test
    void completesRegistrationThenRotatesLoginCodeAndAuthenticatesExactlyOneConcurrentRequest(
            @Autowired JdbcClient jdbc) throws Exception {
        var registration = response(mvc.perform(jsonPost(AUTH + "/register", """
                {"loginId":"http-test-customer","password":"Synthetic Customer Password 9!",
                 "fullName":"Synthetic Customer","dateOfBirth":"2000-01-15",
                 "email":"login-http-customer@example.com","phoneNumber":"9500000031",
                 "address":{"line1":"12 Test Street","city":"Bengaluru","state":"Karnataka",
                            "postalCode":"560001","country":"IN"}}
                """)).andExpect(status().isAccepted()).andReturn());
        String registrationId = registration.path("challengeId").stringValue();
        mvc.perform(jsonPost(CHALLENGES + registrationId + "/verify", codeBody(latestCode())))
                .andExpect(status().isOk());
        mvc.perform(jsonPost(AUTH + "/verify-registration",
                "{\"verificationChallengeId\":\"" + registrationId + "\"}")
                .header("Idempotency-Key", UUID.randomUUID().toString())).andExpect(status().isCreated());

        var pending = response(mvc.perform(jsonPost(LOGIN, CREDENTIALS))
                .andExpect(status().isOk()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED")).andReturn());
        String id = pending.path("challengeId").stringValue();
        String oldCode = latestCode();
        mvc.perform(jsonPost(CHALLENGES + id + "/verify", codeBody(oldCode)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        mvc.perform(jsonPost(COMPLETE, challengeBody(id, oldCode))
                .header(HttpHeaders.ORIGIN, "https://unrelated.example"))
                .andExpect(status().isForbidden()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));

        assertThat(pending.path("codeLength").asInt()).isEqualTo(6);
        assertThat(Instant.parse(pending.path("resendAvailableAt").asString()))
                .isEqualTo(clock.otpTime().plusSeconds(60));
        assertThat(Instant.parse(pending.path("serverTime").asString())).isEqualTo(clock.otpTime());
        String currentCode;
        jdbc.sql("UPDATE bank_configuration SET otp_length = 7, otp_resend_cooldown_seconds = 55").update();
        try {
            clock.advance(Duration.ofSeconds(18));
            mvc.perform(post(CHALLENGES + id + "/resend")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.resendOutcome").value("REUSED"))
                    .andExpect(jsonPath("$.codeLength").value(6))
                    .andExpect(jsonPath("$.expiresAt").value(pending.path("expiresAt").asString()))
                    .andExpect(jsonPath("$.resendAvailableAt").value(clock.otpTime().plusSeconds(37).toString()))
                    .andExpect(jsonPath("$.serverTime").value(clock.otpTime().toString()));
            assertThat(latestCode()).isEqualTo(oldCode);
            clock.advance(Duration.ofSeconds(37));
            mvc.perform(post(CHALLENGES + id + "/resend")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("RESENT")).andExpect(jsonPath("$.challengeId").value(id))
                    .andExpect(jsonPath("$.resendOutcome").value("REQUESTED"))
                    .andExpect(jsonPath("$.expiresAt").value(pending.path("expiresAt").asString()))
                    .andExpect(jsonPath("$.codeLength").value(7))
                    .andExpect(jsonPath("$.resendAvailableAt").value(clock.otpTime().plusSeconds(55).toString()));
            currentCode = latestCode(7, null);
        } finally {
            jdbc.sql("UPDATE bank_configuration SET otp_length = 6, otp_resend_cooldown_seconds = 60").update();
        }
        mvc.perform(jsonPost(COMPLETE, challengeBody(id, oldCode)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OTP"));

        MvcResult winner;
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            java.util.concurrent.Callable<MvcResult> complete = () -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return mvc.perform(jsonPost(COMPLETE, challengeBody(id, currentCode))
                        .header(HttpHeaders.ORIGIN, browserOrigin())
                        .header("Sec-Fetch-Site", "same-origin")).andReturn();
            };
            var first = executor.submit(complete);
            var second = executor.submit(complete);
            start.countDown();
            var one = first.get(10, TimeUnit.SECONDS);
            var two = second.get(10, TimeUnit.SECONDS);
            assertThat(new int[]{one.getResponse().getStatus(), two.getResponse().getStatus()})
                    .containsExactlyInAnyOrder(200, 400);
            winner = one.getResponse().getStatus() == 200 ? one : two;
            var loser = winner == one ? two : one;
            assertThat(loser.getResponse().containsHeader(HttpHeaders.SET_COOKIE)).isFalse();
        }

        var authenticated = response(winner);
        assertThat(authenticated.path("status").stringValue()).isEqualTo("AUTHENTICATED");
        assertThat(authenticated.path("tokenType").stringValue()).isEqualTo("Bearer");
        assertThat(authenticated.has("refreshToken")).isFalse();
        String cookie = winner.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(cookie != null && cookie.startsWith("apexbank_refresh_token=")
                && cookie.contains("Path=/api/v1/auth") && cookie.contains("Secure")
                && cookie.contains("HttpOnly") && cookie.contains("SameSite=Lax")
                && !cookie.contains("Domain=") && !cookie.contains("Max-Age=") && !cookie.contains("Expires="))
                .isTrue();
        String access = authenticated.path("accessToken").stringValue();
        String userId = authenticated.path("user").path("userId").stringValue();
        mvc.perform(get(ME).header(HttpHeaders.AUTHORIZATION, "Bearer " + access))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.userId").value(userId)).andExpect(jsonPath("$.role").value("CUSTOMER"))
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        mvc.perform(jsonPost("/api/v1/admin/admins", json.writeValueAsString(ADDITIONAL_ADMIN.fields()))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + access).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isForbidden());
        checkCustomerSession(cookie, access);

        var staleRole = tokens.issueAccessToken(UUID.fromString(userId), UserRole.ADMIN);
        mvc.perform(get(ME).header(HttpHeaders.AUTHORIZATION, "Bearer " + staleRole.tokenValue()))
                .andExpect(status().isUnauthorized());
        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :id")
                .param("id", UUID.fromString(userId)).update();
        mvc.perform(get(ME).header(HttpHeaders.AUTHORIZATION, "Bearer " + access))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(PINS + "/status").header(HttpHeaders.AUTHORIZATION, "Bearer " + access))
                .andExpect(status().isUnauthorized());
        mvc.perform(jsonPost(COMPLETE, challengeBody(id, currentCode)))
                .andExpect(status().isBadRequest()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    String browserOrigin() {
        return "http://localhost:8080";
    }

    void checkCustomerSession(String cookie, String access) throws Exception {
        mvc.perform(post(AUTH + "/refresh")
                .header("X-ApexBank-Session", "1")
                .header(HttpHeaders.COOKIE, cookie.substring(0, cookie.indexOf(';')))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + access))
                .andExpect(status().isForbidden()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    @Test
    void rejectsInvalidJsonAndBearerCredentials() throws Exception {
        for (String body : new String[] {
                "{\"loginId\":7,\"password\":\"test\"}",
                "{\"loginId\":\"test\",\"password\":\"test\",\"role\":\"ADMIN\"}",
                "{\"loginId\":\"test\",\"loginId\":\"other\",\"password\":\"test\"}",
                CREDENTIALS + "{}"}) {
            mvc.perform(jsonPost(LOGIN, body)).andExpect(status().isBadRequest());
        }
        mvc.perform(jsonPost(COMPLETE, challengeBody("1-2-3-4-5", "123456")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(jsonPost(COMPLETE, "{\"challengeId\":\"" + UUID.randomUUID() + "\",\"code\":123456}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(ME)).andExpect(status().isUnauthorized());
        mvc.perform(get(ME).header(HttpHeaders.AUTHORIZATION, "Bearer invalid.invalid.invalid"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(ME).header(HttpHeaders.AUTHORIZATION, "Bearer "
                + tokens.issueRefreshToken(UUID.randomUUID(), 7L).tokenValue())).andExpect(status().isUnauthorized());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void managesUpiPinWithBoundEmailOtpAndSharedAttemptLimit(@Autowired UpiPinOperations pins,
            @Autowired JdbcClient jdbc, @Autowired StringRedisTemplate redis,
            @Autowired NotificationReconciliation reconciliation, CapturedOutput output) throws Exception {
        var owner = registerAndSignIn("upi-pin-owner", "9500000136");
        var other = registerAndSignIn("upi-pin-other", "9500000137");
        var actor = (AuthenticatedIdentity) jwtAuthentication(owner.bearer()).getPrincipal();
        mvc.perform(get(PINS + "/status")).andExpect(status().isUnauthorized());
        mvc.perform(get(PINS + "/status").header(HttpHeaders.AUTHORIZATION, "Bearer invalid"))
                .andExpect(status().isUnauthorized());
        var beforeRead = pinReadState(jdbc, owner.userId());
        assertThat(beforeRead).containsEntry("accounts", 0L).containsEntry("credentials", 0L);
        assertPinStatus(owner.bearer(), false);
        assertThat(pinReadState(jdbc, owner.userId())).isEqualTo(beforeRead);
        var gateway = ProductionHttpFixture.gateway(mvc);
        gateway.perform(get(PINS + "/status").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isForbidden());
        gateway.perform(get("/actuator/health/liveness")).andExpect(status().isOk())
                .andExpect(jsonPath("$.details").doesNotExist()).andExpect(jsonPath("$.components").doesNotExist());
        var proxy = ProductionHttpFixture.proxy(mvc);
        for (String path : List.of("/actuator/health", "/actuator/metrics", "/internal")) {
            proxy.perform(get(path).header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isForbidden());
        }
        proxy.perform(get(PINS + "/status").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.configured").value(false));
        String initialPin = "047163";
        String changedPin = "905137";
        String resetPin = "761038";

        mvc.perform(jsonPost(PINS + "/setup", pinBody(null, initialPin, null))).andExpect(status().isUnauthorized());
        mvc.perform(pinRequest(owner, "setup", null, initialPin, null)
                        .header(HttpHeaders.ORIGIN, "https://untrusted.example")).andExpect(status().isForbidden());
        for (String invalid : List.of("12345", "1234567", " 047163", "０４７１６３", "aaaaaa")) {
            mvc.perform(pinRequest(owner, "setup", null, invalid, null)).andExpect(status().isBadRequest());
        }
        mvc.perform(jsonPost(PINS + "/setup", """
                        {"newPin":471630}
                        """).header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isBadRequest());
        mvc.perform(pinRequest(owner, "reset", null, initialPin, null))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("UPI_PIN_NOT_SET"));
        assertThatThrownBy(() -> pins.authenticateForPayment(actor, initialPin))
                .isInstanceOfSatisfying(ApexBankException.class, error -> assertThat(error.getErrorCode()).isEqualTo("UPI_PIN_NOT_SET"));

        String beforeMail = latestMail();
        gateway.perform(pinRequest(owner, "setup", null, initialPin, null))
                .andExpect(status().isForbidden());
        assertThat(latestMail()).isEqualTo(beforeMail);
        String setup = openPinChallenge(owner, "setup", null, initialPin);
        String setupCode = latestCode(6, owner.email(), beforeMail);
        mvc.perform(verifyPinRequest(other, setup, setupCode)).andExpect(status().isForbidden());
        mvc.perform(jsonPost(CHALLENGES + setup + "/verify", codeBody(setupCode)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        String wrongCode = (setupCode.startsWith("0") ? "1" : "0") + setupCode.substring(1);
        mvc.perform(verifyPinRequest(owner, setup, wrongCode)).andExpect(status().isBadRequest());
        assertPinStatus(owner.bearer(), false);
        mvc.perform(verifyPinRequest(owner, setup, setupCode)).andExpect(status().isOk());
        mvc.perform(pinRequest(other, "setup", null, initialPin, setup)).andExpect(status().isForbidden());
        mvc.perform(pinRequest(owner, "setup", null, changedPin, setup)).andExpect(status().isForbidden());
        proxy.perform(pinRequest(owner, "setup", null, initialPin, setup))
                .andExpect(status().isNoContent()).andExpect(content().string(""));
        mvc.perform(pinRequest(owner, "setup", null, initialPin, setup))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("UPI_PIN_ALREADY_SET"));
        var credential = pinCredential(jdbc, owner);
        var configuredState = pinReadState(jdbc, owner.userId());
        assertPinStatus(owner.bearer(), true);
        assertPinStatus(other.bearer(), false);
        assertThat(pinReadState(jdbc, owner.userId())).isEqualTo(configuredState);
        assertThat(pinCredential(jdbc, owner)).isEqualTo(credential);
        assertPinChangeNotices(jdbc, reconciliation, owner, "UPI_PIN_SETUP");
        assertThat(credential.hash()).startsWith("$argon2id$").doesNotContain(initialPin, PIN_TEST_PEPPER);
        var challenge = jdbc.sql("""
                SELECT request_fingerprint, context_payload::text AS context FROM otp_challenge
                WHERE challenge_reference = :reference AND purpose = 'CUSTOMER_UPI_PIN_MANAGEMENT'
                """).param("reference", UUID.fromString(setup)).query().singleRow();
        assertThat(challenge.get("context")).isNull();
        assertThat(challenge.get("request_fingerprint").toString()).matches("[0-9a-f]{64}");
        assertThat(paymentProofState(jdbc, setup)).isEqualTo("CONSUMED");

        var initialProof = pins.authenticateForPayment(actor, initialPin);
        assertThat(initialProof.revision()).isEqualTo(credential.revision());
        String change = verifiedPinChallenge(owner, "change", initialPin, changedPin);
        mvc.perform(pinRequest(owner, "reset", null, changedPin, change))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("STRONG_AUTHENTICATION_REQUIRED"));
        jdbc.sql("""
                CREATE FUNCTION fixture_reject_upi_pin_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.action = 'UPI_PIN_CHANGE' THEN
                        RAISE EXCEPTION 'fixture rejected PIN audit';
                    END IF;
                    RETURN NEW;
                END;
                $$
                """).update();
        jdbc.sql("""
                CREATE TRIGGER fixture_reject_upi_pin_change BEFORE INSERT ON audit_log
                FOR EACH ROW EXECUTE FUNCTION fixture_reject_upi_pin_change()
                """).update();
        try {
            mvc.perform(pinRequest(owner, "change", initialPin, changedPin, change))
                    .andExpect(status().is5xxServerError());
        } finally {
            jdbc.sql("DROP TRIGGER fixture_reject_upi_pin_change ON audit_log").update();
            jdbc.sql("DROP FUNCTION fixture_reject_upi_pin_change()").update();
        }
        assertThat(pinCredential(jdbc, owner)).isEqualTo(credential);
        assertThat(paymentProofState(jdbc, change)).isEqualTo("VERIFIED");
        assertPinChangeNotices(jdbc, reconciliation, owner, "UPI_PIN_SETUP");
        mvc.perform(pinRequest(owner, "change", initialPin, changedPin, change)).andExpect(status().isNoContent());
        assertThat(pinCredential(jdbc, owner).revision()).isNotEqualTo(credential.revision());
        assertThatThrownBy(() -> new TransactionTemplate(transactions)
                .executeWithoutResult(tx -> pins.requireCurrentPaymentProof(actor, initialProof)))
                .isInstanceOfSatisfying(ApexBankException.class, error -> assertThat(error.getErrorCode()).isEqualTo("INVALID_UPI_PIN"));
        mvc.perform(pinRequest(owner, "change", changedPin, resetPin, change))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("STRONG_AUTHENTICATION_REQUIRED"));

        String expired = verifiedPinChallenge(owner, "reset", null, resetPin);
        clock.advance(Duration.ofSeconds(121));
        mvc.perform(pinRequest(owner, "reset", null, resetPin, expired))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("STRONG_AUTHENTICATION_REQUIRED"));
        assertThat(paymentProofState(jdbc, expired)).isEqualTo("VERIFIED");

        assertPinStatus(owner.bearer(), true);
        var changed = pinCredential(jdbc, owner);
        try (var executor = Executors.newFixedThreadPool(5)) {
            var start = new CountDownLatch(1);
            var outcomes = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 5; i++) {
                boolean changeAttempt = i % 2 == 0;
                outcomes.add(executor.submit(() -> {
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    if (changeAttempt) {
                        return response(mvc.perform(pinRequest(owner, "change", initialPin, resetPin, null))
                                .andReturn()).path("code").asString();
                    }
                    try {
                        pins.authenticateForPayment(actor, initialPin);
                        return "ACCEPTED";
                    } catch (ApexBankException error) {
                        return error.getErrorCode();
                    }
                }));
            }
            var errors = new java.util.ArrayList<String>();
            start.countDown();
            for (var outcome : outcomes) {
                errors.add(outcome.get(15, TimeUnit.SECONDS));
            }
            assertThat(errors).containsExactlyInAnyOrder("INVALID_UPI_PIN", "INVALID_UPI_PIN",
                    "UPI_PIN_TEMPORARILY_BLOCKED", "UPI_PIN_TEMPORARILY_BLOCKED", "UPI_PIN_TEMPORARILY_BLOCKED");
        }
        assertThat(pinAudit(jdbc, owner, "UPI_PIN_ATTEMPT_FAILED")).isEqualTo(3);
        assertThat(pinAudit(jdbc, owner, "UPI_PIN_TEMPORARILY_BLOCKED")).isOne();
        mvc.perform(pinRequest(owner, "change", changedPin, resetPin, null))
                .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("UPI_PIN_TEMPORARILY_BLOCKED"));

        assertThat(pinCredential(jdbc, owner)).isEqualTo(changed);
        assertPinChangeNotices(jdbc, reconciliation, owner, "UPI_PIN_SETUP", "UPI_PIN_CHANGE");

        assertPinStatus(owner.bearer(), true);
        String reset = verifiedPinChallenge(owner, "reset", null, resetPin);
        mvc.perform(pinRequest(owner, "reset", null, resetPin, reset)).andExpect(status().isNoContent());
        mvc.perform(pinRequest(owner, "reset", null, resetPin, reset)).andExpect(status().isForbidden());
        assertThatThrownBy(() -> pins.authenticateForPayment(actor, resetPin))
                .isInstanceOfSatisfying(ApexBankException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("UPI_PIN_TEMPORARILY_BLOCKED"));
        assertPinStatus(owner.bearer(), true);
        var counters = redis.keys("apexbank:auth:otp:rl:v1:{otp-rl}:upi:pin:failures:*");
        assertThat(counters).hasSize(1);
        redis.expire(counters.iterator().next(), Duration.ZERO);
        assertThat(pins.authenticateForPayment(actor, resetPin).revision()).isEqualTo(pinCredential(jdbc, owner).revision());
        assertPinChangeNotices(jdbc, reconciliation, owner, "UPI_PIN_SETUP", "UPI_PIN_CHANGE", "UPI_PIN_RESET");
        assertThat(pinAudit(jdbc, owner, "UPI_PIN_ATTEMPT_FAILED")).isEqualTo(3);
        assertThat(pinAudit(jdbc, owner, "UPI_PIN_TEMPORARILY_BLOCKED")).isOne();
        assertThat(pinAudit(jdbc, owner, "UPI_PIN_CHANGE")).isOne();
        assertThat(pinAudit(jdbc, owner, "UPI_PIN_RESET")).isOne();

        // Check each failure path independently as well as the shared concurrency and threshold above.
        var resetCredential = pinCredential(jdbc, owner);
        mvc.perform(pinRequest(owner, "change", initialPin, changedPin, null))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("INVALID_UPI_PIN"));
        assertThatThrownBy(() -> pins.authenticateForPayment(actor, initialPin))
                .isInstanceOfSatisfying(ApexBankException.class, error -> assertThat(error.getErrorCode()).isEqualTo("INVALID_UPI_PIN"));
        assertThat(pinCredential(jdbc, owner)).isEqualTo(resetCredential);
        assertThat(pinAudit(jdbc, owner, "UPI_PIN_ATTEMPT_FAILED")).isEqualTo(5);
        assertThat(pinAudit(jdbc, owner, "UPI_PIN_TEMPORARILY_BLOCKED")).isOne();
        assertPinChangeNotices(jdbc, reconciliation, owner, "UPI_PIN_SETUP", "UPI_PIN_CHANGE", "UPI_PIN_RESET");
        var store = mvc.getDispatcherServlet().getWebApplicationContext()
                .getBean(com.apexbank.modules.auth.application.session.SessionSecurityStore.class);
        assertThat(store.revoke(actor.customerSessionId(), clock.instant().plusSeconds(7200))).isTrue();
        proxy.perform(get(PINS + "/status").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isUnauthorized());
        clock.advance(Duration.ofHours(3));
        try {
            proxy.perform(get(PINS + "/status").header(HttpHeaders.AUTHORIZATION, other.bearer()))
                    .andExpect(status().isUnauthorized());
        } finally {
            clock.advance(Duration.ofHours(-3));
        }
        assertThat(output.getAll()).doesNotContain(credential.hash(), pinCredential(jdbc, owner).hash(), PIN_TEST_PEPPER,
                "newPin=" + initialPin, "currentPin=" + changedPin, pinBody(null, resetPin, null));
    }

    private void assertPinChangeNotices(JdbcClient jdbc, NotificationReconciliation reconciliation,
            Session owner, String... actions) {
        for (int replay = 0; replay < 2; replay++) {
            NotificationAssertions.reconcile(reconciliation, NotificationReconciliation.Source.AUDIT);
            var audits = jdbc.sql("""
                    SELECT action FROM audit_log WHERE user_account_id = :owner
                        AND entity_type = 'CUSTOMER_UPI_PIN' AND communication_type = 'UPI_PIN_CHANGED'
                    """).param("owner", owner.userId()).query(String.class).list();
            assertThat(audits).containsExactlyInAnyOrder(actions);
            assertThat(jdbc.sql("""
                    SELECT count(*) FROM audit_log WHERE user_account_id = :owner
                        AND action IN ('UPI_PIN_ATTEMPT_FAILED', 'UPI_PIN_TEMPORARILY_BLOCKED')
                        AND communication_type IS NOT NULL
                    """).param("owner", owner.userId()).query(Long.class).single()).isZero();
            var notices = jdbc.sql("""
                    SELECT a.action || ':' || n.recipient_id || ':' || coalesce(d.channel, 'missing')
                    FROM notification n JOIN audit_log a ON a.id = n.event_id
                    LEFT JOIN notification_delivery d ON d.notification_id = n.id
                    WHERE a.user_account_id = :owner AND n.type = 'UPI_PIN_CHANGED'
                        AND n.reference_id = CAST(a.entity_id AS uuid) AND n.title = 'UPI PIN updated'
                    """).param("owner", owner.userId()).query(String.class).list();
            assertThat(notices).containsExactlyInAnyOrder(java.util.Arrays.stream(actions)
                    .map(action -> action + ":" + owner.userId() + ":EMAIL").toArray(String[]::new));
        }
    }

    private MockHttpServletRequestBuilder pinRequest(Session owner, String operation, String currentPin,
                                                     String newPin, String challenge) {
        return jsonPost(PINS + "/" + operation, pinBody(currentPin, newPin, challenge))
                .header(HttpHeaders.AUTHORIZATION, owner.bearer());
    }

    private String pinBody(String currentPin, String newPin, String challenge) {
        var body = new java.util.LinkedHashMap<String, String>();
        body.put("newPin", newPin);
        if (currentPin != null) {
            body.put("currentPin", currentPin);
        }
        if (challenge != null) {
            body.put("verificationChallengeId", challenge);
        }
        return json.writeValueAsString(body);
    }

    private MockHttpServletRequestBuilder verifyPinRequest(Session owner, String challenge, String code) {
        return jsonPost(PINS + "/challenges/" + challenge + "/verify", codeBody(code))
                .header(HttpHeaders.AUTHORIZATION, owner.bearer());
    }

    private String openPinChallenge(Session owner, String operation, String currentPin, String newPin) throws Exception {
        return response(mvc.perform(pinRequest(owner, operation, currentPin, newPin, null))
                .andExpect(status().isAccepted()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED"))
                .andExpect(jsonPath("$.newPin").doesNotExist()).andReturn()).path("challengeId").asString();
    }

    private String verifiedPinChallenge(Session owner, String operation, String currentPin, String newPin) throws Exception {
        String beforeMail = latestMail();
        String challenge = openPinChallenge(owner, operation, currentPin, newPin);
        mvc.perform(verifyPinRequest(owner, challenge, latestCode(6, owner.email(), beforeMail)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"));
        return challenge;
    }

    private PinCredential pinCredential(JdbcClient jdbc, Session owner) {
        return jdbc.sql("""
                SELECT p.revision, p.pin_hash FROM customer_upi_pin p JOIN customer c ON c.id = p.customer_id
                WHERE c.user_account_id = :owner
                """).param("owner", owner.userId()).query((rs, row) ->
                new PinCredential(rs.getObject("revision", UUID.class), rs.getString("pin_hash"))).single();
    }

    private long pinAudit(JdbcClient jdbc, Session owner, String action) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE user_account_id = :owner AND action = :action")
                .param("owner", owner.userId()).param("action", action).query(Long.class).single();
    }

    private record PinCredential(UUID revision, String hash) {
        @Override public String toString() { return "PinCredential[REDACTED]"; }
    }

    @Test
    void bootstrappedAdminProvisionsStaffAndFundsAccountsForAuthenticatedCustomers(
            @Autowired FirstAdminProvisioningService bootstrap, @Autowired JdbcClient jdbc,
            @Autowired IdempotencyRetentionCleanup cleanup, @Autowired AccountExpiry expiry,
            @Autowired AccountAccess accountAccess) throws Exception {
        clock.advance(Duration.between(clock.instant(), Instant.now().minusSeconds(1)));
        UUID firstAdminId = bootstrap.provision(FIRST_ADMIN.loginId(), FIRST_ADMIN.password(), FIRST_ADMIN.fullName(),
                FIRST_ADMIN.number(), FIRST_ADMIN.email());
        String pending = startEmployeeLogin(FIRST_ADMIN);
        String code = latestCode(8, FIRST_ADMIN.email());
        mvc.perform(jsonPost(COMPLETE, challengeBody(pending, code)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        mvc.perform(post(CHALLENGES + pending + "/resend"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        MvcResult signedIn = completeEmployee(pending, code, UserRole.ADMIN);
        assertThat(response(signedIn).path("user").path("userId").asString()).isEqualTo(firstAdminId.toString());
        String adminBearer = bearer(signedIn);
        mvc.perform(get(ME).header(HttpHeaders.AUTHORIZATION, adminBearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("ADMIN"));
        BigDecimal opening = position(adminBearer);
        var proxy = ProductionHttpFixture.proxy(mvc);
        proxy.perform(jsonPost(LEDGER + "/injections", """
                {"amount":75,"reason":"Employee onboarding fixture"}
                """).header(HttpHeaders.AUTHORIZATION, adminBearer).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isCreated());
        assertThat(position(adminBearer)).isEqualByComparingTo(opening.add(BigDecimal.valueOf(75)));

        var unrelatedProof = new java.util.HashMap<>(FIRST_MANAGER.fields());
        unrelatedProof.put("verificationChallengeId", pending);
        mvc.perform(provisioningPost("/api/v1/admin/managers", json.writeValueAsString(unrelatedProof),
                adminBearer, UUID.randomUUID().toString()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        Provisioned manager = provision(FIRST_ADMIN, adminBearer, FIRST_MANAGER, UserRole.MANAGER, false);
        String managerBearer = bearer(loginEmployee(FIRST_MANAGER, UserRole.MANAGER));
        for (String employee : List.of(managerBearer, adminBearer)) {
            proxy.perform(get(PINS + "/status").header(HttpHeaders.AUTHORIZATION, employee))
                    .andExpect(status().isForbidden());
        }
        var assigned = createBranch(adminBearer, manager, "MAILPIT-TEST");
        proxy.perform(get("/api/v1/manager/branches").header(HttpHeaders.AUTHORIZATION, managerBearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.branches.length()").value(1))
                .andExpect(jsonPath("$.branches[0].branchId").value(assigned.toString()));
        mvc.perform(jsonPost("/api/v1/admin/admins", json.writeValueAsString(ADDITIONAL_ADMIN.fields()))
                .header(HttpHeaders.AUTHORIZATION, managerBearer).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isForbidden());

        Provisioned secondAdmin = provision(FIRST_ADMIN, adminBearer, ADDITIONAL_ADMIN, UserRole.ADMIN, true);
        String secondaryBearer = bearer(loginEmployee(ADDITIONAL_ADMIN, UserRole.ADMIN));
        var secondary = jwtAuthentication(secondaryBearer);
        var secondaryPrincipal = (AuthenticatedIdentity) secondary.getPrincipal();
        assertThat(secondaryPrincipal.userId()).isEqualTo(secondAdmin.userId());
        assertThat(secondary.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .filteredOn(authority -> authority.startsWith("ROLE_")).containsExactly("ROLE_ADMIN");
        mvc.perform(get("/api/v1/manager/branches").header(HttpHeaders.AUTHORIZATION, secondaryBearer))
                .andExpect(status().isForbidden());
        assertThat(position(secondaryBearer)).isEqualByComparingTo(opening.add(BigDecimal.valueOf(50)));
        assertThat(jdbc.sql("SELECT role FROM user_account WHERE id = :id").param("id", manager.userId())
                .query(String.class).single()).isEqualTo("MANAGER");
        assertThat(jdbc.sql("""
                SELECT count(*) FROM employee e JOIN user_account u ON u.id = e.user_account_id
                WHERE u.login_id = :login AND u.role = 'ADMIN' AND e.user_account_role = 'ADMIN'
                """).param("login", ADDITIONAL_ADMIN.loginId()).query(Long.class).single()).isOne();

        Provisioned otherManager = provision(ADDITIONAL_ADMIN, secondaryBearer, SECOND_MANAGER, UserRole.MANAGER, false);
        var other = createBranch(secondaryBearer, otherManager, "MAILPIT-OTHER");
        mvc.perform(get("/api/v1/manager/branches").header(HttpHeaders.AUTHORIZATION, managerBearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.branches.length()").value(1))
                .andExpect(jsonPath("$.branches[0].branchId").value(assigned.toString()));
        var managerIdentity = (AuthenticatedIdentity) jwtAuthentication(managerBearer).getPrincipal();
        var read = new TransactionTemplate(transactions);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        read.executeWithoutResult(status -> branchAccess.requireAuthorizedBranch(managerIdentity, assigned));
        assertThatThrownBy(() -> read.executeWithoutResult(status -> branchAccess.requireAuthorizedBranch(managerIdentity, other)))
                .isInstanceOfSatisfying(ApexBankException.class, failure -> assertThat(failure.getErrorCode()).isEqualTo("ACCESS_DENIED"));
        mvc.perform(get("/api/v1/admin/branches/" + other).header(HttpHeaders.AUTHORIZATION, managerBearer))
                .andExpect(status().isForbidden());

        exerciseFundedAccounts(adminBearer, managerBearer, assigned, other, jdbc, cleanup, expiry, accountAccess);

        var refreshed = mvc.perform(employeeSession(EMPLOYEE + "/refresh", refreshCookie(signedIn)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.refreshToken").doesNotExist()).andReturn();
        mvc.perform(employeeSession(EMPLOYEE + "/refresh", refreshCookie(signedIn))).andExpect(status().isUnauthorized());
        mvc.perform(employeeSession(EMPLOYEE + "/logout", refreshCookie(refreshed)))
                .andExpect(status().isNoContent()).andExpect(header().string(HttpHeaders.SET_COOKIE,
                        org.hamcrest.Matchers.containsString("Max-Age=0")));
        mvc.perform(employeeSession(EMPLOYEE + "/refresh", refreshCookie(refreshed))).andExpect(status().isUnauthorized());
    }

    private void exerciseFundedAccounts(String admin, String manager, UUID branch, UUID otherBranch, JdbcClient jdbc,
                                        IdempotencyRetentionCleanup cleanup, AccountExpiry expiry, AccountAccess accountAccess)
            throws Exception {
        jdbc.sql("""
                UPDATE bank_configuration SET initial_savings_account_funding = 6.25,
                    initial_current_account_funding = 8.40 WHERE id = 1
                """).update();
        var reconciliation = new OpeningReconciliation(jdbc);
        var original = reconciliation.state(branch);
        var owner = registerAndSignIn("opening-owner", "9500000132");
        var other = registerAndSignIn("opening-other", "9500000133");
        mvc.perform(verifyPaymentRecipient(owner, "PHONE", "phoneNumber", "9500000132"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("DESTINATION_PHONE_NOT_FOUND"));

        mvc.perform(get("/api/v1/account-types").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].code").value("SAVINGS"))
                .andExpect(jsonPath("$.items[0].available").value(true))
                .andExpect(jsonPath("$.items[1].code").value("CURRENT"))
                .andExpect(jsonPath("$.items[1].available").value(true));
        var branches = response(mvc.perform(get("/api/v1/branches").param("status", "ACTIVE")
                .header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk()).andReturn());
        assertThat(branches.path("items").valueStream().map(item -> item.path("branchId").stringValue())).contains(branch.toString());
        for (String employee : List.of(admin, manager)) {
            mvc.perform(openAccount(employee, UUID.randomUUID(), "SAVINGS", branch)).andExpect(status().isForbidden());
        }

        UUID savingsKey = UUID.randomUUID();
        var savings = response(mvc.perform(openAccount(owner.bearer(), savingsKey, "SAVINGS", branch))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.balance").value(6.25))
                .andExpect(jsonPath("$.isPrimaryForDefaultPhoneUpi").value(true)).andReturn());
        UUID savingsId = UUID.fromString(savings.path("accountId").stringValue());
        assertThat(position(admin)).isEqualByComparingTo(original.central().subtract(new BigDecimal("6.25")));
        mvc.perform(get("/api/v1/admin/branches/" + branch).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.branchFunds").value(original.branchFunds().doubleValue()))
                .andExpect(jsonPath("$.customerDepositPosition").value(6.25));
        assertDefaultUpi(jdbc, owner, savingsId);

        var current = response(mvc.perform(openAccount(owner.bearer(), UUID.randomUUID(), "CURRENT", branch))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.balance").value(8.40))
                .andExpect(jsonPath("$.isPrimaryForDefaultPhoneUpi").value(false)).andReturn());
        UUID currentId = UUID.fromString(current.path("accountId").stringValue());
        assertDefaultUpi(jdbc, owner, savingsId);
        var accounts = response(mvc.perform(get(ACCOUNTS).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2)).andReturn()).path("items");
        assertThat(accounts.valueStream().map(item -> item.path("accountId").stringValue()))
                .containsExactlyInAnyOrder(savingsId.toString(), currentId.toString());
        assertThat(accounts.valueStream().filter(item -> item.path("isPrimaryForDefaultPhoneUpi").asBoolean())
                .map(item -> item.path("accountId").stringValue())).containsExactly(savingsId.toString());
        for (UUID account : List.of(savingsId, currentId)) {
            mvc.perform(get(ACCOUNTS + "/" + account).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.accountId").value(account.toString()));
            mvc.perform(get(ACCOUNTS + "/" + account).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("ACCOUNT_NOT_FOUND"));
        }

        var funded = reconciliation.state(branch);
        assertThat(funded.capital()).isEqualByComparingTo(original.capital());
        assertThat(funded.assets()).isEqualByComparingTo(original.assets());
        assertThat(funded.branchFunds()).isEqualByComparingTo(original.branchFunds());
        assertThat(funded.central()).isEqualByComparingTo(original.central().subtract(new BigDecimal("14.65")));
        assertThat(funded.deposits()).isEqualByComparingTo(original.deposits().add(new BigDecimal("14.65")));
        reconciliation.verify();

        var replay = response(mvc.perform(openAccount(owner.bearer(), savingsKey, "SAVINGS", branch))
                .andExpect(status().isCreated()).andReturn());
        assertThat(replay).isEqualTo(savings);
        assertThat(reconciliation.state(branch)).isEqualTo(funded);
        reconciliation.verify();

        jdbc.sql("UPDATE bank_configuration SET initial_current_account_funding = 40.00 WHERE id = 1").update();
        mvc.perform(openAccount(other.bearer(), UUID.randomUUID(), "CURRENT", branch))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INSUFFICIENT_CENTRAL_LEDGER_FUNDS"));
        assertThat(reconciliation.state(branch)).isEqualTo(funded);
        assertThat(jdbc.sql("SELECT count(*) FROM financial_transaction WHERE status = 'FAILED' AND transaction_type = 'ACCOUNT_INITIAL_FUNDING'")
                .query(Long.class).single()).isOne();
        reconciliation.verify();

        UUID retryKey = UUID.randomUUID();
        jdbc.sql("""
                CREATE FUNCTION fixture_reject_final_opening_audit() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.action = 'ACCOUNT_CREATION' THEN
                        RAISE EXCEPTION 'fixture interrupted account opening';
                    END IF;
                    RETURN NEW;
                END;
                $$
                """).update();
        jdbc.sql("""
                CREATE TRIGGER fixture_reject_final_opening_audit BEFORE INSERT ON audit_log
                FOR EACH ROW EXECUTE FUNCTION fixture_reject_final_opening_audit()
                """).update();
        try {
            mvc.perform(openAccount(other.bearer(), retryKey, "SAVINGS", branch))
                    .andExpect(status().is5xxServerError());
        } finally {
            jdbc.sql("DROP TRIGGER fixture_reject_final_opening_audit ON audit_log").update();
            jdbc.sql("DROP FUNCTION fixture_reject_final_opening_audit()").update();
        }
        assertThat(reconciliation.state(branch)).isEqualTo(funded);
        reconciliation.verify();
        mvc.perform(openAccount(other.bearer(), retryKey, "SAVINGS", branch)).andExpect(status().isCreated());
        reconciliation.verify();

        var beforeCleanup = reconciliation.state(branch);
        int expired = jdbc.sql("""
                UPDATE idempotency_record SET expires_at = updated_at + interval '1 microsecond'
                WHERE operation_type = 'ACCOUNT_CREATION' AND result_reference = (
                    SELECT financial_transaction_id FROM account_opening_funding WHERE account_id = :account
                )
                """).param("account", savingsId).update();
        assertThat(expired).isOne();
        int removed = new TransactionTemplate(transactions).execute(tx -> cleanup.deleteExpiredBatch(
                clock.instant().plusSeconds(2), IdempotencyRetentionCleanup.MAX_BATCH_SIZE));
        assertThat(removed).isOne();
        assertThat(reconciliation.state(branch)).isEqualTo(beforeCleanup);
        assertDefaultUpi(jdbc, owner, savingsId);
        mvc.perform(get(ACCOUNTS + "/" + savingsId).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.balance").value(6.25));
        reconciliation.verify();
        exerciseSuspension(owner, other, manager, admin, branch, otherBranch, savingsId, currentId, jdbc, expiry, accountAccess);
        exerciseClosure(other, manager, branch, jdbc, expiry);
        exerciseTransfers(owner, other, savingsId, currentId, branch, jdbc);
        Session crossBranchRecipient = exerciseSavedRecipients(owner, other, admin, currentId, branch, otherBranch, jdbc);
        exerciseCustomUpis(owner, other, manager, branch, savingsId, currentId, jdbc);
        exerciseUpiPayments(owner, other, crossBranchRecipient, manager, branch, otherBranch, savingsId, currentId, jdbc);
    }

    private void exerciseUpiPayments(Session owner, Session other, Session cross, String manager, UUID branch,
                                     UUID otherBranch, UUID savings, UUID current, JdbcClient jdbc) throws Exception {
        String pin = "064751";
        String nextPin = "807429";
        String alias = "apex.pay@upi-test";
        String phone = "9500000134";
        UUID otherSavings = ownedAccount(jdbc, other, "SAVINGS");
        UUID crossSavings = ownedAccount(jdbc, cross, "SAVINGS");
        String setup = verifiedPinChallenge(owner, "setup", null, pin);
        mvc.perform(pinRequest(owner, "setup", null, pin, setup)).andExpect(status().isNoContent());
        jdbc.sql("""
                UPDATE bank_configuration SET transfer_otp_threshold = 0.50, upi_fee = 0, upi_maximum = 100,
                    transfer_daily_count = NULL WHERE id = 1
                """).update();

        var reconciliation = new OpeningReconciliation(jdbc);
        var before = reconciliation.state(branch);
        var crossBefore = reconciliation.state(otherBranch);
        mvc.perform(verifyPaymentRecipient(owner, "UPI", "upiAddress", "APEX.PAY@UPI-TEST"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.transferMethod").value("UPI"))
                .andExpect(jsonPath("$.recipient.upiAddress").value(alias))
                .andExpect(jsonPath("$.recipient.accountHolderName").isNotEmpty())
                .andExpect(jsonPath("$.recipient.profilePhoto").doesNotExist())
                .andExpect(jsonPath("$.recipient.accountNumber").doesNotExist())
                .andExpect(jsonPath("$.recipient.balance").doesNotExist());
        mvc.perform(verifyPaymentRecipient(owner, "PHONE", "phoneNumber", phone))
                .andExpect(status().isOk()).andExpect(jsonPath("$.transferMethod").value("PHONE"))
                .andExpect(jsonPath("$.recipient.phoneNumber").value(phone))
                .andExpect(jsonPath("$.recipient.profilePhoto.available").value(false))
                .andExpect(jsonPath("$.recipient.profilePhoto.url").doesNotExist())
                .andExpect(jsonPath("$.recipient.upiAddress").doesNotExist());
        mvc.perform(verifyPaymentRecipient(owner, "PHONE", "phoneNumber", "+91" + phone))
                .andExpect(status().isBadRequest());
        mvc.perform(verifyPaymentRecipient(owner, "UPI", "upiAddress", "missing@upi-test"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("DESTINATION_UPI_NOT_FOUND"));
        mvc.perform(verifyPaymentRecipient(owner, "PHONE", "phoneNumber", "9999999999"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("DESTINATION_PHONE_NOT_FOUND"));
        mvc.perform(addressPayment(owner, "upi", savings, alias, "0.25", nextPin, UUID.randomUUID(), null))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("INVALID_UPI_PIN"));
        mvc.perform(addressPayment(owner, "phone", otherSavings, phone, "0.25", pin, UUID.randomUUID(), null))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SOURCE_ACCOUNT_NOT_FOUND"));
        assertThat(reconciliation.state(branch)).isEqualTo(before);

        UUID sameKey = UUID.randomUUID();
        var same = response(mvc.perform(addressPayment(owner, "upi", savings, alias, "0.25", pin, sameKey, null))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.transferMethod").value("UPI"))
                .andExpect(jsonPath("$.fees").value(0)).andExpect(jsonPath("$.destinationAccountNumber").doesNotExist())
                .andExpect(jsonPath("$.upiPin").doesNotExist()).andReturn());
        String sameRef = same.path("transactionReference").asString();
        var afterSame = reconciliation.state(branch);
        assertThat(afterSame.branchMovements()).isEqualTo(before.branchMovements());
        assertThat(afterSame.deposits()).isEqualByComparingTo(before.deposits());
        assertThat(afterSame.accountEffects()).isEqualTo(before.accountEffects() + 2);
        assertThat(transferPartyAccount(jdbc, sameRef)).isEqualTo(otherSavings);

        jdbc.sql("UPDATE bank_configuration SET upi_fee = 0.05 WHERE id = 1").update();
        var phoneResult = response(mvc.perform(addressPayment(owner, "phone", savings, phone, "0.30", pin,
                        UUID.randomUUID(), null)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.transferMethod").value("UPI")).andExpect(jsonPath("$.fees").value(0.05)).andReturn());
        String phoneRef = phoneResult.path("transactionReference").asString();
        assertThat(transferPartyAccount(jdbc, phoneRef)).isEqualTo(crossSavings);
        var afterCross = reconciliation.state(branch);
        assertThat(afterCross.branchMovements()).isEqualTo(afterSame.branchMovements() + 2);
        assertThat(afterCross.deposits()).isEqualByComparingTo(afterSame.deposits().subtract(new BigDecimal("0.35")));
        assertThat(reconciliation.state(otherBranch).deposits())
                .isEqualByComparingTo(crossBefore.deposits().add(new BigDecimal("0.30")));
        assertThat(afterCross.central()).isEqualByComparingTo(before.central());
        assertThat(afterCross.branchFunds()).isEqualByComparingTo(before.branchFunds());
        assertThat(reconciliation.state(otherBranch).branchFunds()).isEqualByComparingTo(crossBefore.branchFunds());

        UUID otpKey = UUID.randomUUID();
        String lastMail = latestMail();
        String otp = openUpiTransferChallenge(owner, "upi", savings, alias, "0.75", pin, otpKey);
        String code = latestCode(6, owner.email(), lastMail);
        String wrongCode = (code.startsWith("0") ? "1" : "0") + code.substring(1);
        mvc.perform(verifyUpiTransferRequest(owner, otp, wrongCode)).andExpect(status().isBadRequest());
        mvc.perform(addressPayment(owner, "upi", savings, alias, "0.75", pin, otpKey, otp)).andExpect(status().isForbidden());
        mvc.perform(verifyUpiTransferRequest(owner, otp, code)).andExpect(status().isOk());
        mvc.perform(addressPayment(owner, "upi", savings, alias, "0.76", pin, otpKey, otp))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("TRANSFER_AUTHENTICATION_REQUIRED"));
        String otpRef;
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            java.util.concurrent.Callable<JsonNode> submit = () -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return response(mvc.perform(addressPayment(owner, "upi", savings, alias, "0.75", pin, otpKey, otp))
                        .andExpect(status().isCreated()).andReturn());
            };
            var first = executor.submit(submit);
            var second = executor.submit(submit);
            start.countDown();
            var finalized = first.get(10, TimeUnit.SECONDS);
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(finalized);
            otpRef = finalized.path("transactionReference").asString();
        }
        assertThat(paymentProofState(jdbc, otp)).isEqualTo("CONSUMED");
        assertThat(reconciliation.state(branch).successfulEvents()).isEqualTo(afterCross.successfulEvents() + 1);

        var afterOtp = reconciliation.state(branch);
        UUID reuseKey = UUID.randomUUID();
        String reusedProof = verifiedUpiTransferChallenge(owner, "upi", savings, alias, "0.70", pin, reuseKey);
        UUID oldUpi = customUpiId(jdbc, alias);
        mvc.perform(delete("/api/v1/upis/" + oldUpi).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isNoContent());
        mvc.perform(createCustomUpi(other, otherSavings, UUID.randomUUID(), "apex.pay")).andExpect(status().isCreated());
        assertThat(customUpiId(jdbc, alias)).isNotEqualTo(oldUpi);
        mvc.perform(addressPayment(owner, "upi", savings, alias, "0.70", pin, reuseKey, reusedProof))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("TRANSFER_AUTHENTICATION_REQUIRED"));
        mvc.perform(delete("/api/v1/upis/" + customUpiId(jdbc, alias)).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isNoContent());
        mvc.perform(createCustomUpi(cross, crossSavings, UUID.randomUUID(), "apex.pay")).andExpect(status().isCreated());
        assertThat(response(mvc.perform(addressPayment(owner, "upi", savings, alias, "0.25", pin, sameKey, null))
                .andExpect(status().isCreated()).andReturn())).isEqualTo(same);
        assertThat(transferPartyAccount(jdbc, sameRef)).isEqualTo(otherSavings);
        assertThat(reconciliation.state(branch)).isEqualTo(afterOtp);

        String otherPhone = "9500000133";
        UUID remapKey = UUID.randomUUID();
        String remappedProof = verifiedUpiTransferChallenge(owner, "phone", savings, otherPhone, "0.70", pin, remapKey);
        verifyPaymentWaitsForRemap(other, otherSavings, jdbc,
                addressPayment(owner, "phone", savings, otherPhone, "0.70", pin, remapKey, remappedProof));
        mvc.perform(addressPayment(owner, "phone", savings, otherPhone, "0.70", pin, remapKey, remappedProof))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("TRANSFER_AUTHENTICATION_REQUIRED"));
        jdbc.sql("UPDATE bank_configuration SET transfer_otp_threshold = 100 WHERE id = 1").update();
        mvc.perform(addressPayment(owner, "phone", savings, otherPhone, "0.70", pin, remapKey, null))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        jdbc.sql("UPDATE bank_configuration SET transfer_otp_threshold = 0.50 WHERE id = 1").update();
        UUID stalePinKey = UUID.randomUUID();
        String stalePin = verifiedUpiTransferChallenge(owner, "phone", savings, phone, "0.70", pin, stalePinKey);
        String change = verifiedPinChallenge(owner, "change", pin, nextPin);
        mvc.perform(pinRequest(owner, "change", pin, nextPin, change)).andExpect(status().isNoContent());
        mvc.perform(addressPayment(owner, "phone", savings, phone, "0.70", nextPin, stalePinKey, stalePin))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("TRANSFER_AUTHENTICATION_REQUIRED"));
        assertThat(reconciliation.state(branch)).isEqualTo(afterOtp);

        String managed = "/api/v1/manager/branches/" + branch + "/accounts/" + otherSavings;
        mvc.perform(lifecyclePost(managed + "/suspension", manager, UUID.randomUUID(), """
                {"duration":{"value":1,"unit":"HOURS"},"reason":"Phone eligibility test"}
                """)).andExpect(status().isOk());
        mvc.perform(verifyPaymentRecipient(owner, "PHONE", "phoneNumber", otherPhone))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("DESTINATION_PHONE_NOT_FOUND"));
        mvc.perform(addressPayment(owner, "phone", savings, otherPhone, "0.20", nextPin, UUID.randomUUID(), null))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("DESTINATION_PHONE_NOT_FOUND"));
        mvc.perform(lifecyclePost(managed + "/reactivation", manager, UUID.randomUUID(), "{}")).andExpect(status().isOk());

        jdbc.sql("UPDATE bank_configuration SET transfer_otp_threshold = 100 WHERE id = 1").update();
        UUID failedKey = UUID.randomUUID();
        var failed = response(mvc.perform(addressPayment(owner, "phone", savings, phone, "50.00", nextPin, failedKey, null))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.failureReason").value("INSUFFICIENT_FUNDS"))
                .andExpect(jsonPath("$.fees").value(0)).andReturn());
        String failedRef = failed.path("transactionReference").asString();
        assertThat(response(mvc.perform(addressPayment(owner, "phone", savings, phone, "50", nextPin, failedKey, null))
                .andExpect(status().isConflict()).andReturn())).isEqualTo(failed);
        assertThat(reconciliation.state(branch)).isEqualTo(afterOtp);

        long spentCount = jdbc.sql("""
                SELECT count(*) FROM financial_transaction f JOIN transaction_party p ON f.id = p.financial_transaction_id
                JOIN customer c ON c.id = p.customer_id
                WHERE c.user_account_id = :owner AND p.transfer_role = 'SOURCE' AND f.status = 'SUCCESS'
                    AND f.transaction_type = 'ACCOUNT_TRANSFER'
                    AND (f.transaction_at AT TIME ZONE 'Asia/Kolkata')::date =
                        (clock_timestamp() AT TIME ZONE 'Asia/Kolkata')::date
                """).param("owner", owner.userId()).query(Long.class).single();
        jdbc.sql("UPDATE bank_configuration SET transfer_daily_count = :limit WHERE id = 1")
                .param("limit", Math.toIntExact(spentCount + 1)).update();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var upi = executor.submit(() -> callPaymentAfter(start,
                    addressPayment(owner, "upi", savings, alias, "0.15", nextPin, UUID.randomUUID(), null)));
            var own = executor.submit(() -> callPaymentAfter(start, lifecyclePost("/api/v1/transfers/own-account",
                    owner.bearer(), UUID.randomUUID(), json.writeValueAsString(
                            Map.of("sourceAccountId", current, "destinationAccountId", savings, "amount", new BigDecimal("0.15"))))));
            start.countDown();
            var results = List.of(upi.get(10, TimeUnit.SECONDS), own.get(10, TimeUnit.SECONDS));
            assertThat(results).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(201, 409);
            assertThat(response(results.stream().filter(result -> result.getResponse().getStatus() == 409).findFirst().orElseThrow())
                    .path("code").asString()).isEqualTo("TRANSFER_LIMIT_EXCEEDED");
        } finally {
            jdbc.sql("UPDATE bank_configuration SET transfer_daily_count = NULL WHERE id = 1").update();
        }
        assertThat(reconciliation.state(branch).successfulEvents()).isEqualTo(afterOtp.successfulEvents() + 1);

        String history = "/api/v1/transactions";
        var list = response(mvc.perform(get(history).param("transferMethod", "UPI")
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andReturn()).path("items");
        assertThat(list.valueStream().map(item -> item.path("transactionReference").asString()))
                .contains(sameRef, phoneRef, otpRef, failedRef).doesNotHaveDuplicates();
        mvc.perform(get(history + "/" + phoneRef).header(HttpHeaders.AUTHORIZATION, cross.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accountEffects.length()").value(1))
                .andExpect(jsonPath("$.accountEffects[0].direction").value("CREDIT"))
                .andExpect(jsonPath("$.sourceAccount.accountNumber").doesNotExist());
        mvc.perform(get(history + "/" + phoneRef).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TRANSACTION_NOT_FOUND"));
        mvc.perform(get(history + "/" + failedRef).header(HttpHeaders.AUTHORIZATION, cross.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(get(history + "/" + failedRef).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accountEffects.length()").value(0));
        mvc.perform(get(ACCOUNTS + "/" + savings + "/transactions").param("transferMethod", "UPI")
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(4)));
        reconciliation.verifyTransfers();
        exerciseMoneyRequests(owner, cross, current, crossSavings, branch, otherBranch, nextPin, jdbc);
    }

    private void exerciseMoneyRequests(Session payer, Session requester, UUID source, UUID destination,
                                       UUID payerBranch, UUID receiverBranch, String pin, JdbcClient jdbc) throws Exception {
        jdbc.sql("""
                UPDATE bank_configuration SET money_request_validity_hours = 24, transfer_otp_threshold = .40 WHERE id = 1
                """).update();
        String payerPhone = "9500000132";
        mvc.perform(verifyPaymentRecipient(requester, "PHONE", "phoneNumber", payerPhone))
                .andExpect(status().isOk()).andExpect(jsonPath("$.recipient.accountHolderName").isNotEmpty());

        var upis = response(mvc.perform(get("/api/v1/upis").header(HttpHeaders.AUTHORIZATION, requester.bearer()))
                .andExpect(status().isOk()).andReturn()).path("items");
        String receivingUpi = upis.valueStream().filter(upi -> "apex.pay@upi-test".equals(upi.path("upiAddress").asString()))
                .findFirst().orElseThrow().path("upiId").asString();
        String payload = json.writeValueAsString(Map.of("requesterUpiId", receivingUpi, "payerPhoneNumber", payerPhone,
                "amount", new BigDecimal(".45"), "remark", "Dinner share"));
        var reconciliation = new OpeningReconciliation(jdbc);
        var payerBefore = reconciliation.state(payerBranch);
        var receiverBefore = reconciliation.state(receiverBranch);
        BigDecimal sourceBefore = moneyRequestBalance(jdbc, source);
        BigDecimal destinationBefore = moneyRequestBalance(jdbc, destination);

        String request = createMoneyRequest(requester, payload, UUID.randomUUID()).path("moneyRequestId").asString();
        mvc.perform(get(MONEY_REQUESTS).param("direction", "OUTGOING").header(HttpHeaders.AUTHORIZATION, requester.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].moneyRequestId").value(request))
                .andExpect(jsonPath("$.items[0].receiver.accountNumber").isString());
        mvc.perform(get(MONEY_REQUESTS).param("direction", "INCOMING").header(HttpHeaders.AUTHORIZATION, payer.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].moneyRequestId").value(request))
                .andExpect(jsonPath("$.items[0].receiver.accountNumber").doesNotExist());
        assertThat(reconciliation.state(payerBranch)).isEqualTo(payerBefore);

        String accept = MONEY_REQUESTS + "/" + request + "/accept";
        UUID payKey = UUID.randomUUID();
        var payment = json.createObjectNode().put("sourceAccountId", source.toString()).put("upiPin", pin);
        String lastMail = latestMail();
        String challenge = response(mvc.perform(lifecyclePost(accept, payer.bearer(), payKey, payment.toString()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED"))
                .andReturn()).path("challengeId").asString();
        assertThat(reconciliation.state(payerBranch)).isEqualTo(payerBefore);
        mvc.perform(jsonPost(MONEY_REQUESTS + "/challenges/" + challenge + "/verify",
                        codeBody(latestCode(6, payer.email(), lastMail))).header(HttpHeaders.AUTHORIZATION, payer.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"));
        payment.put("verificationChallengeId", challenge);
        var paid = response(mvc.perform(lifecyclePost(accept, payer.bearer(), payKey, payment.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.amount").value(.45)).andReturn());
        assertThat(paymentProofState(jdbc, challenge)).isEqualTo("CONSUMED");
        String reference = paid.path("transactionId").asString();
        assertThat(transferPartyAccount(jdbc, reference)).isEqualTo(destination);
        assertThat(moneyRequestBalance(jdbc, source)).isEqualByComparingTo(sourceBefore.subtract(new BigDecimal(".50")));
        assertThat(moneyRequestBalance(jdbc, destination)).isEqualByComparingTo(destinationBefore.add(new BigDecimal(".45")));

        for (Session actor : List.of(payer, requester)) {
            mvc.perform(get(MONEY_REQUESTS + "/" + request).header(HttpHeaders.AUTHORIZATION, actor.bearer()))
                    .andExpect(status().isNotFound());
        }
        mvc.perform(get("/api/v1/transactions/" + reference).header(HttpHeaders.AUTHORIZATION, payer.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.transactionType").value("ACCOUNT_TRANSFER"))
                .andExpect(jsonPath("$.transferMethod").value("UPI")).andExpect(jsonPath("$.accountEffects[0].direction").value("DEBIT"));
        mvc.perform(get("/api/v1/transactions/" + reference).header(HttpHeaders.AUTHORIZATION, requester.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accountEffects[0].direction").value("CREDIT"))
                .andExpect(jsonPath("$.sourceAccount.accountNumber").doesNotExist());

        var payerAfter = reconciliation.state(payerBranch);
        var receiverAfter = reconciliation.state(receiverBranch);
        assertThat(payerAfter.deposits()).isEqualByComparingTo(payerBefore.deposits().subtract(new BigDecimal(".50")));
        assertThat(receiverAfter.deposits()).isEqualByComparingTo(receiverBefore.deposits().add(new BigDecimal(".45")));
        assertThat(payerAfter.branchMovements()).isEqualTo(payerBefore.branchMovements() + 2);
        assertThat(payerAfter.ledgerEntries()).isEqualTo(payerBefore.ledgerEntries() + 6);
        assertThat(payerAfter.branchFunds()).isEqualByComparingTo(payerBefore.branchFunds());
        assertThat(receiverAfter.branchFunds()).isEqualByComparingTo(receiverBefore.branchFunds());
        assertThat(payerAfter.central()).isEqualByComparingTo(payerBefore.central());

        payment.remove("verificationChallengeId");
        assertThat(response(mvc.perform(lifecyclePost(accept, payer.bearer(), payKey, payment.toString()))
                .andExpect(status().isOk()).andReturn())).isEqualTo(paid);

        resolveMoneyRequest(requester, payer, payload, "decline");
        resolveMoneyRequest(requester, requester, payload, "cancel");

        UUID expiredKey = UUID.randomUUID();
        var created = createMoneyRequest(requester, payload, expiredKey);
        String expired = created.path("moneyRequestId").asString();
        jdbc.sql("""
                UPDATE money_request SET created_at = clock_timestamp() - interval '2 days',
                    valid_till = clock_timestamp()
                WHERE id = :id
                """).param("id", UUID.fromString(expired)).update();
        mvc.perform(get(MONEY_REQUESTS + "/" + expired).header(HttpHeaders.AUTHORIZATION, payer.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.active").value(false));
        mvc.perform(get(MONEY_REQUESTS).param("direction", "INCOMING").header(HttpHeaders.AUTHORIZATION, payer.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        String expiredAccept = MONEY_REQUESTS + "/" + expired + "/accept";
        mvc.perform(lifecyclePost(expiredAccept, payer.bearer(), UUID.randomUUID(), payment.toString()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MONEY_REQUEST_EXPIRED"));
        assertThat(moneyRequests.removeExpiredBatch(MoneyRequests.MAX_EXPIRY_BATCH_SIZE)).isOne();
        mvc.perform(lifecyclePost(expiredAccept, payer.bearer(), UUID.randomUUID(), payment.toString()))
                .andExpect(status().isNotFound());
        assertThat(createMoneyRequest(requester, payload, expiredKey)).isEqualTo(created);
        assertThat(response(mvc.perform(lifecyclePost(accept, payer.bearer(), payKey, payment.toString()))
                .andExpect(status().isOk()).andReturn())).isEqualTo(paid);
        assertThat(reconciliation.state(payerBranch)).isEqualTo(payerAfter);
        assertThat(reconciliation.state(receiverBranch)).isEqualTo(receiverAfter);
        reconciliation.verifyTransfers();
    }

    private JsonNode createMoneyRequest(Session requester, String payload, UUID key) throws Exception {
        return response(mvc.perform(lifecyclePost(MONEY_REQUESTS, requester.bearer(), key, payload))
                .andExpect(status().isCreated()).andReturn());
    }

    private void resolveMoneyRequest(Session requester, Session actor, String payload, String action) throws Exception {
        String id = createMoneyRequest(requester, payload, UUID.randomUUID()).path("moneyRequestId").asString();
        String key = UUID.randomUUID().toString();
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(post(MONEY_REQUESTS + "/" + id + "/" + action).header(HttpHeaders.AUTHORIZATION, actor.bearer())
                    .header("Idempotency-Key", key)).andExpect(status().isNoContent());
        }
        mvc.perform(get(MONEY_REQUESTS + "/" + id).header(HttpHeaders.AUTHORIZATION, requester.bearer()))
                .andExpect(status().isNotFound());
    }

    private BigDecimal moneyRequestBalance(JdbcClient jdbc, UUID account) {
        return jdbc.sql("SELECT balance FROM account WHERE id = :id").param("id", account).query(BigDecimal.class).single();
    }

    private void verifyPaymentWaitsForRemap(Session recipient, UUID newDestination, JdbcClient jdbc,
                                           MockHttpServletRequestBuilder payment) throws Exception {
        var actor = (AuthenticatedIdentity) jwtAuthentication(recipient.bearer()).getPrincipal();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var submission = new TransactionTemplate(transactions).execute(tx -> {
                defaultUpi.map(actor, newDestination);
                var pending = executor.submit(() -> mvc.perform(payment)
                        .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("DESTINATION_PHONE_NOT_FOUND"))
                        .andReturn());
                org.awaitility.Awaitility.await().pollInSameThread().atMost(Duration.ofSeconds(5)).until(() -> jdbc.sql("""
                        SELECT EXISTS (
                            SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid))
                        )
                        """).query(Boolean.class).single());
                return pending;
            });
            submission.get(10, TimeUnit.SECONDS);
        }
    }

    private MvcResult callPaymentAfter(CountDownLatch start, MockHttpServletRequestBuilder request) throws Exception {
        assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
        return mvc.perform(request).andReturn();
    }

    private MockHttpServletRequestBuilder verifyPaymentRecipient(Session owner, String method, String field, String value) {
        return jsonPost("/api/v1/transfers/verify-recipient", json.writeValueAsString(
                Map.of("transferMethod", method, field, value))).header(HttpHeaders.AUTHORIZATION, owner.bearer());
    }

    private MockHttpServletRequestBuilder addressPayment(Session owner, String route, UUID source, String destination,
                                                         String amount, String pin, UUID key, String challenge) {
        var fields = new java.util.LinkedHashMap<String, Object>();
        fields.put("sourceAccountId", source);
        fields.put("upi".equals(route) ? "destinationUpiAddress" : "destinationPhoneNumber", destination);
        fields.put("amount", new BigDecimal(amount));
        fields.put("upiPin", pin);
        if (challenge != null) {
            fields.put("verificationChallengeId", challenge);
        }
        return lifecyclePost("/api/v1/transfers/" + route, owner.bearer(), key, json.writeValueAsString(fields));
    }

    private String openUpiTransferChallenge(Session owner, String route, UUID source, String destination,
                                            String amount, String pin, UUID key) throws Exception {
        return response(mvc.perform(addressPayment(owner, route, source, destination, amount, pin, key, null))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED"))
                .andReturn()).path("challengeId").asString();
    }

    private String verifiedUpiTransferChallenge(Session owner, String route, UUID source, String destination,
                                                String amount, String pin, UUID key) throws Exception {
        String previousMail = latestMail();
        String challenge = openUpiTransferChallenge(owner, route, source, destination, amount, pin, key);
        mvc.perform(verifyUpiTransferRequest(owner, challenge, latestCode(6, owner.email(), previousMail)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"));
        return challenge;
    }

    private MockHttpServletRequestBuilder verifyUpiTransferRequest(Session owner, String challenge, String code) {
        return jsonPost("/api/v1/transfers/challenges/" + challenge + "/verify", codeBody(code))
                .header(HttpHeaders.AUTHORIZATION, owner.bearer());
    }

    private UUID ownedAccount(JdbcClient jdbc, Session owner, String type) {
        return jdbc.sql("""
                SELECT a.id FROM account a JOIN customer c ON c.id = a.customer_id
                WHERE c.user_account_id = :owner AND a.account_type = :type AND a.status = 'ACTIVE'
                """).param("owner", owner.userId()).param("type", type).query(UUID.class).single();
    }

    private UUID customUpiId(JdbcClient jdbc, String address) {
        return jdbc.sql("SELECT id FROM upi WHERE upi_address = :address AND type = 'CUSTOM'")
                .param("address", address).query(UUID.class).single();
    }

    private UUID transferPartyAccount(JdbcClient jdbc, String reference) {
        return jdbc.sql("""
                SELECT p.account_id FROM transaction_party p JOIN financial_transaction f ON f.id = p.financial_transaction_id
                WHERE f.transaction_reference = :reference AND p.transfer_role = 'DESTINATION'
                """).param("reference", reference).query(UUID.class).single();
    }

    private void exerciseCustomUpis(Session owner, Session other, String manager, UUID branch,
                                    UUID savings, UUID current, JdbcClient jdbc) throws Exception {
        String route = "/api/v1/upis";
        var reconciliation = new OpeningReconciliation(jdbc);
        var before = reconciliation.state(branch);
        String history = "/api/v1/transactions";
        var originalHistory = response(mvc.perform(get(history).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andReturn());

        mvc.perform(get(route)).andExpect(status().isUnauthorized());
        mvc.perform(get(route).header(HttpHeaders.AUTHORIZATION, manager)).andExpect(status().isForbidden());
        String defaultId = response(mvc.perform(get(route).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].type").value("DEFAULT_PHONE"))
                .andExpect(jsonPath("$.items[0].accountId").value(current.toString())).andReturn())
                .path("items").get(0).path("upiId").asString();
        mvc.perform(delete(route + "/" + defaultId).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DEFAULT_UPI_MANAGED_BY_BANK"));

        for (String invalid : List.of("ab", "a".repeat(31), "_prefix", "space name", "abc@bank", "naïve",
                "01234567", "9876543210", "987654321012")) {
            mvc.perform(createCustomUpi(owner, savings, UUID.randomUUID(), invalid))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_UPI_PREFIX"));
        }
        mvc.perform(createCustomUpi(other, savings, UUID.randomUUID(), "foreign"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("ACCOUNT_NOT_FOUND"));
        mvc.perform(createCustomUpi(owner, savings, UUID.randomUUID(), "foreign")
                        .header(HttpHeaders.ORIGIN, "https://untrusted.example"))
                .andExpect(status().isForbidden());
        mvc.perform(createCustomUpi(owner, savings, UUID.randomUUID(), "duplicate")
                        .header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        UUID firstKey = UUID.randomUUID();
        var first = response(mvc.perform(createCustomUpi(owner, savings, firstKey, "Apex.Pay"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.upiAddress").value("apex.pay@upi-test"))
                .andExpect(jsonPath("$.type").value("CUSTOM")).andExpect(jsonPath("$.isPrimary").value(false)).andReturn());
        String firstId = first.path("upiId").asString();
        assertThat(response(mvc.perform(createCustomUpi(owner, savings, firstKey, "apex.pay"))
                .andExpect(status().isCreated()).andReturn())).isEqualTo(first);
        mvc.perform(createCustomUpi(owner, savings, firstKey, "changed"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        UUID otherAccount = jdbc.sql("""
                SELECT a.id FROM account a JOIN customer c ON a.customer_id = c.id
                WHERE c.user_account_id = :owner AND a.account_type = 'SAVINGS'
                """).param("owner", other.userId()).query(UUID.class).single();
        mvc.perform(createCustomUpi(other, otherAccount, UUID.randomUUID(), "APEX.PAY"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("UPI_ADDRESS_UNAVAILABLE"));
        mvc.perform(post(route + "/" + firstId + "/set-primary").header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(delete(route + "/" + firstId).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isNotFound());
        assertThat(response(mvc.perform(get(route).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isOk()).andReturn()).path("items").valueStream()
                .map(upi -> upi.path("upiId").asString())).doesNotContain(firstId);

        String secondId = response(mvc.perform(createCustomUpi(owner, savings, UUID.randomUUID(), "second-upi"))
                .andExpect(status().isCreated()).andReturn()).path("upiId").asString();
        assertThat(jdbc.sql("SELECT max_custom_upis_per_account FROM bank_configuration WHERE id = 1")
                .query(Integer.class).single()).isEqualTo(3);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var third = executor.submit(() -> createAtLimit(owner, savings, start, "third-upi"));
            var fourth = executor.submit(() -> createAtLimit(owner, savings, start, "fourth-upi"));
            start.countDown();
            assertThat(List.of(third.get(10, TimeUnit.SECONDS), fourth.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 409);
        }

        for (String id : List.of(firstId, secondId, secondId)) {
            mvc.perform(post(route + "/" + id + "/set-primary").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.isPrimary").value(true));
        }
        var selections = response(mvc.perform(get(route).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(4)).andReturn()).path("items");
        assertThat(selections.valueStream().filter(upi -> upi.path("isPrimary").asBoolean())
                .map(upi -> upi.path("upiId").asString())).containsExactly(secondId);
        assertThatThrownBy(() -> jdbc.sql("UPDATE upi SET custom_primary = TRUE WHERE id = :id")
                .param("id", UUID.fromString(firstId)).update()).hasStackTraceContaining("uk_upi_custom_primary_account");
        assertThatThrownBy(() -> jdbc.sql("UPDATE upi SET account_id = :account WHERE id = :id")
                .param("account", current).param("id", UUID.fromString(firstId)).update())
                .hasStackTraceContaining("UPI identity and custom account mapping are immutable");
        assertDefaultUpi(jdbc, owner, current);

        String managerPath = "/api/v1/manager/branches/" + branch + "/accounts/" + savings;
        mvc.perform(lifecyclePost(managerPath + "/suspension", manager, UUID.randomUUID(),
                """
                {"duration":{"value":1,"unit":"HOURS"},"reason":"UPI lifecycle test"}
                """))
                .andExpect(status().isOk());
        mvc.perform(post(route + "/" + firstId + "/set-primary").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ACCOUNT_NOT_ACTIVE"));
        mvc.perform(createCustomUpi(owner, savings, UUID.randomUUID(), "suspended"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ACCOUNT_NOT_ACTIVE"));
        mvc.perform(lifecyclePost(managerPath + "/reactivation", manager, UUID.randomUUID(), "{}"))
                .andExpect(status().isOk());
        mvc.perform(post(route + "/" + firstId + "/set-primary").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk());

        jdbc.sql("UPDATE bank_configuration SET max_custom_upis_per_account = 1 WHERE id = 1").update();
        try {
            mvc.perform(get(route).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(4));
            mvc.perform(createCustomUpi(owner, savings, UUID.randomUUID(), "over-limit"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CUSTOM_UPI_LIMIT_REACHED"));
            mvc.perform(createCustomUpi(owner, current, UUID.randomUUID(), "default-excluded"))
                    .andExpect(status().isCreated()).andExpect(jsonPath("$.accountId").value(current.toString()));
            mvc.perform(delete(route + "/" + firstId).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                    .andExpect(status().isNoContent());
            mvc.perform(createCustomUpi(owner, savings, firstKey, "apex.pay"))
                    .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("UPI_REMOVED"));
            var reused = response(mvc.perform(createCustomUpi(other, otherAccount, UUID.randomUUID(), "apex.pay"))
                    .andExpect(status().isCreated()).andReturn());
            assertThat(reused.path("upiId").asString()).isNotEqualTo(firstId);
            mvc.perform(createCustomUpi(owner, savings, firstKey, "apex.pay")).andExpect(status().isGone());
        } finally {
            jdbc.sql("UPDATE bank_configuration SET max_custom_upis_per_account = 3 WHERE id = 1").update();
        }

        assertThat(response(mvc.perform(get(history).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andReturn())).isEqualTo(originalHistory);
        assertThat(reconciliation.state(branch)).isEqualTo(before);
        reconciliation.verify();
    }

    private int createAtLimit(Session owner, UUID account, CountDownLatch start, String prefix) throws Exception {
        assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
        return mvc.perform(createCustomUpi(owner, account, UUID.randomUUID(), prefix)).andReturn().getResponse().getStatus();
    }

    private MockHttpServletRequestBuilder createCustomUpi(Session owner, UUID account, UUID key, String prefix) {
        return lifecyclePost(ACCOUNTS + "/" + account + "/upis", owner.bearer(), key,
                json.writeValueAsString(Map.of("prefix", prefix)));
    }

    private void exerciseTransfers(Session owner, Session other, UUID savings, UUID current, UUID branch, JdbcClient jdbc)
            throws Exception {
        jdbc.sql("""
                UPDATE bank_configuration SET transfer_minimum = 0.01, transfer_maximum = 100,
                    transfer_daily_maximum = 100, transfer_otp_threshold = 0.50, account_ifsc_fee = 0.05 WHERE id = 1
                """).update();
        var recipient = response(mvc.perform(get(ACCOUNTS).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isOk()).andReturn()).path("items").valueStream()
                .filter(item -> "SAVINGS".equals(item.path("accountType").asString())).findFirst().orElseThrow();
        String number = recipient.path("accountNumber").asString();
        String ifsc = recipient.path("branch").path("ifsc").asString();
        String verification = json.writeValueAsString(Map.of("transferMethod", "ACCOUNT_IFSC", "accountNumber", number, "ifsc", ifsc));
        var exactRecipient = response(mvc.perform(jsonPost("/api/v1/transfers/verify-recipient", verification)
                .header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk()).andReturn()).path("recipient");
        assertThat(exactRecipient.propertyNames()).containsExactlyInAnyOrder("accountNumber", "ifsc", "accountHolderName");
        assertThat(exactRecipient.path("accountNumber").asString()).isEqualTo(number);
        mvc.perform(jsonPost("/api/v1/transfers/verify-recipient", verification.replace(ifsc, "APEX0999999"))
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isNotFound());

        var reconciliation = new OpeningReconciliation(jdbc);
        var initial = reconciliation.state(branch);
        var ownRequest = json.writeValueAsString(Map.of("sourceAccountId", savings, "destinationAccountId", current,
                "amount", new BigDecimal(".25")));
        var own = response(mvc.perform(lifecyclePost("/api/v1/transfers/own-account", owner.bearer(), UUID.randomUUID(), ownRequest))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.transferMethod").value("OWN_ACCOUNT")).andReturn());
        String ownRef = own.path("transactionReference").asString();
        mvc.perform(lifecyclePost("/api/v1/transfers/own-account", other.bearer(), UUID.randomUUID(), ownRequest))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SOURCE_ACCOUNT_NOT_FOUND"));

        String endpoint = "/api/v1/transfers/account-ifsc";
        UUID key = UUID.randomUUID();
        String beforeMail = latestMail();
        var base = Map.<String, Object>of("sourceAccountId", savings, "destinationAccountNumber", number,
                "destinationIfsc", ifsc, "amount", new BigDecimal("1.50"), "remark", "Fixture transfer");
        String body = json.writeValueAsString(base);
        var during = reconciliation.state(branch);
        var initiated = response(mvc.perform(lifecyclePost(endpoint, owner.bearer(), key, body))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED")).andReturn());
        assertThat(reconciliation.state(branch)).isEqualTo(during);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM idempotency_record WHERE user_account_id = :id AND operation_type = 'IMMEDIATE_TRANSFER'
                """).param("id", owner.userId()).query(Long.class).single()).isOne();
        String challenge = initiated.path("challengeId").asString();
        String code = latestCode(6, owner.email(), beforeMail);
        String otpPath = "/api/v1/transfers/challenges/" + challenge + "/verify";
        mvc.perform(jsonPost(otpPath, codeBody(code)).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isForbidden());
        String wrongCode = (code.startsWith("0") ? "1" : "0") + code.substring(1);
        mvc.perform(jsonPost(otpPath, codeBody(wrongCode)).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OTP"));
        mvc.perform(jsonPost(otpPath, codeBody(code)).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"));

        var completed = new java.util.LinkedHashMap<>(base);
        completed.put("verificationChallengeId", challenge);
        var modified = new java.util.LinkedHashMap<>(completed);
        modified.put("amount", new BigDecimal("1.51"));
        mvc.perform(lifecyclePost(endpoint, owner.bearer(), key, json.writeValueAsString(modified)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("TRANSFER_AUTHENTICATION_REQUIRED"));
        mvc.perform(lifecyclePost(endpoint, owner.bearer(), UUID.randomUUID(), json.writeValueAsString(completed)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("TRANSFER_AUTHENTICATION_REQUIRED"));
        assertThat(reconciliation.state(branch)).isEqualTo(during);

        String completedBody = json.writeValueAsString(completed);
        jdbc.sql("""
                CREATE FUNCTION fixture_reject_payment_audit() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.action = 'IMMEDIATE_TRANSFER' THEN
                        RAISE EXCEPTION 'test rejection of payment audit';
                    END IF;
                    RETURN NEW;
                END;
                $$
                """).update();
        jdbc.sql("""
                CREATE TRIGGER fixture_reject_payment_audit BEFORE INSERT ON audit_log
                FOR EACH ROW EXECUTE FUNCTION fixture_reject_payment_audit()
                """).update();
        try {
            mvc.perform(lifecyclePost(endpoint, owner.bearer(), key, completedBody)).andExpect(status().is5xxServerError());
        } finally {
            jdbc.sql("DROP TRIGGER fixture_reject_payment_audit ON audit_log").update();
            jdbc.sql("DROP FUNCTION fixture_reject_payment_audit()").update();
        }
        assertThat(reconciliation.state(branch)).isEqualTo(during);
        assertThat(paymentProofState(jdbc, challenge)).isEqualTo("VERIFIED");

        JsonNode paid;
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            java.util.concurrent.Callable<JsonNode> submit = () -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return response(mvc.perform(lifecyclePost(endpoint, owner.bearer(), key, completedBody))
                        .andExpect(status().isCreated()).andExpect(jsonPath("$.fees").value(0.05))
                        .andExpect(jsonPath("$.destinationAccountId").doesNotExist()).andReturn());
            };
            var first = executor.submit(submit);
            var second = executor.submit(submit);
            start.countDown();
            paid = first.get(10, TimeUnit.SECONDS);
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(paid);
        }
        assertThat(paymentProofState(jdbc, challenge)).isEqualTo("CONSUMED");
        String reference = paid.path("transactionReference").asString();
        jdbc.sql("UPDATE bank_configuration SET transfer_otp_threshold = 100, account_ifsc_fee = .10").update();
        var replay = response(mvc.perform(lifecyclePost(endpoint, owner.bearer(), key, body))
                .andExpect(status().isCreated()).andReturn());
        assertThat(replay).isEqualTo(paid);
        mvc.perform(lifecyclePost(endpoint, owner.bearer(), key, json.writeValueAsString(modified)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        var after = reconciliation.state(branch);
        assertThat(after.central()).isEqualByComparingTo(initial.central());
        assertThat(after.branchFunds()).isEqualByComparingTo(initial.branchFunds());
        assertThat(after.deposits()).isEqualByComparingTo(initial.deposits().subtract(new BigDecimal(".05")));

        String history = "/api/v1/transactions";
        var ownerHistory = response(mvc.perform(get(history).param("transferMethod", "OWN_ACCOUNT")
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk()).andReturn());
        assertThat(ownerHistory.path("totalElements").asInt()).isEqualTo(1);
        var ownEntry = ownerHistory.path("items").get(0);
        assertThat(ownEntry.path("transactionReference").asString()).isEqualTo(ownRef);
        assertThat(ownEntry.path("accountEffects").size()).isEqualTo(2);
        for (var effect : ownEntry.path("accountEffects")) {
            assertThat(effect.propertyNames()).containsExactlyInAnyOrder("accountId", "direction", "amount");
        }
        mvc.perform(get(ACCOUNTS + "/" + current + "/transactions").param("direction", "INCOMING")
                        .param("transferMethod", "OWN_ACCOUNT").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].accountEffects.length()").value(1))
                .andExpect(jsonPath("$.items[0].accountEffects[0].direction").value("CREDIT"));
        mvc.perform(get(history + "/" + ownRef).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TRANSACTION_NOT_FOUND"));
        mvc.perform(get(history + "/" + reference).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accountEffects.length()").value(1))
                .andExpect(jsonPath("$.accountEffects[0].direction").value("CREDIT"))
                .andExpect(jsonPath("$.accountEffects[0].previousBalance").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.accountEffects[0].resultingBalance").doesNotHaveJsonPath());
        for (var rejected : List.of(get(history).param("direction", "CREDIT"),
                get(history).param("direction", "DEBIT"), get(history).param("cardId", current.toString()),
                get(history).param("transferMethod", "CREDIT_CARD_PURCHASE"),
                get(history).param("status", "SUCCESS", "FAILED"),
                get(ACCOUNTS + "/" + current + "/transactions").param("accountId", current.toString()),
                get(history + "/" + reference).param("page", "0"))) {
            mvc.perform(rejected.header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        var firstFunding = response(mvc.perform(get(history).param("transactionType", "ACCOUNT_INITIAL_FUNDING")
                        .param("pageSize", "1").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.totalPages").value(2)).andExpect(jsonPath("$.items.length()").value(1)).andReturn());
        var secondFunding = response(mvc.perform(get(history).param("transactionType", "ACCOUNT_INITIAL_FUNDING")
                        .param("pageSize", "1").param("page", "1").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.items.length()").value(1)).andReturn());
        assertThat(firstFunding.path("items").get(0).path("transactionReference"))
                .isNotEqualTo(secondFunding.path("items").get(0).path("transactionReference"));
        mvc.perform(lifecyclePost("/api/v1/transfers/verify-recipient", owner.bearer(), UUID.randomUUID(),
                        "{\"transferMethod\":\"LOAN_EMI_DUE\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        var historyOnly = new java.util.LinkedHashMap<>(base);
        historyOnly.put("transferMethod", "DEBIT_CARD");
        mvc.perform(lifecyclePost(endpoint, owner.bearer(), UUID.randomUUID(), json.writeValueAsString(historyOnly)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        var failedBody = new java.util.LinkedHashMap<>(base);
        failedBody.put("amount", new BigDecimal("50.00"));
        UUID failedKey = UUID.randomUUID();
        var failed = response(mvc.perform(lifecyclePost(endpoint, owner.bearer(), failedKey, json.writeValueAsString(failedBody)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.failureReason").value("INSUFFICIENT_FUNDS")).andReturn());
        String failedRef = failed.path("transactionReference").asString();
        mvc.perform(get(history + "/" + failedRef).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accountEffects.length()").value(0));
        mvc.perform(get(history + "/" + failedRef).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isNotFound());
        String transferDate = Instant.parse(paid.path("transactionAt").asString())
                .atZone(java.time.ZoneId.of("Asia/Kolkata")).toLocalDate().toString();
        mvc.perform(get(history).param("from", transferDate).param("to", transferDate)
                        .param("status", "FAILED").param("transferMethod", "ACCOUNT_IFSC")
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].transactionReference").value(failedRef));
        assertThat(reconciliation.state(branch)).isEqualTo(after);
        reconciliation.verify();
    }

    private Session exerciseSavedRecipients(Session owner, Session other, String admin, UUID source, UUID branch,
                                            UUID otherBranch, JdbcClient jdbc) throws Exception {
        mvc.perform(lifecyclePost(LEDGER + "/injections", admin, UUID.randomUUID(),
                        "{\"amount\":20,\"reason\":\"Cross-branch verification fixture\"}"))
                .andExpect(status().isCreated());
        var third = registerAndSignIn("branch-recipient", "9500000134");
        var remoteAccount = response(mvc.perform(openAccount(third.bearer(), UUID.randomUUID(), "SAVINGS", otherBranch))
                .andExpect(status().isCreated()).andReturn());
        String number = remoteAccount.path("accountNumber").asString();
        String ifsc = remoteAccount.path("branch").path("ifsc").asString();
        jdbc.sql("UPDATE bank_configuration SET max_beneficiaries = 2, account_ifsc_fee = 0 WHERE id = 1").update();
        var reconciliation = new OpeningReconciliation(jdbc);
        var initial = reconciliation.state(branch);
        var remoteInitial = reconciliation.state(otherBranch);
        String transfers = "/api/v1/transfers/account-ifsc";
        String manual = json.writeValueAsString(Map.of("sourceAccountId", source, "destinationAccountNumber", number,
                "destinationIfsc", ifsc, "amount", new BigDecimal(".30")));
        var cross = response(mvc.perform(lifecyclePost(transfers, owner.bearer(), UUID.randomUUID(), manual))
                .andExpect(status().isCreated()).andReturn());
        var afterCross = reconciliation.state(branch);
        assertThat(afterCross.deposits()).isEqualByComparingTo(initial.deposits().subtract(new BigDecimal(".30")));
        assertThat(reconciliation.state(otherBranch).deposits()).isEqualByComparingTo(remoteInitial.deposits().add(new BigDecimal(".30")));
        assertThat(afterCross.central()).isEqualByComparingTo(initial.central());
        assertThat(afterCross.branchFunds()).isEqualByComparingTo(initial.branchFunds());
        assertThat(reconciliation.state(otherBranch).branchFunds()).isEqualByComparingTo(remoteInitial.branchFunds());
        reconciliation.verify();

        String route = "/api/v1/beneficiaries";
        String mail = latestMail();
        var verified = response(mvc.perform(jsonPost(route + "/verify-recipient",
                        json.writeValueAsString(Map.of("accountNumber", number, "ifsc", ifsc)))
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk()).andReturn());
        assertThat(verified.path("status").asString()).isEqualTo("VERIFIED");
        String verification = verified.path("verificationId").asString();
        String challenge = verified.path("challengeId").asString();
        String registration = json.writeValueAsString(Map.of("verificationId", verification, "verificationChallengeId", challenge));
        mvc.perform(jsonPost(route, registration).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("BENEFICIARY_OTP_REQUIRED"));
        String code = latestCode(6, owner.email(), mail);
        String verify = route + "/challenges/" + challenge + "/verify";
        mvc.perform(jsonPost(verify, codeBody(code)).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isForbidden());
        mvc.perform(jsonPost("/api/v1/transfers/challenges/" + challenge + "/verify", codeBody(code))
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isForbidden());
        mvc.perform(jsonPost(verify, codeBody(code)).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"));
        var saved = response(mvc.perform(jsonPost(route, registration).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("COOLING")).andReturn());
        String id = saved.path("beneficiaryId").asString();
        String item = route + "/" + id;
        assertThat(jdbc.sql("SELECT usable_at - created_at = interval '30 minutes' FROM beneficiary WHERE id = :id")
                .param("id", UUID.fromString(id)).query(Boolean.class).single()).isTrue();
        mvc.perform(jsonPost(route, registration).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isForbidden());
        mvc.perform(get(item).header(HttpHeaders.AUTHORIZATION, other.bearer())).andExpect(status().isNotFound());
        mvc.perform(delete(item).header(HttpHeaders.AUTHORIZATION, other.bearer())).andExpect(status().isNotFound());
        mvc.perform(get(route).param("pageSize", "1").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].status").value("COOLING"));
        assertThat(reconciliation.state(branch)).isEqualTo(afterCross);

        String nickname = "{\"nickname\":\"Cross-branch recipient\"}";
        mvc.perform(patch(item).contentType(MediaType.APPLICATION_JSON).content(nickname)
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BENEFICIARY_COOLING"));
        String savedPayment = json.writeValueAsString(Map.of("sourceAccountId", source, "beneficiaryId", id,
                "amount", new BigDecimal(".30")));
        UUID replayKey = UUID.randomUUID();
        mvc.perform(lifecyclePost(transfers, owner.bearer(), replayKey, savedPayment))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BENEFICIARY_COOLING"));
        mvc.perform(lifecyclePost(transfers, owner.bearer(), UUID.randomUUID(), manual))
                .andExpect(status().isCreated());
        jdbc.sql("""
                UPDATE beneficiary SET usable_at = usable_at - interval '31 minutes',
                    created_at = created_at - interval '31 minutes' WHERE id = :id
                """).param("id", UUID.fromString(id)).update();
        mvc.perform(patch(item).contentType(MediaType.APPLICATION_JSON).content(nickname)
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("USABLE"))
                .andExpect(jsonPath("$.nickname").value("Cross-branch recipient"));

        String duplicateMail = latestMail();
        var duplicate = response(mvc.perform(jsonPost(route + "/verify-recipient",
                        json.writeValueAsString(Map.of("accountNumber", number, "ifsc", ifsc)))
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk()).andReturn());
        String duplicateProof = duplicate.path("challengeId").asString();
        mvc.perform(jsonPost(route + "/challenges/" + duplicateProof + "/verify",
                        codeBody(latestCode(6, owner.email(), duplicateMail))).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk());
        mvc.perform(jsonPost(route, json.writeValueAsString(Map.of("verificationId", duplicateProof,
                        "verificationChallengeId", duplicateProof))).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BENEFICIARY_ALREADY_EXISTS"));

        jdbc.sql("UPDATE bank_configuration SET max_beneficiaries = 1 WHERE id = 1").update();
        var newTarget = response(mvc.perform(get(ACCOUNTS).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isOk()).andReturn()).path("items").valueStream()
                .filter(account -> "SAVINGS".equals(account.path("accountType").asString())).findFirst().orElseThrow();
        String newMail = latestMail();
        var another = response(mvc.perform(jsonPost(route + "/verify-recipient", json.writeValueAsString(Map.of(
                        "accountNumber", newTarget.path("accountNumber").asString(),
                        "ifsc", newTarget.path("branch").path("ifsc").asString())))
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk()).andReturn());
        String newProof = another.path("challengeId").asString();
        mvc.perform(jsonPost(route + "/challenges/" + newProof + "/verify", codeBody(latestCode(6, owner.email(), newMail)))
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk());
        mvc.perform(jsonPost(route, json.writeValueAsString(Map.of("verificationId", newProof, "verificationChallengeId", newProof)))
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BENEFICIARY_LIMIT_EXCEEDED"));

        var posted = response(mvc.perform(lifecyclePost(transfers, owner.bearer(), replayKey, savedPayment))
                .andExpect(status().isCreated()).andReturn());
        mvc.perform(delete(item).header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isNoContent());
        mvc.perform(get(item).header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isNotFound());
        var replay = response(mvc.perform(lifecyclePost(transfers, owner.bearer(), replayKey, savedPayment))
                .andExpect(status().isCreated()).andReturn());
        assertThat(replay).isEqualTo(posted);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var outcomes = List.of(duplicateProof, newProof).stream().map(proof -> executor.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return mvc.perform(jsonPost(route, json.writeValueAsString(Map.of(
                                "verificationId", proof, "verificationChallengeId", proof)))
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer())).andReturn().getResponse().getStatus();
            })).toList();
            start.countDown();
            assertThat(List.of(outcomes.get(0).get(10, TimeUnit.SECONDS), outcomes.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 409);
        }
        mvc.perform(get(route).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        mvc.perform(get("/api/v1/transactions/" + cross.path("transactionReference").asString())
                        .header(HttpHeaders.AUTHORIZATION, third.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.accountEffects[0].direction").value("CREDIT"));
        assertThat(reconciliation.state(branch).central()).isEqualByComparingTo(initial.central());
        reconciliation.verify();
        var savedList = response(mvc.perform(get(route).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andReturn());
        var retained = savedList.path("items").get(0);
        UUID retainedId = UUID.fromString(retained.path("beneficiaryId").asString());
        UUID retainedAccount = jdbc.sql("SELECT recipient_account_id FROM beneficiary WHERE id = :id")
                .param("id", retainedId).query(UUID.class).single();
        UUID retainedOwner = jdbc.sql("SELECT customer_id FROM account WHERE id = :id")
                .param("id", retainedAccount).query(UUID.class).single();
        UUID retainedBranch = jdbc.sql("SELECT branch_id FROM account WHERE id = :id")
                .param("id", retainedAccount).query(UUID.class).single();
        UUID newBranch = retainedBranch.equals(branch) ? otherBranch : branch;
        var recipient = retained.path("recipient");
        String retainedNumber = recipient.path("accountNumber").asString();
        String oldIfsc = recipient.path("ifsc").asString();
        String retainedBody = json.writeValueAsString(Map.of("accountNumber", retainedNumber, "ifsc", oldIfsc));
        String beforeMoveMail = latestMail();
        var pending = response(mvc.perform(jsonPost(route + "/verify-recipient", retainedBody)
                        .header(HttpHeaders.AUTHORIZATION, other.bearer())).andExpect(status().isOk()).andReturn());
        String pendingId = pending.path("challengeId").asString();
        String pendingCode = latestCode(6, other.email(), beforeMoveMail);

        var tx = new TransactionTemplate(transactions);
        var moved = tx.execute(status -> relocation.relocate(null, retainedOwner, retainedAccount, retainedBranch, newBranch));
        assertThat(moved).isInstanceOf(RelocateAccount.Relocated.class);
        mvc.perform(jsonPost(route + "/verify-recipient", retainedBody).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isNotFound());
        String newIfsc = jdbc.sql("SELECT ifsc FROM branch WHERE id = :id").param("id", newBranch).query(String.class).single();
        mvc.perform(get(route + "/" + retainedId).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.recipient.ifsc").value(newIfsc))
                .andExpect(jsonPath("$.recipient.accountNumber").value(retainedNumber));
        var returned = tx.execute(status -> relocation.relocate(null, retainedOwner, retainedAccount, newBranch, retainedBranch));
        assertThat(returned).isInstanceOf(RelocateAccount.Relocated.class);
        mvc.perform(jsonPost(route + "/challenges/" + pendingId + "/verify", codeBody(pendingCode))
                        .header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BENEFICIARY_VERIFICATION_EXPIRED"));
        return third;
    }

    private String paymentProofState(JdbcClient jdbc, String challenge) {
        return jdbc.sql("SELECT status FROM otp_challenge WHERE challenge_reference = :id")
                .param("id", UUID.fromString(challenge)).query(String.class).single();
    }

    private void exerciseSuspension(Session owner, Session other, String manager, String admin, UUID branch,
                                    UUID otherBranch, UUID savings, UUID current, JdbcClient jdbc,
                                    AccountExpiry expiry, AccountAccess accountAccess) throws Exception {
        String path = ACCOUNTS + "/" + savings;
        String managerPath = "/api/v1/manager/branches/" + branch + "/accounts/" + savings;
        String wrongBranch = "/api/v1/manager/branches/" + otherBranch + "/accounts/" + savings;
        String reason = """
                {"duration":{"value":1,"unit":"HOURS"},"reason":"Administrative review"}
                """;
        var reconciliation = new OpeningReconciliation(jdbc);
        var before = reconciliation.state(branch);
        var journals = jdbc.sql("SELECT count(*) FROM ledger_entry").query(Long.class).single();
        UUID key = UUID.randomUUID();
        mvc.perform(lifecyclePost(path + "/suspend", owner.bearer(), key, "{\"durationHours\":0}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SUSPENSION_DURATION_INVALID"));
        mvc.perform(lifecyclePost(path + "/suspend", owner.bearer(), key, "{\"durationHours\":2161}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SUSPENSION_DURATION_INVALID"));
        mvc.perform(lifecyclePost(path + "/suspend", owner.bearer(), key, "{\"durationHours\":2160}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("STRONG_AUTHENTICATION_REQUIRED"));
        mvc.perform(lifecyclePost(path + "/suspend", other.bearer(), key, "{\"durationHours\":2160}"))
                .andExpect(status().isNotFound());
        mvc.perform(lifecyclePost(managerPath + "/suspension", admin, key, reason)).andExpect(status().isForbidden());
        mvc.perform(lifecyclePost(wrongBranch + "/suspension", manager, key, reason)).andExpect(status().isForbidden());
        mvc.perform(lifecyclePost(managerPath + "/suspension", manager, key,
                        "{\"duration\":{\"value\":1,\"unit\":\"HOURS\"},\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest());

        String proof = lifecycleProof(owner, path, key, "{\"operation\":\"SUSPEND\",\"durationHours\":2160}");
        String verifiedSuspension = lifecycleSubmission(proof, 2160);
        mvc.perform(lifecyclePost(ACCOUNTS + "/" + current + "/suspend", owner.bearer(), key, verifiedSuspension))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("STRONG_AUTHENTICATION_REQUIRED"));
        mvc.perform(lifecyclePost(path + "/suspend", owner.bearer(), UUID.randomUUID(), verifiedSuspension))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("STRONG_AUTHENTICATION_REQUIRED"));
        mvc.perform(lifecyclePost(path + "/suspend", owner.bearer(), key, lifecycleSubmission(proof, 2159)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("STRONG_AUTHENTICATION_REQUIRED"));
        mvc.perform(lifecyclePost(path + "/reactivate", owner.bearer(), key, lifecycleSubmission(proof, null)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("STRONG_AUTHENTICATION_REQUIRED"));

        jdbc.sql("""
                CREATE FUNCTION fixture_reject_suspension_audit() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.action = 'ACCOUNT_SUSPENDED' THEN
                        RAISE EXCEPTION 'test rejection of suspension audit';
                    END IF;
                    RETURN NEW;
                END;
                $$
                """).update();
        jdbc.sql("""
                CREATE TRIGGER fixture_reject_suspension_audit BEFORE INSERT ON audit_log
                FOR EACH ROW EXECUTE FUNCTION fixture_reject_suspension_audit()
                """).update();
        try {
            mvc.perform(lifecyclePost(path + "/suspend", owner.bearer(), key, verifiedSuspension))
                    .andExpect(status().is5xxServerError());
        } finally {
            jdbc.sql("DROP TRIGGER fixture_reject_suspension_audit ON audit_log").update();
            jdbc.sql("DROP FUNCTION fixture_reject_suspension_audit()").update();
        }
        assertThat(accountState(jdbc, savings)).isEqualTo("ACTIVE");
        assertThat(jdbc.sql("SELECT status FROM otp_challenge WHERE challenge_reference = :reference")
                .param("reference", UUID.fromString(proof)).query(String.class).single()).isEqualTo("VERIFIED");

        var suspended = response(mvc.perform(lifecyclePost(path + "/suspend", owner.bearer(), key, verifiedSuspension))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUSPENDED")).andReturn());
        assertThat(response(mvc.perform(lifecyclePost(path + "/suspend", owner.bearer(), key, verifiedSuspension))
                .andExpect(status().isOk()).andReturn())).isEqualTo(suspended);
        assertThat(auditCount(jdbc, savings, "ACCOUNT_SUSPENDED")).isOne();
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUSPENDED")).andExpect(jsonPath("$.balance").value(6.25));
        var identity = (AuthenticatedIdentity) jwtAuthentication(owner.bearer()).getPrincipal();
        var transaction = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> transaction.execute(tx -> accountAccess.lockForFinancialActivity(identity, savings)))
                .isInstanceOfSatisfying(ApexBankException.class, ex -> assertThat(ex.getErrorCode()).isEqualTo("ACCOUNT_NOT_ACTIVE"));

        remapDefaultUpi(owner, current);
        assertDefaultUpi(jdbc, owner, current);
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.isPrimaryForDefaultPhoneUpi").value(false));
        mvc.perform(get(ACCOUNTS + "/" + current).header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.isPrimaryForDefaultPhoneUpi").value(true));

        UUID reactivateKey = UUID.randomUUID();
        String reactivation = lifecycleProof(owner, path, reactivateKey, "{\"operation\":\"REACTIVATE\"}");
        mvc.perform(lifecyclePost(path + "/reactivate", owner.bearer(), reactivateKey, lifecycleSubmission(reactivation, null)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));

        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            java.util.concurrent.Callable<Integer> suspend = () -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return mvc.perform(lifecyclePost(managerPath + "/suspension", manager, UUID.randomUUID(), reason))
                        .andReturn().getResponse().getStatus();
            };
            var first = executor.submit(suspend);
            var second = executor.submit(suspend);
            start.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(auditCount(jdbc, savings, "ACCOUNT_SUSPENDED")).isEqualTo(2);
        assertThat(jdbc.sql("""
                SELECT reason FROM audit_log WHERE entity_id = :id AND action = 'ACCOUNT_SUSPENDED' AND actor_role = 'MANAGER'
                """).param("id", savings.toString()).query(String.class).single()).isEqualTo("Administrative review");

        UUID staleProofKey = UUID.randomUUID();
        String otherAccountPath = ACCOUNTS + "/" + current;
        String staleProof = lifecycleProof(owner, otherAccountPath, staleProofKey,
                "{\"operation\":\"SUSPEND\",\"durationHours\":1}");
        String managedCurrent = "/api/v1/manager/branches/" + branch + "/accounts/" + current;
        mvc.perform(lifecyclePost(managedCurrent + "/suspension", manager, UUID.randomUUID(), reason))
                .andExpect(status().isOk());
        mvc.perform(lifecyclePost(managedCurrent + "/reactivation", manager, UUID.randomUUID(), "{}"))
                .andExpect(status().isOk());
        mvc.perform(lifecyclePost(otherAccountPath + "/suspend", owner.bearer(), staleProofKey,
                        lifecycleSubmission(staleProof, 1)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("STRONG_AUTHENTICATION_REQUIRED"));

        var stale = deadlines(jdbc, savings);
        mvc.perform(lifecyclePost(managerPath + "/reactivation", manager, UUID.randomUUID(), "{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
        mvc.perform(lifecyclePost(managerPath + "/suspension", manager, UUID.randomUUID(), reason))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUSPENDED"));
        var fresh = deadlines(jdbc, savings);
        expiry.expire(savings, Account.Status.SUSPENDED, fresh.deadline(), fresh.generation());
        assertThat(accountState(jdbc, savings)).isEqualTo("SUSPENDED");
        jdbc.sql("UPDATE account SET suspended_until = created_at + interval '1 microsecond' WHERE id = :account")
                .param("account", savings).update();
        expiry.expire(savings, Account.Status.SUSPENDED, stale.deadline(), stale.generation());
        assertThat(accountState(jdbc, savings)).isEqualTo("SUSPENDED");
        var due = deadlines(jdbc, savings);
        expiry.expire(savings, Account.Status.SUSPENDED, due.deadline(), due.generation());
        expiry.expire(savings, Account.Status.SUSPENDED, due.deadline(), due.generation());
        assertThat(auditCount(jdbc, savings, "ACCOUNT_SUSPENSION_EXPIRED")).isOne();
        assertThat(accountState(jdbc, savings)).isEqualTo("ACTIVE");

        mvc.perform(lifecyclePost(managerPath + "/suspension", manager, UUID.randomUUID(), reason))
                .andExpect(status().isOk());
        jdbc.sql("UPDATE account SET suspended_until = created_at + interval '1 microsecond' WHERE id = :account")
                .param("account", savings).update();
        assertThat(transaction.execute(tx -> accountAccess.lockForFinancialActivity(identity, savings)).accountId())
                .isEqualTo(savings);
        assertThat(accountState(jdbc, savings)).isEqualTo("ACTIVE");

        assertThat(reconciliation.state(branch)).isEqualTo(before);
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entry").query(Long.class).single()).isEqualTo(journals);
        assertDefaultUpi(jdbc, owner, current);
        reconciliation.verify();

    }

    private void exerciseClosure(Session other, String manager, UUID branch, JdbcClient jdbc, AccountExpiry expiry) throws Exception {
        jdbc.sql("UPDATE bank_configuration SET account_closure_request_validity_hours = 72").update();
        UUID cooling = jdbc.sql("""
                INSERT INTO account (id, customer_id, branch_id, account_type, status, balance, created_at, updated_at)
                SELECT :id, c.id, :branch, 'CURRENT', 'ACTIVE', 0,
                       clock_timestamp() - interval '2 days', clock_timestamp()
                FROM customer c WHERE c.user_account_id = :user
                RETURNING id
                """).param("id", UUID.randomUUID()).param("branch", branch).param("user", other.userId())
                .query(UUID.class).single();
        remapDefaultUpi(other, cooling);
        UUID upiKey = UUID.randomUUID();
        String closureUpi = response(mvc.perform(createCustomUpi(other, cooling, upiKey, "closure-release"))
                .andExpect(status().isCreated()).andReturn()).path("upiId").asString();
        var reconciliation = new OpeningReconciliation(jdbc);
        var before = reconciliation.state(branch);
        var original = mvc.perform(get(ACCOUNTS + "/" + cooling).header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.isPrimaryForDefaultPhoneUpi").value(true)).andReturn();
        String number = response(original).path("accountNumber").asString();

        requestAndApproveClosure(other, manager, branch, cooling);
        assertThat(accountState(jdbc, cooling)).isEqualTo("CLOSURE_COOLING");
        mvc.perform(createCustomUpi(other, cooling, UUID.randomUUID(), "cooling-account"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ACCOUNT_NOT_ACTIVE"));
        mvc.perform(post("/api/v1/upis/" + closureUpi + "/set-primary").header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ACCOUNT_NOT_ACTIVE"));
        assertThat(jdbc.sql("""
                SELECT closure_cooling_ends_at - updated_at = interval '90 days' FROM account WHERE id = :id
                """).param("id", cooling).query(Boolean.class).single()).isTrue();

        String managerCooling = "/api/v1/manager/branches/" + branch + "/accounts/" + cooling + "/reactivation";
        mvc.perform(lifecyclePost(managerCooling, manager, UUID.randomUUID(), "{}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ACCOUNT_NOT_REACTIVATABLE"));
        String coolingPath = ACCOUNTS + "/" + cooling;
        mvc.perform(get(coolingPath).header(HttpHeaders.AUTHORIZATION, other.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSURE_COOLING"))
                .andExpect(jsonPath("$.closureCoolingEndsAt").isNotEmpty());
        UUID coolingKey = UUID.randomUUID();
        String cancellation = lifecycleProof(other, coolingPath, coolingKey, "{\"operation\":\"REACTIVATE\"}");
        mvc.perform(lifecyclePost(coolingPath + "/reactivate", other.bearer(), coolingKey, lifecycleSubmission(cancellation, null)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
        assertDefaultUpi(jdbc, other, cooling);
        mvc.perform(post("/api/v1/upis/" + closureUpi + "/set-primary").header(HttpHeaders.AUTHORIZATION, other.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.isPrimary").value(true));
        requestAndApproveClosure(other, manager, branch, cooling);
        jdbc.sql("UPDATE account SET closure_cooling_ends_at = created_at + interval '1 day' WHERE id = :account")
                .param("account", cooling).update();
        expiry.expireBatch();
        expiry.expireBatch();
        assertThat(accountState(jdbc, cooling)).isEqualTo("CLOSED");
        assertThat(auditCount(jdbc, cooling, "ACCOUNT_CLOSURE_COMPLETED")).isOne();
        assertThat(jdbc.sql("SELECT count(*) FROM upi WHERE id = :id")
                .param("id", UUID.fromString(closureUpi)).query(Long.class).single()).isZero();
        mvc.perform(createCustomUpi(other, cooling, UUID.randomUUID(), "closed-account"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ACCOUNT_NOT_ACTIVE"));
        mvc.perform(createCustomUpi(other, cooling, upiKey, "closure-release"))
                .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("UPI_REMOVED"));
        mvc.perform(lifecyclePost(ACCOUNTS + "/" + cooling + "/reactivate", other.bearer(), UUID.randomUUID(), "{}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ACCOUNT_CLOSED"));
        mvc.perform(get(coolingPath).header(HttpHeaders.AUTHORIZATION, other.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED")).andExpect(jsonPath("$.accountNumber").value(number))
                .andExpect(jsonPath("$.balance").value(0)).andExpect(jsonPath("$.isPrimaryForDefaultPhoneUpi").value(false));

        var after = reconciliation.state(branch);
        assertThat(after).usingRecursiveComparison().ignoringFields("activePhoneUpis").isEqualTo(before);
        assertThat(after.activePhoneUpis()).isEqualTo(before.activePhoneUpis() - 1);
        reconciliation.verify();

        jdbc.sql("UPDATE bank_configuration SET initial_current_account_funding = 1.25 WHERE id = 1").update();
        var replacement = response(mvc.perform(openAccount(other.bearer(), UUID.randomUUID(), "CURRENT", branch))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.balance").value(1.25))
                .andExpect(jsonPath("$.isPrimaryForDefaultPhoneUpi").value(false)).andReturn());
        UUID replacementId = UUID.fromString(replacement.path("accountId").asString());
        assertThat(replacementId).isNotEqualTo(cooling);
        assertThat(replacement.path("accountNumber").asString()).isNotEqualTo(number);
        assertThat(reconciliation.state(branch).activePhoneUpis()).isEqualTo(after.activePhoneUpis());
        remapDefaultUpi(other, replacementId);
        assertDefaultUpi(jdbc, other, replacementId);
        var reopened = reconciliation.state(branch);
        assertThat(reopened.branchFunds()).isEqualByComparingTo(after.branchFunds());
        assertThat(reopened.capital()).isEqualByComparingTo(after.capital());
        assertThat(reopened.central()).isEqualByComparingTo(after.central().subtract(new BigDecimal("1.25")));
        assertThat(reopened.deposits()).isEqualByComparingTo(after.deposits().add(new BigDecimal("1.25")));
        reconciliation.verify();
    }

    private void remapDefaultUpi(Session owner, UUID account) throws Exception {
        mvc.perform(patch("/api/v1/customers/me/default-upi").contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer())
                        .content(json.writeValueAsString(Map.of("accountId", account))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accountId").value(account.toString()));
    }

    private void requestAndApproveClosure(Session owner, String manager, UUID branch, UUID account) throws Exception {
        String request = response(mvc.perform(lifecyclePost("/api/v1/account-closure-requests", owner.bearer(), UUID.randomUUID(),
                        json.writeValueAsString(Map.of("accountId", account))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING")).andReturn())
                .path("requestId").asString();
        String path = "/api/v1/manager/branches/" + branch + "/account-closure-requests/" + request + "/decision";
        mvc.perform(lifecyclePost(path, manager, UUID.randomUUID(), "{\"decision\":\"APPROVE\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
    }

    private String lifecycleProof(Session owner, String accountPath, UUID key, String operation) throws Exception {
        String email = owner.email();
        String previousMail = latestMail();
        String path = accountPath + "/lifecycle-verification";
        String proof = response(mvc.perform(lifecyclePost(path, owner.bearer(), key, operation))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED")).andReturn())
                .path("challengeId").stringValue();
        String code = latestCode(6, email, previousMail);
        mvc.perform(lifecyclePost(path + "/" + proof + "/verify", owner.bearer(), key, codeBody(code)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"));
        return proof;
    }

    private MockHttpServletRequestBuilder lifecyclePost(String route, String bearer, UUID key, String body) {
        return jsonPost(route, body).header(HttpHeaders.AUTHORIZATION, bearer).header("Idempotency-Key", key.toString());
    }

    private String lifecycleSubmission(String proof, Integer hours) {
        return json.writeValueAsString(hours == null ? Map.of("verificationChallengeId", proof)
                : Map.of("verificationChallengeId", proof, "durationHours", hours));
    }

    private String accountState(JdbcClient jdbc, UUID account) {
        return jdbc.sql("SELECT status FROM account WHERE id = :account")
                .param("account", account).query(String.class).single();
    }

    private long auditCount(JdbcClient jdbc, UUID account, String action) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :id AND action = :action")
                .param("id", account.toString()).param("action", action).query(Long.class).single();
    }

    private Deadlines deadlines(JdbcClient jdbc, UUID account) {
        return jdbc.sql("SELECT suspended_until, updated_at FROM account WHERE id = :id")
                .param("id", account).query((rs, row) -> new Deadlines(
                        rs.getObject("suspended_until", OffsetDateTime.class).toInstant(),
                        rs.getObject("updated_at", OffsetDateTime.class).toInstant())).single();
    }

    private record Deadlines(Instant deadline, Instant generation) {}

    private Session registerAndSignIn(String login, String phone) throws Exception {
        String email = login + "@example.com";
        String password = "Synthetic customer " + UUID.randomUUID();
        String request = json.writeValueAsString(Map.of("loginId", login, "password", password,
                "fullName", "Opening Workflow Customer", "dateOfBirth", "2000-01-15", "email", email, "phoneNumber", phone,
                "address", Map.of("line1", "12 Test Street", "city", "Bengaluru", "state", "Karnataka",
                        "postalCode", "560001", "country", "IN")));
        var registration = response(mvc.perform(jsonPost(AUTH + "/register", request))
                .andExpect(status().isAccepted()).andReturn());
        String id = registration.path("challengeId").stringValue();
        mvc.perform(jsonPost(CHALLENGES + id + "/verify", codeBody(latestCode(6, email))))
                .andExpect(status().isOk());
        mvc.perform(jsonPost(AUTH + "/verify-registration", json.writeValueAsString(Map.of("verificationChallengeId", id)))
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isCreated());
        String lastMail = latestMail();
        var pending = response(mvc.perform(jsonPost(LOGIN, json.writeValueAsString(Map.of("loginId", login, "password", password))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED")).andReturn());
        String loginChallenge = pending.path("challengeId").stringValue();
        var session = mvc.perform(jsonPost(COMPLETE, challengeBody(loginChallenge, latestCode(6, email, lastMail))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value("CUSTOMER")).andReturn();
        return new Session(bearer(session), UUID.fromString(response(session).path("user").path("userId").stringValue()), email);
    }

    private MockHttpServletRequestBuilder openAccount(String bearer, UUID key, String type, UUID branchId) {
        return jsonPost(ACCOUNTS, json.writeValueAsString(Map.of("accountType", type, "branchId", branchId.toString())))
                .header(HttpHeaders.AUTHORIZATION, bearer).header("Idempotency-Key", key.toString());
    }

    private void assertDefaultUpi(JdbcClient jdbc, Session owner, UUID account) {
        assertThat(jdbc.sql("""
                SELECT u.account_id FROM upi u JOIN customer c ON c.id = u.customer_id
                WHERE c.user_account_id = :owner AND u.type = 'DEFAULT_PHONE' AND u.status = 'ACTIVE'
                """).param("owner", owner.userId()).query(UUID.class).single()).isEqualTo(account);
    }

    private record Session(String bearer, UUID userId, String email) {
        @Override public String toString() { return "Session[REDACTED]"; }
    }

    private BigDecimal position(String adminBearer) throws Exception {
        var result = mvc.perform(get(LEDGER + "/position").header(HttpHeaders.AUTHORIZATION, adminBearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.currency").value("INR")).andReturn();
        return response(result).path("balance").decimalValue();
    }

    private UUID createBranch(String adminBearer, Provisioned manager, String code) throws Exception {
        var result = mvc.perform(jsonPost("/api/v1/admin/branches", """
                {"branchCode":"%s","name":"Mailpit Test Branch","location":{"address":"10 Test Road"},"managerId":"%s"}
                """.formatted(code, manager.employeeId()))
                .header(HttpHeaders.AUTHORIZATION, adminBearer).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.managerId").value(manager.employeeId().toString()))
                .andExpect(jsonPath("$.initialBranchFunds").value(25)).andReturn();
        return UUID.fromString(response(result).path("branchId").asString());
    }

    private Provisioned provision(Staff author, String adminBearer, Staff target, UserRole role, boolean verifyReplay)
            throws Exception {
        String key = UUID.randomUUID().toString();
        String endpoint = role == UserRole.MANAGER ? "/api/v1/admin/managers" : "/api/v1/admin/admins";
        var stepUp = new java.util.HashMap<>(target.fields());
        stepUp.put("operation", "CREATE_" + role.name());
        stepUp.put("currentPassword", author.password());
        var start = mvc.perform(jsonPost(STEP_UP, json.writeValueAsString(stepUp))
                .header(HttpHeaders.AUTHORIZATION, adminBearer).header("Idempotency-Key", key))
                .andExpect(status().isAccepted()).andReturn();
        String reference = response(start).path("challengeId").asString();
        String proofCode = latestCode(8, author.email());
        var creation = new java.util.HashMap<>(target.fields());
        creation.put("verificationChallengeId", reference);
        String request = json.writeValueAsString(creation);
        if (verifyReplay) {
            mvc.perform(provisioningPost(endpoint, request, adminBearer, key))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
            mvc.perform(jsonPost(EMPLOYEE + "/verify-second-factor", challengeBody(reference, proofCode)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"))
                    .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        }
        mvc.perform(jsonPost(STEP_UP + "/" + reference + "/verify", codeBody(proofCode))
                .header(HttpHeaders.AUTHORIZATION, adminBearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        var created = mvc.perform(provisioningPost(endpoint, request, adminBearer, key))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING_CREDENTIALS"))
                .andExpect(jsonPath("$.role").value(role.name())).andExpect(jsonPath("$.secret").doesNotExist()).andReturn();
        String mail = latestMail();
        assertThat(mail.contains(target.email()) && mail.contains("Login ID: " + target.loginId())).isTrue();
        var invitation = Pattern.compile("Invitation reference: ([a-f0-9-]{36})").matcher(mail);
        var setup = Pattern.compile("Setup credential: ([A-Za-z0-9_-]{43})").matcher(mail);
        assertThat(invitation.find() && setup.find()).isTrue();
        if (verifyReplay) {
            var replay = mvc.perform(provisioningPost(endpoint, json.writeValueAsString(target.fields()), adminBearer, key))
                    .andExpect(status().isCreated()).andReturn();
            assertThat(response(replay)).isEqualTo(response(created));
            assertThat(latestMail().equals(mail)).isTrue();
            mvc.perform(jsonPost(EMPLOYEE + "/login", target.credentials(json)))
                    .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"))
                    .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        }
        mvc.perform(jsonPost(EMPLOYEE + "/accept-invitation", json.writeValueAsString(Map.of(
                "invitationReference", invitation.group(1), "invitationSecret", setup.group(1),
                "newPassword", target.password())))).andExpect(status().isNoContent())
                .andExpect(content().string("")).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        var result = response(created);
        return new Provisioned(UUID.fromString(result.path("employeeId").asString()), UUID.fromString(result.path("userId").asString()));
    }

    private static MockHttpServletRequestBuilder provisioningPost(String endpoint, String body, String bearer, String key) {
        return jsonPost(endpoint, body).header(HttpHeaders.AUTHORIZATION, bearer).header("Idempotency-Key", key);
    }

    private String startEmployeeLogin(Staff employee) throws Exception {
        var pending = mvc.perform(jsonPost(EMPLOYEE + "/login", employee.credentials(json)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.accessToken").doesNotExist()).andReturn();
        return response(pending).path("challengeId").asString();
    }

    private MvcResult loginEmployee(Staff employee, UserRole role) throws Exception {
        String challenge = startEmployeeLogin(employee);
        return completeEmployee(challenge, latestCode(8, employee.email()), role);
    }

    private MvcResult completeEmployee(String challenge, String code, UserRole role) throws Exception {
        return mvc.perform(jsonPost(EMPLOYEE + "/verify-second-factor", challengeBody(challenge, code)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value(role.name()))
                .andExpect(jsonPath("$.refreshToken").doesNotExist())
                .andExpect(header().exists(HttpHeaders.SET_COOKIE)).andReturn();
    }

    private String bearer(MvcResult session) {
        return "Bearer " + response(session).path("accessToken").asString();
    }

    private org.springframework.security.authentication.AbstractAuthenticationToken jwtAuthentication(String bearer) {
        return jwtConverter.convert(accessJwtDecoder.decode(bearer.substring("Bearer ".length())));
    }

    private record Provisioned(UUID employeeId, UUID userId) { }

    private record Staff(String loginId, String number, String fullName, String email, String password) {
        Map<String, String> fields() {
            return Map.of("loginId", loginId, "employeeNumber", number, "fullName", fullName, "email", email);
        }

        String credentials(JsonMapper json) {
            return json.writeValueAsString(Map.of("loginId", loginId, "password", password));
        }

        @Override public String toString() { return "Staff[REDACTED]"; }
    }

    private static String refreshCookie(MvcResult result) {
        return result.getResponse().getHeader(HttpHeaders.SET_COOKIE).split(";", 2)[0];
    }

    private static MockHttpServletRequestBuilder employeeSession(String path, String cookie) {
        return post(path).header("X-ApexBank-Session", "1").header(HttpHeaders.COOKIE, cookie);
    }

    private String latestMail() throws Exception {
        URI endpoint = new URI("http", null, MAILPIT.getHost(), MAILPIT.getMappedPort(8025),
                "/api/v1/message/latest/raw", null, null);
        try (var client = HttpClient.newHttpClient()) {
            var result = client.send(HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(result.statusCode()).isEqualTo(200);
            return result.body();
        }
    }

    private String latestCode() throws Exception {
        return latestCode(6, null);
    }

    private String latestCode(int length, String recipient) throws Exception {
        return latestCode(length, recipient, null);
    }

    private String latestCode(int length, String recipient, String previousMail) throws Exception {
        URI endpoint = new URI("http", null, MAILPIT.getHost(), MAILPIT.getMappedPort(8025),
                "/api/v1/message/latest/raw", null, null);
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3)).build();
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            do {
                var result = client.send(request, HttpResponse.BodyHandlers.ofString());
                var code = Pattern.compile("verification code is: ([0-9]{" + length + "})(?![0-9])").matcher(result.body());
                if (result.statusCode() == 200 && !result.body().equals(previousMail)
                        && (recipient == null || result.body().contains(recipient)) && code.find()) {
                    return code.group(1);
                }
                Thread.sleep(50);
            } while (System.nanoTime() < deadline);
        }
        throw new AssertionError("No OTP email in the disposable inbox");
    }

    private JsonNode response(MvcResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private static MockHttpServletRequestBuilder jsonPost(String path, String body) {
        return post(path).contentType(MediaType.APPLICATION_JSON).content(body).with(request -> {
            request.setLocalPort(8080);
            return request;
        });
    }

    private static String codeBody(String code) {
        return "{\"code\":\"" + code + "\"}";
    }

    private static String challengeBody(String challenge, String code) {
        return "{\"challengeId\":\"" + challenge + "\",\"code\":\"" + code + "\"}";
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Infrastructure {
        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> loginHttpRedis() {
            return new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);
        }

        @Bean
        @Primary
        TestClock loginHttpClock() {
            return new TestClock();
        }
    }

    static final class TestClock extends Clock {
        // Exercise sub-microsecond input independently of the host clock resolution.
        private volatile Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS).plusNanos(731);

        Instant otpTime() { return now.truncatedTo(ChronoUnit.MICROS); }
        void advance(Duration duration) { now = now.plus(duration); }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return java.time.ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }
}
