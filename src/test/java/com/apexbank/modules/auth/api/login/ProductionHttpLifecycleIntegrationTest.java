package com.apexbank.modules.auth.api.login;

import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.security.ProductionHttpFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Repeat all three portal lifecycles with Spring creating the actual prod beans and filter chain. */
@ActiveProfiles(profiles = "prod", inheritProfiles = false)
@TestPropertySource(locations = "/production-http-fixture.properties", properties = {
        "PRODUCTION_HTTP_ENABLED=true", "apexbank.auth.session.http-enabled=true",
        "apexbank.auth.recovery.http-enabled=true", "apexbank.auth.password-change.http-enabled=true"
})
class ProductionHttpLifecycleIntegrationTest extends LoginHttpLifecycleIntegrationTest {
    @TestBean(methodName = "mailpitSender", enforceOverride = true)
    EmailSender emailSender;

    private MockMvc gateway;

    @DynamicPropertySource
    static void ingress(DynamicPropertyRegistry properties) {
        properties.add("APEX_INGRESS_TOKEN", () -> ProductionHttpFixture.TOKEN);
        properties.add("APEX_PUBLIC_ORIGIN", () -> ProductionHttpFixture.ORIGIN);
    }

    static EmailSender mailpitSender() {
        var sender = new JavaMailSenderImpl();
        sender.setHost(MAILPIT.getHost());
        sender.setPort(MAILPIT.getMappedPort(1025));
        return (recipient, subject, body) -> {
            var message = new SimpleMailMessage();
            message.setFrom("no-reply@apexbank.example");
            message.setTo(recipient);
            message.setSubject(subject);
            message.setText(body);
            sender.send(message);
        };
    }

    @BeforeEach
    void useProxy() throws Exception {
        gateway = mvc;
        mvc = ProductionHttpFixture.proxy(gateway);
    }

    @Override
    String browserOrigin() {
        return ProductionHttpFixture.ORIGIN;
    }

    @Test
    void installedChainRejectsGatewayBeforeBearerAndKeepsFeatureGates(@Autowired ApplicationContext context)
            throws Exception {
        assertThat(context.getEnvironment().getActiveProfiles()).containsExactly("prod");
        assertThat(context.getEnvironment().getProperty("server.forward-headers-strategy")).isEqualTo("none");
        for (String bean : new String[]{"sessionController", "sessionService", "employeeSessionController",
                "employeeLoginController", "customerRecoveryController", "passwordChangeController",
                "upiPinController"}) {
            assertThat(context.containsBean(bean)).as(bean).isTrue();
        }
        assertThat(context.containsBean("localRecoveryEmailScheduling")).isFalse();
        assertThat(context.containsBean("localScheduledPaymentPolling")).isFalse();
        assertThat(context.containsBean("localAuthenticationCleanupScheduling")).isFalse();
        gateway.perform(get("/api/v1/upis/pin/status").header(HttpHeaders.AUTHORIZATION, "Bearer invalid")
                        .header("X-Apex-Client-IP", "192.0.2.1").header("X-Forwarded-For", "192.0.2.2"))
                .andExpect(status().isForbidden()).andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE));
        gateway.perform(get("/actuator/health/liveness")).andExpect(status().isOk())
                .andExpect(jsonPath("$.components").doesNotExist()).andExpect(jsonPath("$.details").doesNotExist());
        mvc.perform(get("/api/v1/upis/pin/status").header(HttpHeaders.AUTHORIZATION, "Bearer invalid"))
                .andExpect(status().isUnauthorized());
        assertThat(context.containsBean("statementsController")).isFalse();
        for (var role : com.apexbank.modules.auth.domain.identity.UserRole.values()) {
            String bearer = "Bearer " + tokens.issueAccessToken(java.util.UUID.randomUUID(), role).tokenValue();
            for (String path : new String[]{"/api/v1/admin/unexpected", "/api/v1/manager/unexpected",
                    "/api/v1/customers/unexpected", "/api/v1/unexpected", "/api/v1/statements", "/actuator/metrics"}) {
                mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isForbidden());
            }
        }
    }

    @Test
    void rejectsAmbiguousAssertionsAndFramingBeforeAuthentication() throws Exception {
        String secret = ProductionHttpFixture.TOKEN;
        String tokenHeader = "X-Apex-Ingress-Token";
        String ipHeader = "X-Apex-Client-IP";
        String endpoint = "/api/v1/auth/login";
        for (String ip : new String[]{"localhost", "127.0.0.1, ::1", "::1%lo", "192.0.2.1:80", "2001:::1"}) {
            gateway.perform(post(endpoint).header(tokenHeader, secret).header(ipHeader, ip))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        }
        for (String token : new String[]{"invalid", secret + "," + secret}) {
            gateway.perform(post(endpoint).header(tokenHeader, token).header(ipHeader, "192.0.2.10"))
                    .andExpect(status().isForbidden());
        }
        gateway.perform(post(endpoint).header(tokenHeader, secret, secret).header(ipHeader, "192.0.2.10"))
                .andExpect(status().isForbidden());
        gateway.perform(post(endpoint).header(tokenHeader, secret).header(ipHeader, "::1", "::1"))
                .andExpect(status().isForbidden());
        mvc.perform(post(endpoint).header(HttpHeaders.ORIGIN, browserOrigin(), browserOrigin()))
                .andExpect(status().isForbidden());
        mvc.perform(post(endpoint).header("Sec-Fetch-Site", "same-site"))
                .andExpect(status().isForbidden());
        mvc.perform(post(endpoint).header("Content-Length", "2").header("Transfer-Encoding", "chunked")
                .contentType("application/json").content("{}")).andExpect(status().isForbidden());
        gateway.perform(get("/api/v1/upis/pin/status").header(tokenHeader, secret).header(ipHeader, "2001:db8::1")
                        .header("X-Forwarded-For", "spoof").header("X-Real-IP", "spoof"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
    }

    @Override
    void checkCustomerSession(String cookie, String access) throws Exception {
        String refresh = "/api/v1/auth/refresh";
        String original = cookie.split(";", 2)[0];
        mvc.perform(post(refresh).header(HttpHeaders.COOKIE, original)).andExpect(status().isForbidden());
        for (String origin : new String[]{"null", "https://foreign.example", browserOrigin() + "/"}) {
            mvc.perform(post(refresh).header(HttpHeaders.COOKIE, original).header("X-ApexBank-Session", "1")
                    .header(HttpHeaders.ORIGIN, origin)).andExpect(status().isForbidden());
        }
        var result = mvc.perform(post(refresh).header(HttpHeaders.COOKIE, original)
                        .header("X-ApexBank-Session", "1").header("Sec-Fetch-Site", "same-origin")
                        .header(HttpHeaders.ORIGIN, browserOrigin()).header("X-Forwarded-Host", "foreign.example")
                        .header("X-Forwarded-Proto", "http").header(HttpHeaders.AUTHORIZATION, "Bearer " + access))
                .andExpect(status().isOk()).andReturn().getResponse();
        String rotated = result.getHeader(HttpHeaders.SET_COOKIE);
        assertThat(rotated != null && rotated.contains("HttpOnly") && rotated.contains("Secure")
                && rotated.contains("SameSite=Lax") && rotated.contains("Path=/api/v1/auth")
                && !rotated.contains("Domain=") && !rotated.startsWith(original + ";")).isTrue();
        String bearer = "Bearer " + json.readTree(result.getContentAsByteArray()).path("accessToken").asString();
        String statusPath = "/api/v1/upis/pin/status";
        mvc.perform(get(statusPath).header(HttpHeaders.AUTHORIZATION, "Bearer " + access))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(statusPath).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.configured").value(false));
        mvc.perform(post(refresh).header(HttpHeaders.COOKIE, original).header("X-ApexBank-Session", "1"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/auth/logout").header(HttpHeaders.COOKIE, rotated.split(";", 2)[0])
                .header("X-ApexBank-Session", "1")).andExpect(status().isNoContent());
        mvc.perform(get(statusPath).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isUnauthorized());
    }
}
