package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class EmployeeLoginHttpIntegrationTest extends LoginCompletionFixture {
    private static final String AUTH = "/api/v1/auth";
    private static final String EMPLOYEE = AUTH + "/employee";
    private static final String COOKIE_NAME = "apexbank_refresh_token";

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;

    @DynamicPropertySource
    static void activateEmployeeHttp(DynamicPropertyRegistry properties) {
        properties.add("server.forward-headers-strategy", () -> "none");
        properties.add("apexbank.auth.employee-security.http-enabled", () -> true);
        properties.add("apexbank.auth.session.enabled", () -> true);
        properties.add("apexbank.auth.session.http-enabled", () -> true);
        properties.add("apexbank.auth.session.rate-limit.hmac-key",
                () -> "R0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0c=");
        properties.add("apexbank.auth.session.rate-limit.max-requests", () -> 30);
        properties.add("apexbank.auth.session.rate-limit.window", () -> "1m");
        properties.add("apexbank.auth.login.employee-otp.validity-duration", () -> "180s");
        properties.add("apexbank.auth.login.employee-otp.max-attempts", () -> 3);
    }

    @Test
    void managerCanSignInAndUseMeWithCustomerLoginDisabled() throws Exception {
        var manager = create(UserRole.MANAGER);
        String reference = login(manager);
        mvc.perform(get(AUTH + "/me")).andExpect(status().isUnauthorized());
        mvc.perform(credentials(AUTH + "/login", manager.loginId(), PASSWORD)).andExpect(status().isUnauthorized());
        mvc.perform(proof(reference, deliveredCode()).header(HttpHeaders.ORIGIN, "https://foreign.example"))
                .andExpect(status().isForbidden()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        var response = mvc.perform(proof(reference, deliveredCode()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value("MANAGER"))
                .andExpect(jsonPath("$.refreshToken").doesNotExist())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Path=/api/v1/auth")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Secure")))
                .andReturn();
        mvc.perform(get(AUTH + "/me").header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + body(response).path("accessToken").stringValue()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("MANAGER"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
    }

    @Test
    void employeeRecoveryRequiresItsSeparateOptIn() throws Exception {
        mvc.perform(request(EMPLOYEE + "/forgot-password").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"loginId":"synthetic-only"}
                                """))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void wrongCredentialsAndUnknownOrWrongAudienceHaveTheSameRejection() throws Exception {
        var admin = create(UserRole.ADMIN);
        var customer = create(UserRole.CUSTOMER);
        for (var entry : Map.of(admin.loginId(), "wrong password", "missing-" + UUID.randomUUID(), PASSWORD,
                customer.loginId(), PASSWORD).entrySet()) {
            mvc.perform(credentials(EMPLOYEE + "/login", entry.getKey(), entry.getValue()))
                    .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"))
                    .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        }
        var customerChallenge = start(customer);
        mvc.perform(proof(customerChallenge.reference().toString(), customerChallenge.code()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        mvc.perform(request(EMPLOYEE + "/challenges/" + customerChallenge.reference() + "/resend"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        assertThat(reload(customerChallenge).getAttemptCount()).isZero();
        assertThat(complete(customerChallenge).status()).isEqualTo("AUTHENTICATED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"LOCKED", "INACTIVE", "INACTIVE_EMPLOYEE"})
    void ineligibleEmployeesCannotStartLogin(String status) throws Exception {
        var fixture = create(UserRole.MANAGER);
        if ("INACTIVE_EMPLOYEE".equals(status)) {
            jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE user_account_id = :id")
                    .param("id", fixture.id()).update();
        } else {
            jdbc.sql("UPDATE user_account SET status = :status WHERE id = :id")
                    .param("id", fixture.id()).param("status", status).update();
        }
        mvc.perform(credentials(EMPLOYEE + "/login", fixture.loginId(), PASSWORD))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"));
    }

    @Test
    void resendPreservesExpiryAndAttemptsAndUsesTheProtectedReferenceLimit() throws Exception {
        var fixture = create(UserRole.MANAGER);
        String reference = login(fixture);
        UUID id = UUID.fromString(reference);
        var original = challenges.findByChallengeReference(id).orElseThrow();
        String wrong = wrongCode(deliveredCode());
        mvc.perform(proof(reference, wrong)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OTP"));

        String resend = EMPLOYEE + "/challenges/" + reference + "/resend";
        mvc.perform(request(resend).content("unexpected")).andExpect(status().isBadRequest());
        mvc.perform(request(resend)).andExpect(status().isOk()).andExpect(jsonPath("$.challengeId").value(reference));
        clock.advance(61);
        mvc.perform(request(resend)).andExpect(status().isOk()).andExpect(jsonPath("$.challengeId").value(reference));
        var rotated = challenges.findByChallengeReference(id).orElseThrow();
        assertThat(rotated.getExpiresAt()).isEqualTo(original.getExpiresAt());
        assertThat(rotated.getAttemptCount()).isEqualTo(1);
        assertThat(rotated.getLastCodeIssuedAt()).isAfter(original.getLastCodeIssuedAt());
        mvc.perform(request(resend)).andExpect(status().isOk());
        mvc.perform(request(resend)).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));

        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(proof(reference, wrongCode(deliveredCode()))).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_OTP"));
        }
        mvc.perform(proof(reference, deliveredCode())).andExpect(status().isTooManyRequests());
        assertThat(challenges.findByChallengeReference(id).orElseThrow().getAttemptCount()).isEqualTo(3);
    }

    @Test
    void expiredOrMismatchedEmployeeChallengeCannotAuthenticate() throws Exception {
        String expired = login(create(UserRole.ADMIN));
        String code = deliveredCode();
        clock.advance(180);
        mvc.perform(proof(expired, code)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHALLENGE_EXPIRED"));
        String mismatched = login(create(UserRole.MANAGER));
        jdbc.sql("""
                UPDATE otp_challenge SET context_payload = jsonb_set(context_payload, '{employeeId}', to_jsonb(CAST(:id AS text)))
                WHERE challenge_reference = :reference
                """).param("id", UUID.randomUUID().toString()).param("reference", UUID.fromString(mismatched)).update();
        mvc.perform(proof(mismatched, deliveredCode())).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        assertThat(challenges.findByChallengeReference(UUID.fromString(mismatched)).orElseThrow().getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
    }

    @Test
    void refreshRejectsWrongAudienceWithoutConsumingEitherCookieAndRejectsStaleEmployeeState() throws Exception {
        var employee = create(UserRole.MANAGER);
        String reference = login(employee);
        var signedIn = mvc.perform(proof(reference, deliveredCode())).andExpect(status().isOk()).andReturn();
        String employeeCookie = cookie(signedIn);

        var customerSession = complete(start(UserRole.CUSTOMER));
        String customerCookie = COOKIE_NAME + "=" + customerSession.refreshToken();
        mvc.perform(session(EMPLOYEE + "/refresh", customerCookie)).andExpect(status().isUnauthorized());
        mvc.perform(session(EMPLOYEE + "/logout", customerCookie)).andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        mvc.perform(session(AUTH + "/refresh", customerCookie)).andExpect(status().isOk());

        mvc.perform(session(AUTH + "/refresh", employeeCookie)).andExpect(status().isUnauthorized());
        var rotated = mvc.perform(session(EMPLOYEE + "/refresh", employeeCookie)).andExpect(status().isOk()).andReturn();
        mvc.perform(session(EMPLOYEE + "/refresh", employeeCookie)).andExpect(status().isUnauthorized());
        jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE user_account_id = :id").param("id", employee.id()).update();
        mvc.perform(session(EMPLOYEE + "/refresh", cookie(rotated))).andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    @Test
    void unavailableSessionRedisRetainsCookieAndFailsClosed() throws Exception {
        String reference = login(create(UserRole.ADMIN));
        var signedIn = mvc.perform(proof(reference, deliveredCode())).andExpect(status().isOk()).andReturn();
        String credential = cookie(signedIn);
        try {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "7000", "ALL").getExitCode())
                    .isZero();
            for (String action : new String[]{"/refresh", "/logout"}) {
                mvc.perform(session(EMPLOYEE + action, credential))
                        .andExpect(status().isServiceUnavailable()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
            }
        } finally {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        mvc.perform(session(EMPLOYEE + "/logout", credential)).andExpect(status().isNoContent());
        mvc.perform(session(EMPLOYEE + "/refresh", credential)).andExpect(status().isUnauthorized());
    }

    private String login(Fixture fixture) throws Exception {
        var response = mvc.perform(credentials(EMPLOYEE + "/login", fixture.loginId(), PASSWORD))
                .andExpect(status().isOk()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.accessToken").doesNotExist()).andReturn();
        return body(response).path("challengeId").stringValue();
    }

    private MockHttpServletRequestBuilder credentials(String path, String loginId, String password) {
        return request(path).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("loginId", loginId, "password", password)));
    }

    private MockHttpServletRequestBuilder proof(String reference, String code) {
        return request(EMPLOYEE + "/verify-second-factor").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("challengeId", reference, "code", code)));
    }

    private static MockHttpServletRequestBuilder session(String path, String cookie) {
        return request(path).header(HttpHeaders.COOKIE, cookie).header("X-ApexBank-Session", "1");
    }

    private static MockHttpServletRequestBuilder request(String path) {
        return post(path).with(request -> {
            request.setRemoteAddr(ip());
            return request;
        });
    }

    private JsonNode body(MvcResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private static String cookie(MvcResult result) {
        return result.getResponse().getHeader(HttpHeaders.SET_COOKIE).split(";", 2)[0];
    }
}
