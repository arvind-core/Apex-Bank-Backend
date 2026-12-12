package com.apexbank.modules.auth.api.login;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.bootstrap.FirstAdminProvisioningService;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@SpringBootTest(properties = {
        "apexbank.auth.login.enabled=true",
        "apexbank.auth.login.http-enabled=true",
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.http-enabled=true",
        "apexbank.auth.jwt.enabled=true",
        "apexbank.auth.employee-security.http-enabled=true",
        "apexbank.organization.http-enabled=true",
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
        "apexbank.upi.bank-suffix=upi-test"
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

        clock.advance(Duration.ofSeconds(61));
        mvc.perform(post(CHALLENGES + id + "/resend")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESENT")).andExpect(jsonPath("$.challengeId").value(id));
        String currentCode = latestCode();
        mvc.perform(jsonPost(COMPLETE, challengeBody(id, oldCode)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OTP"));

        MvcResult winner;
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            java.util.concurrent.Callable<MvcResult> complete = () -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return mvc.perform(jsonPost(COMPLETE, challengeBody(id, currentCode))
                        .header(HttpHeaders.ORIGIN, "http://localhost:8080")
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

        mvc.perform(post(AUTH + "/refresh")
                .header("X-ApexBank-Session", "1")
                .header(HttpHeaders.COOKIE, cookie.substring(0, cookie.indexOf(';')))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + access))
                .andExpect(status().isForbidden()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));

        var staleRole = tokens.issueAccessToken(UUID.fromString(userId), UserRole.ADMIN);
        mvc.perform(get(ME).header(HttpHeaders.AUTHORIZATION, "Bearer " + staleRole.tokenValue()))
                .andExpect(status().isUnauthorized());
        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :id")
                .param("id", UUID.fromString(userId)).update();
        mvc.perform(get(ME).header(HttpHeaders.AUTHORIZATION, "Bearer " + access))
                .andExpect(status().isUnauthorized());
        mvc.perform(jsonPost(COMPLETE, challengeBody(id, currentCode)))
                .andExpect(status().isBadRequest()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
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
    void bootstrappedAdminProvisionsManagerThroughMailpitAndAssignsAfterCredentialEstablishment(
            @Autowired FirstAdminProvisioningService bootstrap) throws Exception {
        var adminId = bootstrap.provision("http-first-admin", "local fixture", "Synthetic Administrator",
                "HTTP-FIRST-ADMIN", "admin-http@example.com");
        String employee = AUTH + "/employee";
        var pending = response(mvc.perform(jsonPost(employee + "/login", """
                        {"loginId":"http-first-admin","password":"local fixture"}
                        """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.accessToken").doesNotExist()).andReturn());
        String id = pending.path("challengeId").stringValue();
        String code = latestCode(8);
        mvc.perform(jsonPost(COMPLETE, challengeBody(id, code)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        mvc.perform(post(CHALLENGES + id + "/resend"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));

        var signedIn = mvc.perform(jsonPost(employee + "/verify-second-factor", challengeBody(id, code)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value("ADMIN"))
                .andExpect(jsonPath("$.user.userId").value(adminId.toString()))
                .andExpect(jsonPath("$.refreshToken").doesNotExist()).andReturn();
        String bearer = "Bearer " + response(signedIn).path("accessToken").stringValue();
        mvc.perform(get(ME).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("ADMIN"));
        mvc.perform(get("/api/v1/admin/branches").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk());
        String stepUp = "/api/v1/admin/employee-provisioning/step-up";
        String provisioningKey = UUID.randomUUID().toString();
        var authorization = response(mvc.perform(jsonPost(stepUp, """
                {"operation":"CREATE_MANAGER","currentPassword":"local fixture","loginId":"mailpit-manager",
                 "employeeNumber":"MAILPIT-MANAGER","fullName":"Mailpit Manager","email":"target-manager@example.com"}
                """).header(HttpHeaders.AUTHORIZATION, bearer).header("Idempotency-Key", provisioningKey))
                .andExpect(status().isAccepted()).andReturn());
        mvc.perform(jsonPost(stepUp + "/" + authorization.path("challengeId").stringValue() + "/verify", codeBody(latestCode(8)))
                        .header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        var created = response(mvc.perform(jsonPost("/api/v1/admin/managers", """
                {"loginId":"mailpit-manager","employeeNumber":"MAILPIT-MANAGER","fullName":"Mailpit Manager",
                 "email":"target-manager@example.com","verificationChallengeId":"%s"}
                """.formatted(authorization.path("challengeId").stringValue()))
                        .header(HttpHeaders.AUTHORIZATION, bearer).header("Idempotency-Key", provisioningKey))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING_CREDENTIALS"))
                .andExpect(jsonPath("$.secret").doesNotExist()).andReturn());
        String mail = latestMail();
        assertThat(mail).contains("target-manager@example.com", "Login ID: mailpit-manager");
        var reference = Pattern.compile("Invitation reference: ([a-f0-9-]{36})").matcher(mail);
        var setup = Pattern.compile("Setup credential: ([A-Za-z0-9_-]{43})").matcher(mail);
        assertThat(reference.find() && setup.find()).isTrue();
        String employeePassword = "Mailpit Synthetic Manager Credential";
        mvc.perform(jsonPost(employee + "/accept-invitation", """
                {"invitationReference":"%s","invitationSecret":"%s","newPassword":"%s"}
                """.formatted(reference.group(1), setup.group(1), employeePassword)))
                .andExpect(status().isNoContent()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        mvc.perform(jsonPost("/api/v1/admin/ledger/central/injections", """
                {"amount":50,"reason":"Employee onboarding fixture"}
                """).header(HttpHeaders.AUTHORIZATION, bearer).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isCreated());
        mvc.perform(jsonPost("/api/v1/admin/branches", """
                {"branchCode":"MAILPIT-TEST","name":"Mailpit Test Branch","location":{"address":"10 Test Road"},"managerId":"%s"}
                """.formatted(created.path("employeeId").asString()))
                .header(HttpHeaders.AUTHORIZATION, bearer).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.managerId").value(created.path("employeeId").asString()));
        var managerLogin = response(mvc.perform(jsonPost(employee + "/login", """
                {"loginId":"mailpit-manager","password":"%s"}
                """.formatted(employeePassword))).andExpect(status().isOk()).andReturn());
        mvc.perform(jsonPost(employee + "/verify-second-factor",
                challengeBody(managerLogin.path("challengeId").asString(), latestCode(8))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value("MANAGER"));
        var refreshed = mvc.perform(employeeSession(employee + "/refresh", refreshCookie(signedIn)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.refreshToken").doesNotExist()).andReturn();
        mvc.perform(employeeSession(employee + "/refresh", refreshCookie(signedIn)))
                .andExpect(status().isUnauthorized());
        mvc.perform(employeeSession(employee + "/logout", refreshCookie(refreshed)))
                .andExpect(status().isNoContent()).andExpect(header().string(HttpHeaders.SET_COOKIE,
                        org.hamcrest.Matchers.containsString("Max-Age=0")));
        mvc.perform(employeeSession(employee + "/refresh", refreshCookie(refreshed)))
                .andExpect(status().isUnauthorized());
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
        return latestCode(6);
    }

    private String latestCode(int length) throws Exception {
        URI endpoint = new URI("http", null, MAILPIT.getHost(), MAILPIT.getMappedPort(8025),
                "/api/v1/message/latest/raw", null, null);
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3)).build();
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            do {
                var result = client.send(request, HttpResponse.BodyHandlers.ofString());
                var code = Pattern.compile("verification code is: ([0-9]{" + length + "})(?![0-9])").matcher(result.body());
                if (result.statusCode() == 200 && code.find()) {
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
        private volatile Instant now = Instant.now();

        void advance(Duration duration) { now = now.plus(duration); }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return java.time.ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }
}
