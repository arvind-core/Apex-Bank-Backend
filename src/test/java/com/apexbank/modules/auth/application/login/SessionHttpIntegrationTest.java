package com.apexbank.modules.auth.application.login;

import com.apexbank.shared.security.ProductionHttpFixture;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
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
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class SessionHttpIntegrationTest extends LoginCompletionFixture {
    private static final String AUTH = "/api/v1/auth";
    private static final String REFRESH = AUTH + "/refresh";
    private static final String LOGOUT = AUTH + "/logout";
    private static final String COOKIE = "apexbank_refresh_token";
    private static final String ORIGIN = "http://localhost:8080";
    private static final String SESSION_HEADER = "X-ApexBank-Session";

    @DynamicPropertySource
    static void activateSessionHttp(DynamicPropertyRegistry properties) {
        properties.add("apexbank.auth.login.http-enabled", () -> true);
        properties.add("apexbank.auth.session.enabled", () -> true);
        properties.add("apexbank.auth.session.http-enabled", () -> true);
        properties.add("apexbank.auth.session.rate-limit.hmac-key",
                () -> "R0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0c=");
        properties.add("apexbank.auth.session.rate-limit.max-requests", () -> 30);
        properties.add("apexbank.auth.session.rate-limit.window", () -> "1m");
    }

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired TokenOperations tokens;

    @Test
    void loginRefreshReplayAndLogoutUseTheSecurityChainAndScopedCookies() throws Exception {
        var login = login();
        String originalCookie = cookiePair(login);
        String access = accessToken(login);
        var rotated = mvc.perform(session(REFRESH, originalCookie)
                .header(HttpHeaders.ORIGIN, ORIGIN).header("Sec-Fetch-Site", "same-origin")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + access))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresAt").isString()).andExpect(jsonPath("$.refreshToken").doesNotExist())
                .andReturn();
        String replacement = cookiePair(rotated);
        assertThat(!originalCookie.equals(replacement)).isTrue();
        assertScopedCookie(rotated, false);
        mvc.perform(get(AUTH + "/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken(rotated)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("CUSTOMER"));
        mvc.perform(session(REFRESH, originalCookie))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("INVALID_REFRESH_TOKEN"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        var logout = mvc.perform(session(LOGOUT, replacement))
                .andExpect(status().isNoContent()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().string("")).andReturn();
        assertScopedCookie(logout, true);
        mvc.perform(session(REFRESH, replacement)).andExpect(status().isUnauthorized());
        mvc.perform(session(LOGOUT, replacement)).andExpect(status().isNoContent());
    }

    @Test
    void productionProxyRotatesAndRevokesScopedCookie() throws Exception {
        var proxy = ProductionHttpFixture.proxy(mvc);
        String original = cookiePair(login());
        var rotated = proxy.perform(session(REFRESH, original).header(HttpHeaders.ORIGIN, ProductionHttpFixture.ORIGIN)
                .header("Sec-Fetch-Site", "same-origin")).andExpect(status().isOk()).andReturn();
        assertScopedCookie(rotated, false);
        String next = cookiePair(rotated);
        proxy.perform(session(REFRESH, original)).andExpect(status().isUnauthorized());
        assertScopedCookie(proxy.perform(session(LOGOUT, next)).andExpect(status().isNoContent()).andReturn(), true);
        proxy.perform(session(REFRESH, next)).andExpect(status().isUnauthorized());
    }

    @Test
    void conflictingBearerCannotRotateOrRevokeAnotherUsersCookie() throws Exception {
        var login = login();
        var stranger = create(UserRole.CUSTOMER);
        String bearer = "Bearer " + tokens.issueAccessToken(stranger.id(), UserRole.CUSTOMER).tokenValue();
        String cookie = cookiePair(login);
        for (String path : new String[]{REFRESH, LOGOUT}) {
            mvc.perform(session(path, cookie).header(HttpHeaders.AUTHORIZATION, bearer))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("INVALID_REFRESH_TOKEN"))
                    .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        }
        mvc.perform(session(REFRESH, cookie)).andExpect(status().isOk());
    }

    @Test
    void expiredAccessCanBeOmittedAndExpiredRefreshOnlyClearsTheClientCookie() throws Exception {
        var login = login();
        clock.advance(Duration.ofMinutes(5).toSeconds());
        mvc.perform(session(REFRESH, cookiePair(login))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken(login)))
                .andExpect(status().isUnauthorized()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        var rotated = mvc.perform(session(REFRESH, cookiePair(login)))
                .andExpect(status().isOk()).andReturn();
        clock.advance(Duration.ofHours(2).toSeconds());
        String expired = cookiePair(rotated);
        mvc.perform(session(REFRESH, expired)).andExpect(status().isUnauthorized());
        int signature = expired.lastIndexOf('.') + 1;
        char replacement = expired.charAt(signature) == 'A' ? 'B' : 'A';
        String forged = expired.substring(0, signature) + replacement + expired.substring(signature + 1);
        mvc.perform(session(LOGOUT, forged)).andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        assertScopedCookie(mvc.perform(session(LOGOUT, expired))
                .andExpect(status().isNoContent()).andReturn(), true);
        assertScopedCookie(mvc.perform(session(LOGOUT, null))
                .andExpect(status().isNoContent()).andReturn(), true);
        mvc.perform(session(REFRESH, null)).andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsCrossOriginRequestsAndMalformedOrAmbiguousCredentials() throws Exception {
        String cookie = cookiePair(login());
        mvc.perform(post(REFRESH).header(HttpHeaders.COOKIE, cookie)).andExpect(status().isForbidden());
        mvc.perform(session(LOGOUT, cookie).header(HttpHeaders.ORIGIN, "http://127.0.0.1:8080"))
                .andExpect(status().isForbidden());
        mvc.perform(session(REFRESH, cookie).header(HttpHeaders.ORIGIN, "https://other.example")
                .header("X-Forwarded-Host", "localhost").header("X-Forwarded-Proto", "http"))
                .andExpect(status().isForbidden());
        mvc.perform(session(LOGOUT, cookie).header("Sec-Fetch-Site", "same-site"))
                .andExpect(status().isForbidden()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        mvc.perform(options(REFRESH).header(HttpHeaders.ORIGIN, "https://other.example")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, SESSION_HEADER))
                .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));

        mvc.perform(session(REFRESH, cookie + "; " + cookie)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REFRESH_COOKIE"));
        mvc.perform(session(LOGOUT, cookie).header(HttpHeaders.COOKIE, cookie))
                .andExpect(status().isBadRequest()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        mvc.perform(session(LOGOUT, COOKIE + "=bad-value")).andExpect(status().isBadRequest());
        mvc.perform(session(REFRESH, cookie).content("{}")).andExpect(status().isBadRequest());
        mvc.perform(session(REFRESH, "other=1; " + cookie)).andExpect(status().isOk());
    }

    @Test
    void simultaneousHttpRefreshesOnlySetOneReplacementCookie() throws Exception {
        String cookie = cookiePair(login());
        var start = new CountDownLatch(1);
        java.util.concurrent.Callable<MvcResult> refresh = () -> {
            await(start);
            return mvc.perform(session(REFRESH, cookie)).andReturn();
        };
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(refresh);
            var second = executor.submit(refresh);
            start.countDown();
            var one = first.get(10, TimeUnit.SECONDS).getResponse();
            var two = second.get(10, TimeUnit.SECONDS).getResponse();
            assertThat(new int[]{one.getStatus(), two.getStatus()}).containsExactlyInAnyOrder(200, 401);
            assertThat(one.containsHeader(HttpHeaders.SET_COOKIE) ^ two.containsHeader(HttpHeaders.SET_COOKIE))
                    .isTrue();
        }
    }

    @Test
    void redisOutageLeavesTheCookieAvailableForRetry() throws Exception {
        String cookie = cookiePair(login());
        try {
            var pause = redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "6000", "ALL");
            assertThat(pause.getStdout().trim()).isEqualTo("OK");
            for (String path : new String[]{LOGOUT, REFRESH}) {
                mvc.perform(session(path, cookie)).andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.code").value("SESSION_UNAVAILABLE"))
                        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                        .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
            }
        } finally {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        mvc.perform(session(LOGOUT, cookie)).andExpect(status().isNoContent());
    }

    @Test
    void publicRefreshCannotIssueCredentialsForAnInternalEmployeeSession() throws Exception {
        var employee = complete(start(UserRole.MANAGER));
        mvc.perform(session(REFRESH, COOKIE + "=" + employee.refreshToken()))
                .andExpect(status().isUnauthorized()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    private MvcResult login() throws Exception {
        var customer = create(UserRole.CUSTOMER);
        var credentials = json.createObjectNode().put("loginId", customer.loginId()).put("password", PASSWORD);
        var pending = mvc.perform(post(AUTH + "/login").contentType(MediaType.APPLICATION_JSON)
                .content(credentials.toString())).andExpect(status().isOk()).andReturn();
        String id = json.readTree(pending.getResponse().getContentAsByteArray()).path("challengeId").stringValue();
        var secondFactor = json.createObjectNode().put("challengeId", id).put("code", deliveredCode());
        return mvc.perform(post(AUTH + "/verify-second-factor").contentType(MediaType.APPLICATION_JSON)
                .content(secondFactor.toString())).andExpect(status().isOk()).andReturn();
    }

    private static MockHttpServletRequestBuilder session(String path, String cookie) {
        var request = post(path).header(SESSION_HEADER, "1").with(servletRequest -> {
            servletRequest.setLocalPort(8080);
            return servletRequest;
        });
        return cookie == null ? request : request.header(HttpHeaders.COOKIE, cookie);
    }

    private String accessToken(MvcResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray()).path("accessToken").stringValue();
    }

    private static String cookiePair(MvcResult result) {
        String cookie = result.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(cookie != null && cookie.startsWith(COOKIE + "=")).isTrue();
        return cookie.substring(0, cookie.indexOf(';'));
    }

    private static void assertScopedCookie(MvcResult result, boolean clearing) {
        String cookie = result.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(cookie != null && cookie.contains("Path=/api/v1/auth")
                && cookie.contains("Secure") && cookie.contains("HttpOnly") && cookie.contains("SameSite=Lax")
                && !cookie.contains("Domain=") && (clearing
                ? cookie.startsWith(COOKIE + "=;") && cookie.contains("Max-Age=0")
                : !cookie.contains("Max-Age=") && !cookie.contains("Expires="))).isTrue();
    }
}
