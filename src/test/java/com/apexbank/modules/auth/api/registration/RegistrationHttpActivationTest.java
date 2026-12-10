package com.apexbank.modules.auth.api.registration;

import com.apexbank.modules.auth.api.otp.OtpChallengeController;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService;
import com.apexbank.modules.auth.application.registration.RegistrationCompletionService;
import com.apexbank.modules.auth.application.registration.RegistrationInitiationService;
import com.apexbank.shared.exception.GlobalExceptionHandler;
import com.apexbank.shared.logging.TraceIdFilter;
import com.apexbank.shared.security.ApiAccessDeniedHandler;
import com.apexbank.shared.security.ApiAuthenticationEntryPoint;
import com.apexbank.shared.security.SecurityConfig;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.security.jwt.JwtTestConfiguration;

import java.time.Instant;
import java.time.Clock;
import java.util.stream.Stream;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.params.ParameterizedTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;

import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RegistrationHttpActivationTest {

    private static final UUID REFERENCE =
            UUID.fromString(
                    "12345678-1234-4321-8765-123456789abc"
            );

    private static final Instant EXPIRY =
            Instant.parse("2026-12-08T10:05:00Z");

    private static final String IP = "192.0.2.90";

    private static final String TRACE =
            "registration-activation-test";

    private static final String KEY =
            "registration-activation-key";

    private static final String REGISTER =
            "/api/v1/auth/register";

    private static final String COMPLETE =
            "/api/v1/auth/verify-registration";

    private static final String VERIFY =
            "/api/v1/auth/challenges/"
                    + REFERENCE + "/verify";

    private static final String RESEND =
            "/api/v1/auth/challenges/"
                    + REFERENCE + "/resend";

    private static final String REGISTRATION_BODY = """
            {
              "loginId": "activation-customer",
              "password": "activation-test-password",
              "fullName": "Activation Customer",
              "dateOfBirth": "2000-01-15",
              "email": "activation@example.com",
              "phoneNumber": "9876543210",
              "address": {
                "line1": "12 Test Street",
                "city": "Bengaluru",
                "state": "Karnataka",
                "postalCode": "560001",
                "country": "IN"
              }
            }
            """;

    private static final List<Route> ROUTES = List.of(
            new Route(REGISTER, REGISTRATION_BODY),
            new Route(
                    COMPLETE,
                    """
                    {"verificationChallengeId":"%s"}
                    """.formatted(REFERENCE)
            ),
            new Route(
                    VERIFY,
                    """
                    {"code":"004729"}
                    """
            ),
            new Route(RESEND, null)
    );

    static Stream<Arguments> activationCases() {

        return Stream.of(
                "test,true,true,none,true",
                "local,true,true,none,true",
                "local+test,true,true,none,true",
                "prod,true,true,none,false",
                "test+prod,true,true,none,false",
                "local+prod,true,true,none,false",
                "default,true,true,none,false",
                "test,false,true,none,false",
                "test,unset,true,none,false",
                "test,true,false,none,false",
                "test,true,unset,none,false",
                "test,true,true,framework,false",
                "test,true,true,native,false",
                "test,true,true,unset,false"
        ).flatMap(row -> {

            String[] values = row.split(",");

            return Stream.of(false, true)
                    .map(jwtEnabled ->
                            Arguments.of(
                                    values[0],
                                    values[1],
                                    values[2],
                                    values[3],
                                    Boolean.parseBoolean(values[4]),
                                    jwtEnabled
                            )
                    );
        });
    }

    @ParameterizedTest
    @MethodSource("activationCases")
    void registrationRequiresEveryActivationCondition(
            String profiles,
            String otpEnabled,
            String httpEnabled,
            String forwardingStrategy,
            boolean expectedAccessible,
            boolean jwtEnabled
    ) {

        RegistrationInitiationService initiation =
                mock(RegistrationInitiationService.class);

        RegistrationCompletionService completion =
                mock(RegistrationCompletionService.class);

        OtpChallengeApplicationService challenges =
                mock(OtpChallengeApplicationService.class);

        WebApplicationContextRunner runner =
                new WebApplicationContextRunner()
                        .withUserConfiguration(
                                MvcConfiguration.class,
                                SecurityConfig.class,
                                JwtTestConfiguration.class,
                                ApiAuthenticationEntryPoint.class,
                                ApiAccessDeniedHandler.class,
                                GlobalExceptionHandler.class,
                                RegistrationController.class,
                                OtpChallengeController.class,
                                OtpClientIpResolver.class
                        )
                        .withBean(
                                Clock.class,
                                Clock::systemUTC
                        )
                        .withPropertyValues(
                                "apexbank.auth.jwt.enabled=" + jwtEnabled,
                                "apexbank.auth.jwt.access-signing-key="
                                        + JwtTestConfiguration.ACCESS_KEY,
                                "apexbank.auth.jwt.refresh-signing-key="
                                        + JwtTestConfiguration.REFRESH_KEY
                        )
                        .withBean(
                                JsonMapper.class,
                                () -> JsonMapper.builder().build()
                        )
                        .withBean(
                                RegistrationInitiationService.class,
                                () -> initiation
                        )
                        .withBean(
                                RegistrationCompletionService.class,
                                () -> completion
                        )
                        .withBean(
                                OtpChallengeApplicationService.class,
                                () -> challenges
                        )
                        .withInitializer(context -> {

                            if ("default".equals(profiles)) {

                                context.getEnvironment()
                                        .setActiveProfiles();

                            } else {

                                context.getEnvironment()
                                        .setActiveProfiles(
                                                profiles.split("\\+")
                                        );
                            }
                        });

        runner = property(
                runner,
                "apexbank.auth.otp.enabled",
                otpEnabled
        );

        runner = property(
                runner,
                "apexbank.auth.otp.http-enabled",
                httpEnabled
        );

        runner = property(
                runner,
                "server.forward-headers-strategy",
                forwardingStrategy
        );

        runner.run(context -> {

            assertThat(context).hasNotFailed();

            if (jwtEnabled) {

                assertThat(context)
                        .hasSingleBean(TokenOperations.class)
                        .hasSingleBean(JwtDecoder.class);

            } else {

                assertThat(context)
                        .doesNotHaveBean(TokenOperations.class)
                        .doesNotHaveBean(JwtDecoder.class);
            }

            var securityFilters = context
                    .getBean(FilterChainProxy.class)
                    .getFilters(REGISTER);

            long bearerFilterCount = securityFilters.stream()
                    .filter(
                            BearerTokenAuthenticationFilter.class
                                    ::isInstance
                    )
                    .count();

            assertThat(bearerFilterCount)
                    .isEqualTo(jwtEnabled ? 1L : 0L);

            if ("true".equals(otpEnabled)) {

                assertThat(context)
                        .hasSingleBean(RegistrationController.class)
                        .hasSingleBean(OtpChallengeController.class)
                        .hasSingleBean(OtpClientIpResolver.class);

            } else {

                assertThat(context)
                        .doesNotHaveBean(RegistrationController.class)
                        .doesNotHaveBean(OtpChallengeController.class)
                        .doesNotHaveBean(OtpClientIpResolver.class);
            }

            MockMvc mvc = MockMvcBuilders
                    .webAppContextSetup(context)
                    .addFilters(new TraceIdFilter())
                    .apply(springSecurity())
                    .build();

            if (expectedAccessible) {

                assertAccessible(
                        mvc,
                        initiation,
                        completion,
                        challenges
                );

            } else {

                assertDenied(mvc);

                verifyNoInteractions(
                        initiation,
                        completion,
                        challenges
                );
            }
            if (jwtEnabled) {

                TokenOperations tokens = context.getBean(
                        TokenOperations.class
                );

                if (expectedAccessible) {

                    assertInvalidBearerRejected(mvc);

                    verifyNoMoreInteractions(
                            initiation,
                            completion,
                            challenges
                    );

                } else {

                    assertRealBearerCannotBypassRestrictions(
                            mvc,
                            tokens
                    );

                    verifyNoInteractions(
                            initiation,
                            completion,
                            challenges
                    );
                }
            }
        });
    }

    private static WebApplicationContextRunner property(
            WebApplicationContextRunner runner,
            String name,
            String value
    ) {

        return "unset".equals(value)
                ? runner
                : runner.withPropertyValues(name + "=" + value);
    }

    private static void assertAccessible(
            MockMvc mvc,
            RegistrationInitiationService initiation,
            RegistrationCompletionService completion,
            OtpChallengeApplicationService challenges
    ) throws Exception {

        when(initiation.initiate(any(), eq(IP)))
                .thenReturn(
                        new RegistrationInitiationService.InitiationResponse(
                                "VERIFICATION_REQUIRED",
                                REFERENCE,
                                EXPIRY
                        )
                );

        when(completion.complete(REFERENCE, KEY, IP))
                .thenReturn(
                        new RegistrationCompletionService.CompletionResponse(
                                "REGISTERED"
                        )
                );

        when(challenges.verify(REFERENCE, "004729", IP))
                .thenReturn(
                        new OtpChallengeApplicationService.VerificationResponse(
                                REFERENCE,
                                "REGISTER_CUSTOMER",
                                "VERIFIED",
                                EXPIRY
                        )
                );

        when(challenges.resend(REFERENCE, IP, true, false))
                .thenReturn(
                        new OtpChallengeApplicationService.ResendResponse(
                                REFERENCE,
                                "RESENT",
                                EXPIRY
                        )
                );

        mvc.perform(request(ROUTES.get(0)))
                .andExpect(status().isAccepted())
                .andExpect(handler().handlerType(
                        RegistrationController.class
                ))
                .andExpect(jsonPath("$.status")
                        .value("VERIFICATION_REQUIRED"))
                .andExpect(header().string(
                        "Cache-Control", "no-store"
                ));

        mvc.perform(request(ROUTES.get(1)))
                .andExpect(status().isCreated())
                .andExpect(handler().handlerType(
                        RegistrationController.class
                ))
                .andExpect(jsonPath("$.status")
                        .value("REGISTERED"))
                .andExpect(header().string(
                        "Cache-Control", "no-store"
                ));

        mvc.perform(request(ROUTES.get(2)))
                .andExpect(status().isOk())
                .andExpect(handler().handlerType(
                        OtpChallengeController.class
                ))
                .andExpect(jsonPath("$.status")
                        .value("VERIFIED"))
                .andExpect(header().string(
                        "Cache-Control", "no-store"
                ));

        mvc.perform(request(ROUTES.get(3)))
                .andExpect(status().isOk())
                .andExpect(handler().handlerType(
                        OtpChallengeController.class
                ))
                .andExpect(jsonPath("$.status")
                        .value("RESENT"))
                .andExpect(header().string(
                        "Cache-Control", "no-store"
                ));

        verify(initiation).initiate(any(), eq(IP));

        verify(completion).complete(REFERENCE, KEY, IP);

        verify(challenges).verify(REFERENCE, "004729", IP);

        verify(challenges).resend(REFERENCE, IP, true, false);

        verifyNoMoreInteractions(
                initiation,
                completion,
                challenges
        );
    }

    private static void assertDenied(
            MockMvc mvc
    ) throws Exception {

        for (Route route : ROUTES) {

            var anonymous = mvc.perform(request(route))
                    .andExpect(status().isUnauthorized())
                    .andExpect(content().contentTypeCompatibleWith(
                            MediaType.APPLICATION_JSON
                    ))
                    .andExpect(jsonPath("$.code")
                            .value("AUTHENTICATION_REQUIRED"))
                    .andExpect(jsonPath("$.traceId").value(TRACE))
                    .andExpect(jsonPath("$.fieldErrors").isEmpty())
                    .andExpect(header().string("X-Trace-Id", TRACE))
                    .andExpect(header().string(
                            "Cache-Control",
                            containsString("no-store")
                    ))
                    .andExpect(cookie().doesNotExist("JSESSIONID"))
                    .andReturn();

            assertThat(anonymous.getHandler()).isNull();

            assertThat(
                    anonymous.getRequest().getSession(false)
            ).isNull();

            for (String role : List.of(
                    "CUSTOMER",
                    "MANAGER",
                    "ADMIN"
            )) {

                var authenticated = mvc.perform(
                                request(route)
                                        .with(user("test-user").roles(role))
                        )
                        .andExpect(status().isForbidden())
                        .andExpect(content().contentTypeCompatibleWith(
                                MediaType.APPLICATION_JSON
                        ))
                        .andExpect(jsonPath("$.code")
                                .value("ACCESS_DENIED"))
                        .andExpect(jsonPath("$.traceId").value(TRACE))
                        .andExpect(jsonPath("$.fieldErrors").isEmpty())
                        .andExpect(header().string("X-Trace-Id", TRACE))
                        .andExpect(header().string(
                                "Cache-Control",
                                containsString("no-store")
                        ))
                        .andExpect(cookie().doesNotExist("JSESSIONID"))
                        .andReturn();

                assertThat(authenticated.getHandler()).isNull();
            }
        }
    }

    private static void assertInvalidBearerRejected(
            MockMvc mvc
    ) throws Exception {

        for (Route route : ROUTES) {

            var result = mvc.perform(
                            request(route)
                                    .header(
                                            HttpHeaders.AUTHORIZATION,
                                            "Bearer aaa.bbb.ccc"
                                    )
                    )
                    .andExpect(status().isUnauthorized())
                    .andExpect(
                            jsonPath("$.code")
                                    .value("AUTHENTICATION_REQUIRED")
                    )
                    .andExpect(
                            jsonPath("$.traceId").value(TRACE)
                    )
                    .andExpect(
                            header().string(
                                    HttpHeaders.WWW_AUTHENTICATE,
                                    "Bearer error=\"invalid_token\""
                            )
                    )
                    .andExpect(
                            cookie().doesNotExist("JSESSIONID")
                    )
                    .andReturn();

            assertThat(result.getHandler()).isNull();

            assertThat(
                    result.getRequest().getSession(false)
            ).isNull();
        }
    }

    private static void assertRealBearerCannotBypassRestrictions(
            MockMvc mvc,
            TokenOperations tokens
    ) throws Exception {

        UUID userId = UUID.fromString(
                "550e8400-e29b-41d4-a716-446655440000"
        );

        for (UserRole role : UserRole.values()) {

            String token = tokens.issueAccessToken(
                    userId,
                    role
            ).tokenValue();

            for (Route route : ROUTES) {

                var result = mvc.perform(
                                request(route)
                                        .header(
                                                HttpHeaders.AUTHORIZATION,
                                                "Bearer " + token
                                        )
                        )
                        .andExpect(status().isForbidden())
                        .andExpect(
                                jsonPath("$.code")
                                        .value("ACCESS_DENIED")
                        )
                        .andExpect(
                                jsonPath("$.traceId")
                                        .value(TRACE)
                        )
                        .andExpect(
                                cookie().doesNotExist("JSESSIONID")
                        )
                        .andReturn();

                assertThat(result.getHandler()).isNull();

                assertThat(
                        result.getRequest().getSession(false)
                ).isNull();

                assertThat(
                        result.getResponse()
                                .getContentAsString()
                ).doesNotContain(token);
            }
        }
    }

    private static MockHttpServletRequestBuilder request(
            Route route
    ) {

        MockHttpServletRequestBuilder builder =
                post(route.path())
                        .accept(MediaType.APPLICATION_JSON)
                        .header("X-Trace-Id", TRACE)
                        .with(request -> {

                            request.setRemoteAddr(IP);

                            return request;
                        });

        if (route.body() != null) {

            builder.contentType(MediaType.APPLICATION_JSON)
                    .content(route.body());
        }

        if (COMPLETE.equals(route.path())) {

            builder.header("Idempotency-Key", KEY);
        }

        return builder;
    }

    private record Route(String path, String body) {
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    static class MvcConfiguration {
    }
}
