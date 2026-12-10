package com.apexbank.modules.auth.infrastructure.security.jwt;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.shared.security.AuthenticatedIdentity;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;

import jakarta.servlet.http.Cookie;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static com.apexbank.modules.auth.infrastructure.security.jwt.JwtTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Import({
        TestcontainersConfiguration.class,
        JwtSecurityIntegrationTest.ProbeConfiguration.class
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true",
        "apexbank.customer.profile.http-enabled=false",
        "apexbank.auth.otp.enabled=false",
        "apexbank.auth.otp.http-enabled=false"
})
class JwtSecurityIntegrationTest {

    private static final String CUSTOMER_PROBE =
            "/api/v1/customers/jwt-test-probe";

    private static final String ADMIN_METHOD_PROBE =
            "/api/v1/jwt-test-probe/admin-only";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TokenOperations tokens;

    @Autowired
    private Clock clock;

    @Autowired
    private FilterChainProxy filterChainProxy;

    @DynamicPropertySource
    static void jwtProperties(
            DynamicPropertyRegistry registry
    ) {

        registry.add(
                "apexbank.auth.jwt.access-signing-key",
                () -> ACCESS_KEY
        );

        registry.add(
                "apexbank.auth.jwt.refresh-signing-key",
                () -> REFRESH_KEY
        );
    }

    @Test
    void validCustomerBearerCannotAccessTheDisabledProfileRoute() throws Exception {
        String bearer = bearer(accessToken(UserRole.CUSTOMER));
        assertForbidden(mockMvc.perform(get("/api/v1/customers/me")
                .header(HttpHeaders.AUTHORIZATION, bearer)));
        assertForbidden(mockMvc.perform(patch("/api/v1/customers/me")
                .header(HttpHeaders.AUTHORIZATION, bearer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"nickname\":\"Test\"}")));
    }

    @Test
    void validCustomerBearerCannotAccessDisabledPreferencesRoutes() throws Exception {
        String bearer = bearer(accessToken(UserRole.CUSTOMER));
        assertForbidden(mockMvc.perform(get("/api/v1/customers/me/preferences")
                .header(HttpHeaders.AUTHORIZATION, bearer)));
        assertForbidden(mockMvc.perform(patch("/api/v1/customers/me/preferences")
                .header(HttpHeaders.AUTHORIZATION, bearer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"marketingEmailEnabled\":true}")));
    }

    @Test
    void validAdminBearerCannotAccessDisabledCentralLedgerRoutes() throws Exception {
        String base = "/api/v1/admin/ledger/central";
        String bearer = bearer(accessToken(UserRole.ADMIN));
        assertForbidden(mockMvc.perform(get(base + "/position").header(HttpHeaders.AUTHORIZATION, bearer)));
        assertForbidden(mockMvc.perform(get(base + "/movements").header(HttpHeaders.AUTHORIZATION, bearer)));
        assertForbidden(mockMvc.perform(post(base + "/injections").header(HttpHeaders.AUTHORIZATION, bearer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":1.00,\"reason\":\"Fixture\"}")));
    }

    // Security-chain activation

    @Test
    void registersExactlyOneBearerAuthenticationFilter() {

        var filters = filterChainProxy
                .getFilters(CUSTOMER_PROBE);

        assertThat(filters.stream()
                .filter(
                        BearerTokenAuthenticationFilter.class
                                ::isInstance
                )
                .count()
        ).isEqualTo(1L);
    }

    @Test
    void publicActuatorHealthRemainsAccessible()
            throws Exception {

        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.status").value("UP")
                )
                .andExpect(
                        header().exists("X-Trace-Id")
                );
    }

    @Test
    void rejectsInvalidBearerCredentialOnPublicEndpoint()
            throws Exception {

        assertUnauthorized(
                mockMvc.perform(
                        get("/actuator/health")
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer aaa.bbb.ccc"
                                )
                ),
                invalidTokenChallenge()
        );
    }

    // Real role authentication

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void validAccessTokenEstablishesExpectedPrincipal(
            UserRole role
    ) throws Exception {

        String token = accessToken(role);

        MvcResult result = mockMvc.perform(
                        get(probePath(role))
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(token)
                                )
                )
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.userId")
                                .value(USER_ID.toString())
                )
                .andExpect(
                        jsonPath("$.principalName")
                                .value(USER_ID.toString())
                )
                .andExpect(
                        jsonPath("$.authenticationName")
                                .value(USER_ID.toString())
                )
                .andExpect(
                        jsonPath("$.role").value(role.name())
                )
                .andExpect(
                        jsonPath("$.authenticated").value(true)
                )
                .andExpect(
                        jsonPath("$.principalAuthorities")
                                .value(
                                        containsInAnyOrder(
                                                "ROLE_" + role.name()
                                        )
                                )
                )
                .andExpect(
                        jsonPath("$.authorities")
                                .value(
                                        containsInAnyOrder(
                                                "ROLE_" + role.name(),
                                                "FACTOR_BEARER"
                                        )
                                )
                )
                .andExpect(
                        jsonPath("$.detailsPresent").value(false)
                )
                .andExpect(
                        cookie().doesNotExist("JSESSIONID")
                )
                .andReturn();

        assertThat(result.getRequest().getSession(false))
                .isNull();

        assertThat(result.getResponse().getContentAsString())
                .doesNotContain(token);
    }

    @ParameterizedTest
    @MethodSource("crossRoleRequests")
    void validTokenCannotAccessDifferentRoleRoutes(
            UserRole authenticatedRole,
            UserRole requiredRole
    ) throws Exception {

        assertForbidden(
                mockMvc.perform(
                        get(probePath(requiredRole))
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(
                                                accessToken(
                                                        authenticatedRole
                                                )
                                        )
                                )
                )
        );
    }

    static Stream<Arguments> crossRoleRequests() {

        return Arrays.stream(UserRole.values())
                .flatMap(authenticatedRole ->
                        Arrays.stream(UserRole.values())
                                .filter(requiredRole ->
                                        requiredRole
                                                != authenticatedRole
                                )
                                .map(requiredRole ->
                                        Arguments.of(
                                                authenticatedRole,
                                                requiredRole
                                        )
                                )
                );
    }

    // Method authorization

    @Test
    void adminCanAccessAdminOnlyMethod()
            throws Exception {

        mockMvc.perform(
                        post(ADMIN_METHOD_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(
                                                accessToken(UserRole.ADMIN)
                                        )
                                )
                )
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.scope").value("ADMIN")
                );
    }

    @ParameterizedTest
    @EnumSource(
            value = UserRole.class,
            names = {"CUSTOMER", "MANAGER"}
    )
    void nonAdminCannotAccessAdminOnlyMethod(
            UserRole role
    ) throws Exception {

        assertForbidden(
                mockMvc.perform(
                        post(ADMIN_METHOD_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(accessToken(role))
                                )
                )
        );
    }

    // Actuator authorization

    @Test
    void adminCanAccessActuatorMetrics()
            throws Exception {

        mockMvc.perform(
                        get("/actuator/metrics")
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(
                                                accessToken(UserRole.ADMIN)
                                        )
                                )
                )
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.names").isArray()
                );
    }

    @ParameterizedTest
    @EnumSource(
            value = UserRole.class,
            names = {"CUSTOMER", "MANAGER"}
    )
    void nonAdminCannotAccessActuatorMetrics(
            UserRole role
    ) throws Exception {

        assertForbidden(
                mockMvc.perform(
                        get("/actuator/metrics")
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(accessToken(role))
                                )
                )
        );
    }

    // Missing, invalid and substituted credentials

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void anonymousRequestCannotAccessProtectedRoutes(
            UserRole role
    ) throws Exception {

        assertUnauthorized(
                mockMvc.perform(get(probePath(role))),
                "Bearer"
        );
    }

    @Test
    void refreshTokenCannotAuthenticateHttpRequest()
            throws Exception {

        String refresh = tokens
                .issueRefreshToken(USER_ID, 7L)
                .tokenValue();

        MvcResult result = assertUnauthorized(
                mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(refresh)
                                )
                ),
                invalidTokenChallenge()
        );

        assertThat(result.getResponse().getContentAsString())
                .doesNotContain(refresh);
    }

    @Test
    void rejectsTamperedAccessToken()
            throws Exception {

        String tampered = tamperSignature(
                accessToken(UserRole.CUSTOMER)
        );

        MvcResult result = assertUnauthorized(
                mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(tampered)
                                )
                ),
                invalidTokenChallenge()
        );

        assertThat(result.getResponse().getContentAsString())
                .doesNotContain(tampered);
    }

    @Test
    void rejectsExpiredAccessToken()
            throws Exception {

        String expired = tokenOperations(
                clock.instant().minusSeconds(301)
        ).issueAccessToken(
                USER_ID,
                UserRole.CUSTOMER
        ).tokenValue();

        assertUnauthorized(
                mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(expired)
                                )
                ),
                invalidTokenChallenge()
        );
    }

    @Test
    void rejectsAccessTokenIssuedInTheFuture()
            throws Exception {

        String future = tokenOperations(
                clock.instant().plusSeconds(120)
        ).issueAccessToken(
                USER_ID,
                UserRole.CUSTOMER
        ).tokenValue();

        assertUnauthorized(
                mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(future)
                                )
                ),
                invalidTokenChallenge()
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "iss",
            "aud",
            "sub",
            "iat",
            "exp",
            "token_use",
            "role"
    })
    void rejectsCorrectlySignedTokensWithMissingClaims(
            String claim
    ) throws Exception {

        var now = clock.instant()
                .truncatedTo(ChronoUnit.SECONDS);

        var claims = accessClaims();

        claims.put("iat", now.getEpochSecond());
        claims.put(
                "exp",
                now.plusSeconds(300).getEpochSecond()
        );

        claims.remove(claim);

        String token = signAccess(claims);

        assertUnauthorized(
                mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(token)
                                )
                ),
                invalidTokenChallenge()
        );
    }

    // Authorization header handling

    @ParameterizedTest
    @ValueSource(strings = {
            "Bearer",
            "Bearer ",
            "Bearer  aaa.bbb.ccc",
            "Bearer aaa.bbb",
            "Bearer aaa.bbb.ccc",
            "Basic dGVzdDp0ZXN0",
            "Bearer aaa.bbb.ccc, Bearer ddd.eee.fff"
    })
    void malformedAuthorizationReturnsUnified401(
            String authorization
    ) throws Exception {

        assertUnauthorized(
                mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        authorization
                                )
                ),
                invalidTokenChallenge()
        );
    }

    @Test
    void rejectsDuplicateAuthorizationHeaders()
            throws Exception {

        String token = accessToken(UserRole.CUSTOMER);

        assertUnauthorized(
                mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(token),
                                        bearer(token)
                                )
                ),
                invalidTokenChallenge()
        );
    }

    @Test
    void rejectsMultipleDifferentValidTokens()
            throws Exception {

        assertUnauthorized(
                mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(
                                                accessToken(
                                                        UserRole.CUSTOMER
                                                )
                                        ),
                                        bearer(
                                                accessToken(
                                                        UserRole.ADMIN
                                                )
                                        )
                                )
                ),
                invalidTokenChallenge()
        );
    }

    @Test
    void acceptsCaseInsensitiveBearerAuthenticationScheme()
            throws Exception {

        mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "bearer "
                                                + accessToken(
                                                UserRole.CUSTOMER
                                        )
                                )
                )
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.role").value("CUSTOMER")
                );
    }

    // Alternative credential locations

    @Test
    void doesNotAuthenticateFromQueryParameter()
            throws Exception {

        assertUnauthorized(
                mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .queryParam(
                                        "access_token",
                                        accessToken(
                                                UserRole.CUSTOMER
                                        )
                                )
                ),
                "Bearer"
        );
    }

    @Test
    void doesNotAuthenticateFromFormParameter()
            throws Exception {

        assertUnauthorized(
                mockMvc.perform(
                        post(ADMIN_METHOD_PROBE)
                                .contentType(
                                        MediaType.APPLICATION_FORM_URLENCODED
                                )
                                .param(
                                        "access_token",
                                        accessToken(UserRole.ADMIN)
                                )
                ),
                "Bearer"
        );
    }

    @Test
    void doesNotAuthenticateFromCookies()
            throws Exception {

        assertUnauthorized(
                mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .cookie(
                                        new Cookie(
                                                "access_token",
                                                accessToken(
                                                        UserRole.CUSTOMER
                                                )
                                        ),
                                        new Cookie(
                                                "refresh_token",
                                                tokens.issueRefreshToken(
                                                        USER_ID, 7L
                                                ).tokenValue()
                                        )
                                )
                ),
                "Bearer"
        );
    }

    @Test
    void doesNotAuthenticateFromAlternativeHeader()
            throws Exception {

        assertUnauthorized(
                mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        "X-Access-Token",
                                        accessToken(
                                                UserRole.CUSTOMER
                                        )
                                )
                ),
                "Bearer"
        );
    }

    // Statelessness and security context isolation

    @Test
    void successfulAuthenticationDoesNotPersistAcrossRequests()
            throws Exception {

        MvcResult authenticated = mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(
                                                accessToken(
                                                        UserRole.CUSTOMER
                                                )
                                        )
                                )
                )
                .andExpect(status().isOk())
                .andExpect(
                        cookie().doesNotExist("JSESSIONID")
                )
                .andReturn();

        assertThat(
                authenticated.getRequest().getSession(false)
        ).isNull();

        assertThat(
                SecurityContextHolder.getContext()
                        .getAuthentication()
        ).isNull();

        MvcResult anonymous = assertUnauthorized(
                mockMvc.perform(get(CUSTOMER_PROBE)),
                "Bearer"
        );

        assertThat(
                anonymous.getRequest().getSession(false)
        ).isNull();

        assertThat(
                SecurityContextHolder.getContext()
                        .getAuthentication()
        ).isNull();
    }

    @Test
    void failedAuthenticationDoesNotAffectNextValidRequest()
            throws Exception {

        assertUnauthorized(
                mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer aaa.bbb.ccc"
                                )
                ),
                invalidTokenChallenge()
        );

        assertThat(
                SecurityContextHolder.getContext()
                        .getAuthentication()
        ).isNull();

        mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(
                                                accessToken(
                                                        UserRole.CUSTOMER
                                                )
                                        )
                                )
                )
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.role").value("CUSTOMER")
                );
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void rejectsBearerTokenWhenAuthenticationAlreadyExists()
            throws Exception {

        assertUnauthorized(
                mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(
                                                accessToken(
                                                        UserRole.CUSTOMER
                                                )
                                        )
                                )
                ),
                invalidTokenChallenge()
        );
    }

    // Disabled registration remains inaccessible

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/auth/register",
            "/api/v1/auth/verify-registration",
            "/api/v1/auth/challenges/"
                    + "550e8400-e29b-41d4-a716-446655440000"
                    + "/verify",
            "/api/v1/auth/challenges/"
                    + "550e8400-e29b-41d4-a716-446655440000"
                    + "/resend"
    })
    void jwtDoesNotExposeDisabledRegistrationOperations(
            String path
    ) throws Exception {

        assertUnauthorized(
                mockMvc.perform(post(path)),
                "Bearer"
        );

        assertForbidden(
                mockMvc.perform(
                        post(path)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        bearer(
                                                accessToken(
                                                        UserRole.ADMIN
                                                )
                                        )
                                )
                )
        );
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void authenticationDoesNotLeakSensitiveDataUnderTraceLogging(
            CapturedOutput output
    ) throws Exception {

        LoggerContext loggerContext =
                (LoggerContext)
                        LoggerFactory.getILoggerFactory();

        var previousLevels =
                new HashMap<
                        ch.qos.logback.classic.Logger,
                        Level
                        >();

        for (String name : new String[]{
                "org.springframework.security",
                "org.springframework.security.oauth2",
                "org.springframework.security.oauth2.jwt",
                "org.springframework.security.oauth2.server.resource",
                "com.nimbusds"
        }) {

            var logger = loggerContext.getLogger(name);

            previousLevels.put(logger, logger.getLevel());

            logger.setLevel(Level.TRACE);
        }

        try {

            String access = accessToken(UserRole.CUSTOMER);

            String refresh = tokens
                    .issueRefreshToken(USER_ID, 7L)
                    .tokenValue();

            var verifiedRefresh =
                    tokens.verifyRefreshToken(refresh);

            String tampered = tamperSignature(access);

            String malformedSecret =
                    "sensitive-authorization-probe-value";

            // Successful authentication.
            mockMvc.perform(
                    get(CUSTOMER_PROBE)
                            .header(
                                    HttpHeaders.AUTHORIZATION,
                                    bearer(access)
                            )
            ).andExpect(status().isOk());

            // Valid credential with insufficient authority.
            assertForbidden(
                    mockMvc.perform(
                            get(probePath(UserRole.ADMIN))
                                    .header(
                                            HttpHeaders.AUTHORIZATION,
                                            bearer(access)
                                    )
                    )
            );

            // Invalid signature.
            MvcResult invalidSignature =
                    assertUnauthorized(
                            mockMvc.perform(
                                    get(CUSTOMER_PROBE)
                                            .header(
                                                    HttpHeaders.AUTHORIZATION,
                                                    bearer(tampered)
                                            )
                            ),
                            invalidTokenChallenge()
                    );

            // Refresh token submitted as an access credential.
            MvcResult substitutedToken =
                    assertUnauthorized(
                            mockMvc.perform(
                                    get(CUSTOMER_PROBE)
                                            .header(
                                                    HttpHeaders.AUTHORIZATION,
                                                    bearer(refresh)
                                            )
                            ),
                            invalidTokenChallenge()
                    );

            // Malformed Authorization header.
            MvcResult malformedHeader =
                    assertUnauthorized(
                            mockMvc.perform(
                                    get(CUSTOMER_PROBE)
                                            .header(
                                                    HttpHeaders.AUTHORIZATION,
                                                    "Basic "
                                                            + malformedSecret
                                            )
                            ),
                            invalidTokenChallenge()
                    );

            String[] sensitiveValues = {
                    access,
                    refresh,
                    tampered,
                    bearer(access),
                    bearer(refresh),
                    bearer(tampered),
                    access.split("\\.")[1],
                    access.split("\\.")[2],
                    refresh.split("\\.")[1],
                    refresh.split("\\.")[2],
                    tampered.split("\\.")[2],
                    malformedSecret,
                    USER_ID.toString(),
                    verifiedRefresh.tokenId().toString(),
                    ACCESS_KEY,
                    REFRESH_KEY
            };

            String logs = output.getAll();

            assertThat(logs)
                    .contains(
                            "JWT_VALIDATION_FAILED",
                            "JWT_BEARER_CREDENTIAL_REJECTED",
                            "HTTP_REQUEST_COMPLETED",
                            "AUTHENTICATION_REQUIRED",
                            "ACCESS_DENIED",
                            "INVALID_AUTHORIZATION_HEADER"
                    )
                    .doesNotContain(sensitiveValues);

            for (MvcResult result : new MvcResult[]{
                    invalidSignature,
                    substitutedToken,
                    malformedHeader
            }) {

                assertThat(
                        result.getResponse()
                                .getContentAsString()
                ).doesNotContain(sensitiveValues);

                assertThat(
                        result.getResponse()
                                .getHeader(
                                        HttpHeaders.WWW_AUTHENTICATE
                                )
                ).doesNotContain(sensitiveValues);
            }

            String validationTraceId =
                    invalidSignature.getResponse()
                            .getHeader("X-Trace-Id");

            assertThat(validationTraceId).isNotBlank();

            assertThat(logs.lines().toList())
                    .anyMatch(line ->
                            line.contains(validationTraceId)
                                    && line.contains(
                                    "JWT_VALIDATION_FAILED"
                            )
                    )
                    .anyMatch(line ->
                            line.contains(validationTraceId)
                                    && line.contains(
                                    "HTTP_REQUEST_COMPLETED"
                            )
                    );

        } finally {

            previousLevels.forEach(
                    (logger, level) -> logger.setLevel(level)
            );
        }
    }

    // Helpers

    private String accessToken(UserRole role) {

        return tokens.issueAccessToken(
                USER_ID,
                role
        ).tokenValue();
    }

    private static String bearer(String token) {

        return "Bearer " + token;
    }

    private static String invalidTokenChallenge() {

        return "Bearer error=\"invalid_token\"";
    }

    private static String probePath(UserRole role) {

        String segment = switch (role) {
            case CUSTOMER -> "customers";
            case MANAGER -> "manager";
            case ADMIN -> "admin";
        };

        return "/api/v1/" + segment + "/jwt-test-probe";
    }

    private static MvcResult assertUnauthorized(
            ResultActions actions,
            String challenge
    ) throws Exception {

        MvcResult result = actions
                .andExpect(status().isUnauthorized())
                .andExpect(
                        content().contentTypeCompatibleWith(
                                MediaType.APPLICATION_JSON
                        )
                )
                .andExpect(
                        header().string(
                                HttpHeaders.WWW_AUTHENTICATE,
                                challenge
                        )
                )
                .andExpect(
                        header().exists("X-Trace-Id")
                )
                .andExpect(
                        jsonPath("$.code")
                                .value("AUTHENTICATION_REQUIRED")
                )
                .andExpect(
                        jsonPath("$.message").value(
                                "Authentication is required "
                                        + "to access this resource."
                        )
                )
                .andExpect(
                        jsonPath("$.fieldErrors").isArray()
                )
                .andExpect(
                        jsonPath("$.fieldErrors").isEmpty()
                )
                .andExpect(
                        jsonPath("$.traceId").isNotEmpty()
                )
                .andReturn();

        assertThat(result.getResponse().getContentAsString())
                .contains(
                        result.getResponse()
                                .getHeader("X-Trace-Id")
                );

        return result;
    }

    private static void assertForbidden(
            ResultActions actions
    ) throws Exception {

        actions.andExpect(status().isForbidden())
                .andExpect(
                        content().contentTypeCompatibleWith(
                                MediaType.APPLICATION_JSON
                        )
                )
                .andExpect(
                        jsonPath("$.code").value("ACCESS_DENIED")
                )
                .andExpect(
                        jsonPath("$.message").value(
                                "You do not have permission "
                                        + "to perform this operation."
                        )
                )
                .andExpect(
                        jsonPath("$.fieldErrors").isEmpty()
                )
                .andExpect(
                        jsonPath("$.traceId").isNotEmpty()
                )
                .andExpect(
                        header().exists("X-Trace-Id")
                );
    }

    // Test-only HTTP endpoints

    @TestConfiguration
    static class ProbeConfiguration {

        @RestController
        public static class JwtProbeController {

            @GetMapping({
                    "/api/v1/customers/jwt-test-probe",
                    "/api/v1/manager/jwt-test-probe",
                    "/api/v1/admin/jwt-test-probe"
            })
            public Map<String, Object> identityProbe(
                    Authentication authentication
            ) {

                var identity = (AuthenticatedIdentity)
                        authentication.getPrincipal();

                var principal =
                        (JwtAuthenticatedIdentity) identity;

                return Map.of(
                        "userId",
                        identity.userId().toString(),

                        "principalName",
                        identity.getName(),

                        "authenticationName",
                        authentication.getName(),

                        "role",
                        identity.role(),

                        "authenticated",
                        authentication.isAuthenticated(),

                        "principalAuthorities",
                        principal.getAuthorities()
                                .stream()
                                .map(GrantedAuthority::getAuthority)
                                .toList(),

                        "authorities",
                        authentication.getAuthorities()
                                .stream()
                                .map(GrantedAuthority::getAuthority)
                                .toList(),

                        "detailsPresent",
                        authentication.getDetails() != null
                );
            }

            @PostMapping(
                    "/api/v1/jwt-test-probe/admin-only"
            )
            @PreAuthorize("hasRole('ADMIN')")
            public Map<String, String> adminOnlyMethod() {

                return Map.of("scope", "ADMIN");
            }
        }
    }
}
