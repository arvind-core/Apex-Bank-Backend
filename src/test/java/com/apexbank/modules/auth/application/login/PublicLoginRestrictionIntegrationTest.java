package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class PublicLoginRestrictionIntegrationTest extends LoginCompletionFixture {
    private static final String AUTH = "/api/v1/auth";

    @DynamicPropertySource
    static void activateLoginOnly(DynamicPropertyRegistry properties) {
        properties.add("apexbank.auth.login.http-enabled", () -> true);
    }

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;

    @Test
    void employeeCredentialsAndInternallyIssuedEmployeeChallengeCannotAuthenticateOrResend() throws Exception {
        var employee = create(UserRole.MANAGER);
        mvc.perform(post(AUTH + "/login").contentType(MediaType.APPLICATION_JSON)
                .content(credentials(employee.loginId())))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"));

        var started = start(employee);
        mvc.perform(post(AUTH + "/employee/verify-second-factor").contentType(MediaType.APPLICATION_JSON)
                .content(secondFactor(started)))
                .andExpect(status().isUnauthorized()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        clock.advance(61);
        mvc.perform(post(AUTH + "/challenges/" + started.reference() + "/resend"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        mvc.perform(post(AUTH + "/verify-second-factor").contentType(MediaType.APPLICATION_JSON)
                .content(secondFactor(started)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        assertRolledBack(started);
        assertThat(reload(started).getLastCodeIssuedAt().isBefore(clock.instant())).isTrue();
    }

    @Test
    void customerLoginResendWorksWithRegistrationDisabledAndRedisFailureBlocksCompletion() throws Exception {
        var customer = create(UserRole.CUSTOMER);
        var result = mvc.perform(post(AUTH + "/login").contentType(MediaType.APPLICATION_JSON)
                .content(credentials(customer.loginId()))).andExpect(status().isOk()).andReturn();
        var reference = java.util.UUID.fromString(
                json.readTree(result.getResponse().getContentAsByteArray()).path("challengeId").stringValue());
        mvc.perform(post(AUTH + "/challenges/" + reference + "/resend"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RESENT"));
        mvc.perform(post(AUTH + "/register").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(AUTH + "/challenges/" + reference + "/verify")
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());

        var started = new Started(customer, reference, deliveredCode());
        try {
            var pause = redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "5000", "ALL");
            assertThat(pause.getStdout().trim()).isEqualTo("OK");
            mvc.perform(post(AUTH + "/verify-second-factor").contentType(MediaType.APPLICATION_JSON)
                    .content(secondFactor(started)))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("OTP_RATE_LIMIT_UNAVAILABLE"))
                    .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
            assertRolledBack(started);
        } finally {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        assertThat(reload(started).getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
    }

    private String credentials(String loginId) {
        return json.createObjectNode().put("loginId", loginId).put("password", PASSWORD).toString();
    }

    private String secondFactor(Started started) {
        return json.createObjectNode().put("challengeId", started.reference().toString())
                .put("code", started.code()).toString();
    }
}
