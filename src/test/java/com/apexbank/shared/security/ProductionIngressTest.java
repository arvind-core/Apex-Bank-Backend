package com.apexbank.shared.security;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.shared.security.ProductionHttpFixture.*;
import static org.assertj.core.api.Assertions.*;

class ProductionIngressTest {
    private static final String SECRET = "X-Apex-Ingress-Token";
    private static final String IP = "X-Apex-Client-IP";

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void requiresBothSwitches(boolean master, boolean http) {
        var env = environment().withProperty("apexbank.production.enabled", String.valueOf(master))
                .withProperty("apexbank.production.http-enabled", String.valueOf(http))
                .withProperty("apexbank.account.http-enabled", "true").withProperty("apexbank.auth.jwt.enabled", "true");
        if (http && !master) {
            assertThatIllegalStateException().isThrownBy(() -> AuthHttpActivation.customerAccounts(env))
                    .withMessageContaining("APEXBANK_PRODUCTION_ENABLED");
        } else {
            assertThat(AuthHttpActivation.customerAccounts(env)).isEqualTo(master && http);
            assertThat(AuthHttpActivation.statements(env)).isFalse();
        }
        assertThat(com.apexbank.shared.scheduling.Production.job(env, "ACCOUNT_EXPIRY")).isFalse();
    }

    @Test
    void jobOnlyProductionNeedsNoHttpCredentials() {
        var env = new org.springframework.mock.env.MockEnvironment().withProperty("apexbank.production.enabled", "true")
                .withProperty("apexbank.production.jobs", "ACCOUNT_EXPIRY");
        env.setActiveProfiles("prod");
        assertThat(ProductionIngress.enabled(env)).isFalse();
        assertThat(com.apexbank.shared.scheduling.Production.job(env, "ACCOUNT_EXPIRY")).isTrue();
        assertThat(com.apexbank.shared.scheduling.Production.job(env, "REQUEST_CLEANUP")).isFalse();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"local", "test"})
    void directProfilesRequireNoIngress(String profile) {
        var env = new org.springframework.mock.env.MockEnvironment().withProperty("server.forward-headers-strategy", "none");
        env.setActiveProfiles(profile);
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.20");
        request.addHeader("X-Apex-Client-IP", "192.0.2.21");
        request.addHeader("Forwarded", "for=192.0.2.22");
        assertThat(AuthHttpActivation.requireTrustedClientIp(env, request)).isEqualTo("192.0.2.20");
    }

    @Test
    void activationRequiresDedicatedProfileAndCompleteConfiguration() {
        var env = new org.springframework.mock.env.MockEnvironment();
        env.setActiveProfiles("prod");
        assertThat(ProductionIngress.enabled(env)).isFalse();
        assertThat(AuthHttpActivation.customerAccountVerification(environment())).isFalse();
        assertThat(AuthHttpActivation.customerAccountVerification(environment()
                .withProperty("apexbank.auth.jwt.enabled", "true").withProperty("apexbank.account.http-enabled", "true")
                .withProperty("apexbank.auth.otp.enabled", "true"))).isTrue();
        for (String profile : List.of("test", "local")) {
            var mixed = environment();
            mixed.addActiveProfile(profile);
            assertThatIllegalStateException().isThrownBy(() -> ProductionIngress.enabled(mixed));
        }
        for (String origin : List.of("", "http://bank.example", ORIGIN + "/", ORIGIN + "?a", ORIGIN + "#x",
                "https://a@bank.example", "https://*.example", ORIGIN + ":70000")) {
            assertThatIllegalStateException().isThrownBy(() ->
                    ProductionIngress.enabled(environment().withProperty("APEX_PUBLIC_ORIGIN", origin)));
        }
        for (String token : List.of("", "abc", "z".repeat(64), TOKEN + " ")) {
            assertThatIllegalStateException().isThrownBy(() ->
                    ProductionIngress.enabled(environment().withProperty("APEX_INGRESS_TOKEN", token)));
        }
        assertThatIllegalStateException().isThrownBy(() -> ProductionIngress.enabled(
                environment().withProperty("server.forward-headers-strategy", "framework")));
    }

    private MockHttpServletRequest request(String ip) {
        var request = new MockHttpServletRequest("POST", "/api/v1/auth/refresh");
        request.addHeader(SECRET, TOKEN);
        request.addHeader(IP, ip);
        return request;
    }

    private void reject(MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse();
        filter().doFilter(request, response, (req, res) -> fail("Reached downstream chain"));
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).doesNotContain(TOKEN);
        assertThatThrownBy(() -> AuthHttpActivation.requireTrustedClientIp(environment(), request))
                .isInstanceOf(com.apexbank.shared.exception.ApexBankException.class);
    }

    private ProductionIngress filter() {
        return new ProductionIngress(environment(), new ApiAccessDeniedHandler(JsonMapper.builder().build()));
    }

    @Test
    void ambiguousIdempotencyKeysRequireTrustedIngressBeforeReturningValidationErrors() throws Exception {
        for (var fields : List.of(List.of("first", "second"), List.of("first,second"))) {
            var request = request("::1");
            fields.forEach(value -> request.addHeader("Idempotency-Key", value));
            var response = new MockHttpServletResponse();
            filter().doFilter(request, response, (req, res) -> fail("Reached downstream chain"));
            assertThat(response.getStatus()).isEqualTo(400);
            assertThat(JsonMapper.builder().build().readTree(response.getContentAsByteArray()).path("code").asString())
                    .isEqualTo("VALIDATION_FAILED");
            request.removeHeader(SECRET);
            reject(request);
        }
    }

    @Test
    void rejectsSpoofingAndAmbiguityBeforeDispatch() throws Exception {
        for (String ip : List.of("localhost", "127.1", "1", "01.2.3.4", "256.1.2.3", "127.0.0.1:80",
                "1.2.3.4,1.2.3.5", "::1 ", " ::1", "[::1]", "fe80::1%1", "a:b:c", ":::")) {
            reject(request(ip));
        }
        for (String header : List.of(SECRET, IP)) {
            var missing = request("::1");
            missing.removeHeader(header);
            reject(missing);
            var duplicate = request("::1");
            duplicate.addHeader(header, duplicate.getHeader(header));
            reject(duplicate);
        }
        for (String value : List.of(TOKEN + "," + TOKEN, "0".repeat(64), "", TOKEN + " ")) {
            var bad = request("::1");
            bad.removeHeader(SECRET);
            bad.addHeader(SECRET, value);
            reject(bad);
        }
        for (String value : List.of("null", ORIGIN + "/", "https://foreign.example", "invalid")) {
            var bad = request("::1");
            bad.addHeader("Origin", value);
            reject(bad);
        }
        for (String header : List.of("Origin", "Authorization", "X-ApexBank-Session")) {
            var duplicate = request("::1");
            duplicate.addHeader(header, ORIGIN);
            duplicate.addHeader(header, ORIGIN);
            reject(duplicate);
        }
        var conflicting = request("::1");
        conflicting.setContent(new byte[1]);
        conflicting.addHeader("Content-Length", "1");
        conflicting.addHeader("Transfer-Encoding", "chunked");
        reject(conflicting);
        var oversized = request("::1");
        oversized.setContentType("application/json");
        oversized.setContent(new byte[1_048_577]);
        reject(oversized);
        for (String header : List.of("Transfer-Encoding", "Content-Encoding", "Content-Length", "Sec-Fetch-Site")) {
            var bad = request("::1");
            bad.addHeader(header, "same-site");
            reject(bad);
        }
    }

    @Test
    void onlyAuthenticatedAssertionAndConfiguredOriginAreTrusted() throws Exception {
        for (String ip : List.of("203.0.113.9", "2001:db8::1")) {
            var request = request(ip);
            request.addHeader("Forwarded", "for=10.0.0.1");
            request.addHeader("X-Forwarded-For", "10.0.0.2");
            request.addHeader("Host", "foreign.example");
            request.addHeader("X-Forwarded-Host", "foreign.example");
            request.addHeader("X-Forwarded-Proto", "http");
            request.addHeader("X-Real-IP", "10.0.0.3");
            request.addHeader("Origin", ORIGIN);
            request.addHeader("Sec-Fetch-Site", "same-origin");
            var response = new MockHttpServletResponse();
            filter().doFilter(request, response, (req, res) -> {
                assertThat(AuthHttpActivation.requireTrustedClientIp(environment(), request))
                        .isEqualTo(java.net.InetAddress.ofLiteral(ip).getHostAddress());
                assertThatThrownBy(() -> AuthBrowserOrigin.requireSessionRequest(request))
                        .isInstanceOf(com.apexbank.shared.exception.ApexBankException.class);
                request.addHeader("X-ApexBank-Session", "1");
                AuthBrowserOrigin.requireSessionRequest(request);
            });
            assertThat(response.getStatus()).isEqualTo(200);
        }
    }
}
