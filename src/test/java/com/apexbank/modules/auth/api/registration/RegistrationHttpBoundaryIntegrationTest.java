package com.apexbank.modules.auth.api.registration;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService.VerificationResponse;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService.ResendResponse;
import com.apexbank.modules.auth.application.registration.RegistrationInput;
import com.apexbank.modules.auth.application.registration.RegistrationInitiationService;
import com.apexbank.modules.auth.application.registration.RegistrationInitiationService.InitiationResponse;
import com.apexbank.modules.auth.application.registration.RegistrationCompletionService;
import com.apexbank.modules.auth.application.registration.RegistrationCompletionService.CompletionResponse;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.exception.ApexBankException;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import org.mockito.ArgumentCaptor;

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
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.http-enabled=true",
        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "apexbank.upi.bank-suffix=upi-test",
        "server.forward-headers-strategy=none"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import({
        TestcontainersConfiguration.class,
        RegistrationHttpBoundaryIntegrationTest.Infrastructure.class
})
@DirtiesContext(
        classMode = DirtiesContext.ClassMode.AFTER_CLASS
)
class RegistrationHttpBoundaryIntegrationTest {

    private static final String REGISTER =
            "/api/v1/auth/register";

    private static final String COMPLETE =
            "/api/v1/auth/verify-registration";

    private static final String CHALLENGES =
            "/api/v1/auth/challenges";

    private static final UUID REFERENCE =
            UUID.fromString(
                    "8a5c87c9-4eac-4ab0-9d40-328e86a44c92"
            );

    private static final String VERIFY =
            CHALLENGES + "/" + REFERENCE + "/verify";

    private static final String RESEND =
            CHALLENGES + "/" + REFERENCE + "/resend";

    private static final Instant EXPIRES_AT =
            Instant.parse("2026-12-08T10:05:00Z");

    private static final String IP =
            "192.0.2.44";

    private static final String TRACE =
            "registration-http-test-trace";

    private static final String PASSWORD =
            "  boundary-test-password  ";

    private static final String KEY =
            "registration-boundary-test-key";

    private static final String CODE =
            "004729";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JsonMapper jsonMapper;

    @MockitoBean(enforceOverride = true)
    private RegistrationInitiationService initiation;

    @MockitoBean(enforceOverride = true)
    private RegistrationCompletionService completion;

    @MockitoBean(enforceOverride = true)
    private OtpChallengeApplicationService challenges;

    // -------------------------------------------------------
    // Public route contracts
    // -------------------------------------------------------

    @Test
    void anonymousRegistrationReturnsOnlyChallengeMetadata()
            throws Exception {

        when(initiation.initiate(
                any(RegistrationInput.class),
                eq(IP)
        )).thenReturn(
                new InitiationResponse(
                        "VERIFICATION_REQUIRED",
                        REFERENCE,
                        EXPIRES_AT
                )
        );

        MvcResult result = mvc.perform(
                        jsonPost(REGISTER, registrationBody())
                )
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status")
                        .value("VERIFICATION_REQUIRED"))
                .andExpect(jsonPath("$.challengeId")
                        .value(REFERENCE.toString()))
                .andExpect(jsonPath("$.expiresAt")
                        .value(EXPIRES_AT.toString()))
                .andReturn();

        assertSafeResponse(result);

        assertThat(responseJson(result).size())
                .isEqualTo(3);

        ArgumentCaptor<RegistrationInput> captor =
                ArgumentCaptor.forClass(
                        RegistrationInput.class
                );

        verify(initiation).initiate(
                captor.capture(),
                eq(IP)
        );

        RegistrationInput input =
                captor.getValue();

        assertThat(input.loginId())
                .isEqualTo("boundary-customer");

        assertThat(input.password())
                .isEqualTo(PASSWORD);

        assertThat(input.profile().fullName())
                .isEqualTo("Boundary Customer");

        assertThat(input.profile().dateOfBirth())
                .isEqualTo(LocalDate.of(2000, 1, 15));

        assertThat(input.profile().email())
                .isEqualTo("boundary@example.com");

        assertThat(input.profile().phoneNumber())
                .isEqualTo("9876543210");

        assertThat(input.profile().nickname())
                .isNull();

        assertThat(input.profile().address().line1())
                .isEqualTo("12 Test Street");

        assertThat(input.profile().address().line2())
                .isNull();

        assertThat(input.profile().address().city())
                .isEqualTo("Bengaluru");

        assertThat(input.profile().address().state())
                .isEqualTo("Karnataka");

        assertThat(input.profile().address().postalCode())
                .isEqualTo("560001");

        assertThat(input.profile().address().country())
                .isEqualTo("IN");

        verifyNoMoreInteractions(initiation);
        verifyNoInteractions(completion, challenges);
    }

    @Test
    void anonymousVerificationPreservesLeadingZeroes()
            throws Exception {

        when(challenges.verify(
                REFERENCE,
                CODE,
                IP
        )).thenReturn(
                new VerificationResponse(
                        REFERENCE,
                        "REGISTER_CUSTOMER",
                        "VERIFIED",
                        EXPIRES_AT
                )
        );

        MvcResult result = mvc.perform(
                        jsonPost(
                                VERIFY,
                                """
                                {"code":"004729"}
                                """
                        )
                )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.challengeId")
                        .value(REFERENCE.toString()))
                .andExpect(jsonPath("$.purpose")
                        .value("REGISTER_CUSTOMER"))
                .andExpect(jsonPath("$.status")
                        .value("VERIFIED"))
                .andExpect(jsonPath("$.expiresAt")
                        .value(EXPIRES_AT.toString()))
                .andReturn();

        assertSafeResponse(result);

        assertThat(responseJson(result).size())
                .isEqualTo(4);

        verify(challenges).verify(
                REFERENCE,
                CODE,
                IP
        );

        verifyNoMoreInteractions(challenges);
        verifyNoInteractions(initiation, completion);
    }

    @Test
    void anonymousBodylessResendReturnsOnlyMetadata()
            throws Exception {

        when(challenges.resend(
                REFERENCE,
                IP,
                true,
                false
        )).thenReturn(
                new ResendResponse(
                        REFERENCE,
                        "RESENT",
                        EXPIRES_AT
                )
        );

        MvcResult result = mvc.perform(
                        request(post(RESEND))
                )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.challengeId")
                        .value(REFERENCE.toString()))
                .andExpect(jsonPath("$.status")
                        .value("RESENT"))
                .andExpect(jsonPath("$.expiresAt")
                        .value(EXPIRES_AT.toString()))
                .andReturn();

        assertSafeResponse(result);

        assertThat(responseJson(result).size())
                .isEqualTo(3);

        verify(challenges).resend(
                REFERENCE,
                IP,
                true,
                false
        );

        verifyNoMoreInteractions(challenges);
        verifyNoInteractions(initiation, completion);
    }

    @Test
    void anonymousCompletionReturnsOnlyRegisteredStatus()
            throws Exception {

        when(completion.complete(
                REFERENCE,
                KEY,
                IP
        )).thenReturn(
                new CompletionResponse("REGISTERED")
        );

        MvcResult result = mvc.perform(
                        jsonPost(COMPLETE, completionBody())
                                .header("Idempotency-Key", KEY)
                )
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status")
                        .value("REGISTERED"))
                .andReturn();

        assertSafeResponse(result);

        assertThat(responseJson(result).size())
                .isEqualTo(1);

        verify(completion).complete(
                REFERENCE,
                KEY,
                IP
        );

        verifyNoMoreInteractions(completion);
        verifyNoInteractions(initiation, challenges);
    }

    // -------------------------------------------------------
    // Required bodies and malformed JSON
    // -------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            " ",
            "{",
            "null",
            "[]",
            "42",
            "\"invalid\""
    })
    void rejectsMissingOrMalformedRegistrationBodies(
            String body
    ) throws Exception {

        assertError(
                mvc.perform(jsonPost(REGISTER, body)),
                400,
                "MALFORMED_REQUEST_BODY"
        );

        assertNoApplicationCalls();
    }

    @ParameterizedTest
    @MethodSource("duplicateOrTrailingRegistrationBodies")
    void rejectsDuplicateFieldsAndTrailingJson(
            String body
    ) throws Exception {

        assertError(
                mvc.perform(jsonPost(REGISTER, body)),
                400,
                "MALFORMED_REQUEST_BODY"
        );

        assertNoApplicationCalls();
    }

    private static Stream<String>
    duplicateOrTrailingRegistrationBodies() {

        return Stream.of(

                registrationBody().replace(
                        "\"loginId\": \"boundary-customer\",",
                        """
                        "loginId": "first",
                        "loginId": "second",
                        """
                ),

                registrationBody().replace(
                        "\"password\": \"" + PASSWORD + "\",",
                        """
                        "password": "first-password-value",
                        "password": "second-password-value",
                        """
                ),

                registrationBody().replace(
                        "\"city\": \"Bengaluru\",",
                        """
                        "city": "Bengaluru",
                        "city": "Mumbai",
                        """
                ),

                registrationBody() + "{}",

                registrationBody() + "true",

                registrationBody() + "invalid-trailing-content"
        );
    }

    // -------------------------------------------------------
    // Registration field types and required values
    // -------------------------------------------------------

    @ParameterizedTest
    @MethodSource("invalidRegistrationFields")
    void rejectsInvalidRegistrationFieldRepresentations(
            String body
    ) throws Exception {

        assertError(
                mvc.perform(jsonPost(REGISTER, body)),
                400,
                "VALIDATION_FAILED"
        );

        assertNoApplicationCalls();
    }

    private static Stream<String> invalidRegistrationFields() {

        return Stream.of(

                "{}",

                registrationBody().replace(
                        "\"boundary-customer\"",
                        "123"
                ),

                registrationBody().replace(
                        "\"" + PASSWORD + "\"",
                        "123456789012"
                ),

                registrationBody().replace(
                        "\"" + PASSWORD + "\"",
                        "null"
                ),

                registrationBody().replace(
                        "\"" + PASSWORD + "\"",
                        "true"
                ),

                registrationBody().replace(
                        "\"" + PASSWORD + "\"",
                        "[\"password\"]"
                ),

                registrationBody().replace(
                        "\"Boundary Customer\"",
                        "{}"
                ),

                registrationBody().replace(
                        "\"2000-01-15\"",
                        "20000115"
                ),

                registrationBody().replace(
                        "\"2000-01-15\"",
                        "\"2000-02-30\""
                ),

                registrationBody().replace(
                        "\"2000-01-15\"",
                        "\"15/01/2000\""
                ),

                registrationBody().replace(
                        "\"boundary@example.com\"",
                        "false"
                ),

                registrationBody().replace(
                        "\"9876543210\"",
                        "9876543210"
                ),

                registrationBody().replace(
                        "\"560001\"",
                        "560001"
                ),

                registrationBody().replace(
                        "\"Bengaluru\"",
                        "\"\""
                ),

                registrationBody().replace(
                        "\"nickname\": null",
                        "\"nickname\": 123"
                ),

                registrationBody().replace(
                        "\"line2\": null",
                        "\"line2\": false"
                ),

                """
                {
                    "loginId": "boundary-customer",
                    "password": "boundary-test-password",
                    "fullName": "Boundary Customer",
                    "dateOfBirth": "2000-01-15",
                    "email": "boundary@example.com",
                    "phoneNumber": "9876543210",
                    "address": null
                }
                """
        );
    }

    @Test
    void rejectsWrongAddressContainerType()
            throws Exception {

        String body = """
                {
                    "loginId": "boundary-customer",
                    "password": "boundary-test-password",
                    "fullName": "Boundary Customer",
                    "dateOfBirth": "2000-01-15",
                    "email": "boundary@example.com",
                    "phoneNumber": "9876543210",
                    "address": []
                }
                """;

        assertError(
                mvc.perform(jsonPost(REGISTER, body)),
                400,
                "MALFORMED_REQUEST_BODY"
        );

        assertNoApplicationCalls();
    }

    // -------------------------------------------------------
    // OTP verification request boundary
    // -------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"code\":null}",
            "{\"code\":4729}",
            "{\"code\":true}",
            "{\"code\":[]}",
            "{\"code\":{}}"
    })
    void rejectsMissingAndNonStringOtpCodes(
            String body
    ) throws Exception {

        assertError(
                mvc.perform(jsonPost(VERIFY, body)),
                400,
                "VALIDATION_FAILED"
        );

        assertNoApplicationCalls();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "{",
            "{\"code\":\"004729\",\"code\":\"123456\"}",
            "{\"code\":\"004729\"} {}"
    })
    void rejectsMalformedOtpVerificationBodies(
            String body
    ) throws Exception {

        assertError(
                mvc.perform(jsonPost(VERIFY, body)),
                400,
                "MALFORMED_REQUEST_BODY"
        );

        assertNoApplicationCalls();
    }

    // -------------------------------------------------------
    // Challenge identifier validation
    // -------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
            "invalid-uuid",
            "1-1-1-1-1",
            "12345678-1234-1234-1234",
            "8a5c87c9-4eac-4ab0-9d40-328e86a44c9g"
    })
    void rejectsMalformedChallengePathIdentifiers(
            String reference
    ) throws Exception {

        assertError(
                mvc.perform(
                        jsonPost(
                                CHALLENGES + "/"
                                        + reference + "/verify",
                                "{\"code\":\"004729\"}"
                        )
                ),
                400,
                "VALIDATION_FAILED"
        );

        assertError(
                mvc.perform(
                        request(
                                post(
                                        CHALLENGES + "/"
                                                + reference + "/resend"
                                )
                        )
                ),
                400,
                "VALIDATION_FAILED"
        );

        assertNoApplicationCalls();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"verificationChallengeId\":null}",
            "{\"verificationChallengeId\":42}",
            "{\"verificationChallengeId\":true}",
            "{\"verificationChallengeId\":[]}",
            "{\"verificationChallengeId\":{}}",
            "{\"verificationChallengeId\":\"\"}",
            "{\"verificationChallengeId\":\"1-1-1-1-1\"}",
            "{\"verificationChallengeId\":\"invalid-uuid\"}"
    })
    void rejectsInvalidCompletionReferences(
            String body
    ) throws Exception {

        assertError(
                mvc.perform(
                        jsonPost(COMPLETE, body)
                                .header("Idempotency-Key", KEY)
                ),
                400,
                "VALIDATION_FAILED"
        );

        assertNoApplicationCalls();
    }

    @Test
    void rejectsDuplicateCompletionReference()
            throws Exception {

        String body = """
                {
                    "verificationChallengeId": "%s",
                    "verificationChallengeId": "%s"
                }
                """.formatted(
                REFERENCE,
                UUID.randomUUID()
        );

        assertError(
                mvc.perform(
                        jsonPost(COMPLETE, body)
                                .header("Idempotency-Key", KEY)
                ),
                400,
                "MALFORMED_REQUEST_BODY"
        );

        assertNoApplicationCalls();
    }

    // -------------------------------------------------------
    // Idempotency header boundary
    // -------------------------------------------------------

    @Test
    void rejectsMissingIdempotencyKey()
            throws Exception {

        assertError(
                mvc.perform(
                        jsonPost(COMPLETE, completionBody())
                ),
                400,
                "VALIDATION_FAILED"
        );

        assertNoApplicationCalls();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            " ",
            "contains spaces",
            "invalid/key",
            "invalid:key",
            "invalid,key",
            " invalid",
            "invalid ",
            "invalid@key",
            "नमस्ते"
    })
    void rejectsMalformedIdempotencyKeys(
            String key
    ) throws Exception {

        assertError(
                mvc.perform(
                        jsonPost(COMPLETE, completionBody())
                                .header("Idempotency-Key", key)
                ),
                400,
                "VALIDATION_FAILED"
        );

        assertNoApplicationCalls();
    }

    @Test
    void rejectsIdempotencyKeyLongerThan128Characters()
            throws Exception {

        assertError(
                mvc.perform(
                        jsonPost(COMPLETE, completionBody())
                                .header(
                                        "Idempotency-Key",
                                        "a".repeat(129)
                                )
                ),
                400,
                "VALIDATION_FAILED"
        );

        assertNoApplicationCalls();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "registration-boundary-test-key",
            "different-key"
    })
    void rejectsDuplicateIdempotencyHeaderValues(
            String second
    ) throws Exception {

        assertError(
                mvc.perform(
                        jsonPost(COMPLETE, completionBody())
                                .header(
                                        "Idempotency-Key",
                                        KEY,
                                        second
                                )
                ),
                400,
                "VALIDATION_FAILED"
        );

        assertNoApplicationCalls();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 128})
    void acceptsIdempotencyKeyLengthBoundaries(
            int length
    ) throws Exception {

        String key = "a".repeat(length);

        when(completion.complete(
                REFERENCE,
                key,
                IP
        )).thenReturn(
                new CompletionResponse("REGISTERED")
        );

        MvcResult result = mvc.perform(
                        jsonPost(COMPLETE, completionBody())
                                .header("Idempotency-Key", key)
                )
                .andExpect(status().isCreated())
                .andReturn();

        assertSafeResponse(result);

        verify(completion).complete(
                REFERENCE,
                key,
                IP
        );

        verifyNoMoreInteractions(completion);
        verifyNoInteractions(initiation, challenges);
    }

    // -------------------------------------------------------
    // Media type and unexpected request bodies
    // -------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
            "text/plain",
            "application/xml",
            "application/x-www-form-urlencoded"
    })
    void rejectsUnsupportedRequestMediaTypes(
            String mediaType
    ) throws Exception {

        for (String endpoint :
                List.of(REGISTER, VERIFY, COMPLETE)) {

            assertError(
                    mvc.perform(
                            request(
                                    post(endpoint)
                                            .contentType(mediaType)
                                            .content("{}")
                            )
                    ),
                    415,
                    "UNSUPPORTED_MEDIA_TYPE"
            );
        }

        assertNoApplicationCalls();
    }

    @Test
    void rejectsJsonBodyWithoutContentType()
            throws Exception {

        assertError(
                mvc.perform(
                        request(
                                post(REGISTER)
                                        .content(registrationBody())
                        )
                ),
                415,
                "UNSUPPORTED_MEDIA_TYPE"
        );

        assertNoApplicationCalls();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{",
            "null",
            " ",
            "unexpected resend body"
    })
    void rejectsNonEmptyResendBodies(
            String body
    ) throws Exception {

        assertError(
                mvc.perform(
                        jsonPost(RESEND, body)
                ),
                400,
                "VALIDATION_FAILED"
        );

        assertNoApplicationCalls();
    }

    // -------------------------------------------------------
    // Narrow public authorization
    // -------------------------------------------------------

    @Test
    void registrationRoutesRejectUnsupportedMethods()
            throws Exception {

        for (String endpoint :
                List.of(REGISTER, VERIFY, RESEND, COMPLETE)) {

            assertError(
                    mvc.perform(request(get(endpoint))),
                    401,
                    "AUTHENTICATION_REQUIRED"
            );

            assertError(
                    mvc.perform(
                            request(
                                    put(endpoint)
                                            .with(
                                                    user("customer-test")
                                                            .roles("CUSTOMER")
                                            )
                            )
                    ),
                    403,
                    "ACCESS_DENIED"
            );
        }

        assertNoApplicationCalls();
    }

    @Test
    void doesNotExposeOtherAuthOrChallengeOperations()
            throws Exception {

        for (String endpoint : List.of(
                "/api/v1/auth/login",
                "/api/v1/auth/refresh",
                "/api/v1/auth/forgot-password",
                "/api/v1/auth/reset-password",
                CHALLENGES + "/" + REFERENCE + "/consume",
                CHALLENGES + "/" + REFERENCE + "/extra/verify"
        )) {

            assertError(
                    mvc.perform(request(post(endpoint))),
                    401,
                    "AUTHENTICATION_REQUIRED"
            );
        }

        for (String role :
                List.of("CUSTOMER", "MANAGER", "ADMIN")) {

            assertError(
                    mvc.perform(
                            request(
                                    post(
                                            CHALLENGES + "/"
                                                    + REFERENCE
                                                    + "/consume"
                                    )
                                            .with(
                                                    user("role-test")
                                                            .roles(role)
                                            )
                            )
                    ),
                    403,
                    "ACCESS_DENIED"
            );
        }

        assertNoApplicationCalls();
    }

    // -------------------------------------------------------
    // Transport IP and header safety
    // -------------------------------------------------------

    @Test
    void forwardedHeadersCannotReplaceTransportAddress()
            throws Exception {

        when(initiation.initiate(
                any(RegistrationInput.class),
                eq(IP)
        )).thenReturn(
                new InitiationResponse(
                        "VERIFICATION_REQUIRED",
                        REFERENCE,
                        EXPIRES_AT
                )
        );

        MvcResult result = mvc.perform(
                        jsonPost(REGISTER, registrationBody())
                                .header(
                                        "X-Forwarded-For",
                                        "203.0.113.100"
                                )
                                .header(
                                        "Forwarded",
                                        "for=203.0.113.101"
                                )
                                .header(
                                        "X-Real-IP",
                                        "203.0.113.102"
                                )
                                .param(
                                        "clientIp",
                                        "203.0.113.103"
                                )
                )
                .andExpect(status().isAccepted())
                .andReturn();

        assertSafeResponse(result);

        verify(initiation).initiate(
                any(RegistrationInput.class),
                eq(IP)
        );

        verifyNoMoreInteractions(initiation);
        verifyNoInteractions(completion, challenges);
    }

    @Test
    void rejectsAmbiguousTraceHeadersAndGeneratesSafeTrace()
            throws Exception {

        MvcResult result = mvc.perform(
                        jsonPost(REGISTER, registrationBody())
                                .header(
                                        "X-Trace-Id",
                                        "second-trace-value"
                                )
                )
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("VALIDATION_FAILED"))
                .andReturn();

        String generatedTrace =
                result.getResponse().getHeader("X-Trace-Id");

        assertThat(generatedTrace)
                .isNotEqualTo(TRACE)
                .isNotEqualTo("second-trace-value")
                .matches("[a-f0-9-]{36}");

        assertThat(
                responseJson(result)
                        .get("traceId")
                        .stringValue()
        ).isEqualTo(generatedTrace);

        assertThat(
                result.getResponse()
                        .getHeader(HttpHeaders.CACHE_CONTROL)
        ).contains("no-store");

        assertNoApplicationCalls();
    }

    @Test
    void rejectsDuplicateAuthorizationHeaders()
            throws Exception {

        assertError(
                mvc.perform(
                        jsonPost(REGISTER, registrationBody())
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer first-test-value",
                                        "Bearer second-test-value"
                                )
                ),
                400,
                "VALIDATION_FAILED"
        );

        assertNoApplicationCalls();
    }

    // -------------------------------------------------------
    // Safe exception responses
    // -------------------------------------------------------

    @Test
    void mapsRateLimitRejectionTo429()
            throws Exception {

        when(initiation.initiate(
                any(RegistrationInput.class),
                eq(IP)
        )).thenThrow(
                new ApexBankException(
                        "RATE_LIMIT_EXCEEDED",
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Rate limit exceeded."
                )
        );

        assertError(
                mvc.perform(
                        jsonPost(REGISTER, registrationBody())
                ),
                429,
                "RATE_LIMIT_EXCEEDED"
        );

        verify(initiation).initiate(
                any(RegistrationInput.class),
                eq(IP)
        );

        verifyNoMoreInteractions(initiation);
        verifyNoInteractions(completion, challenges);
    }

    @Test
    void mapsEmailFailureThroughExistingExceptionHierarchy()
            throws Exception {

        when(initiation.initiate(
                any(RegistrationInput.class),
                eq(IP)
        )).thenThrow(new EmailDeliveryException());

        MvcResult result = assertError(
                mvc.perform(
                        jsonPost(REGISTER, registrationBody())
                ),
                503,
                "EMAIL_DELIVERY_UNAVAILABLE"
        );

        assertThat(
                responseJson(result)
                        .get("message")
                        .stringValue()
        ).isEqualTo("Email submission failed.");

        verify(initiation).initiate(
                any(RegistrationInput.class),
                eq(IP)
        );

        verifyNoMoreInteractions(initiation);
        verifyNoInteractions(completion, challenges);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void unexpectedFailuresDoNotLeakSensitiveRequestData(
            CapturedOutput output
    ) throws Exception {

        String privateDiagnostic =
                "private-provider-diagnostic-test-secret";

        when(initiation.initiate(
                any(RegistrationInput.class),
                eq(IP)
        )).thenThrow(
                new IllegalStateException(privateDiagnostic)
        );

        MvcResult result = assertError(
                mvc.perform(
                        jsonPost(REGISTER, registrationBody())
                ),
                500,
                "INTERNAL_SERVER_ERROR"
        );

        assertThat(result.getResponse().getContentAsString())
                .doesNotContain(
                        privateDiagnostic,
                        PASSWORD,
                        "boundary@example.com",
                        "9876543210",
                        "Boundary Customer",
                        "12 Test Street"
                );

        assertThat(output.getAll())
                .contains(
                        "HTTP_REQUEST_COMPLETED",
                        "INTERNAL_SERVER_ERROR",
                        TRACE,
                        "java.lang.IllegalStateException"
                )
                .doesNotContain(
                        privateDiagnostic,
                        PASSWORD,
                        "boundary@example.com",
                        "9876543210",
                        "Boundary Customer",
                        "12 Test Street"
                );

        verify(initiation).initiate(
                any(RegistrationInput.class),
                eq(IP)
        );

        verifyNoMoreInteractions(initiation);
        verifyNoInteractions(completion, challenges);
    }

    // -------------------------------------------------------
    // Request and assertion helpers
    // -------------------------------------------------------

    private static MockHttpServletRequestBuilder request(
            MockHttpServletRequestBuilder builder
    ) {

        return builder
                .accept(MediaType.APPLICATION_JSON)
                .header("X-Trace-Id", TRACE)
                .with(request -> {

                    request.setRemoteAddr(IP);

                    return request;
                });
    }

    private static MockHttpServletRequestBuilder jsonPost(
            String endpoint,
            String body
    ) {

        return request(
                post(endpoint)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
        );
    }

    private static String registrationBody() {

        return """
                {
                    "loginId": "boundary-customer",
                    "password": "%s",
                    "fullName": "Boundary Customer",
                    "dateOfBirth": "2000-01-15",
                    "email": "boundary@example.com",
                    "phoneNumber": "9876543210",
                    "address": {
                        "line1": "12 Test Street",
                        "line2": null,
                        "city": "Bengaluru",
                        "state": "Karnataka",
                        "postalCode": "560001",
                        "country": "IN"
                    },
                    "nickname": null
                }
                """.formatted(PASSWORD);
    }

    private static String completionBody() {

        return """
                {"verificationChallengeId":"%s"}
                """.formatted(REFERENCE);
    }

    private JsonNode responseJson(MvcResult result)
            throws Exception {

        return jsonMapper.readTree(
                result.getResponse().getContentAsString()
        );
    }

    private MvcResult assertError(
            ResultActions actions,
            int httpStatus,
            String errorCode
    ) throws Exception {

        MvcResult result = actions
                .andExpect(status().is(httpStatus))
                .andExpect(jsonPath("$.code")
                        .value(errorCode))
                .andExpect(jsonPath("$.message").isString())
                .andExpect(jsonPath("$.fieldErrors").isArray())
                .andExpect(jsonPath("$.traceId").value(TRACE))
                .andExpect(header().string(
                        HttpHeaders.CACHE_CONTROL,
                        containsString("no-store")
                ))
                .andReturn();

        assertSafeResponse(result);

        assertThat(responseJson(result).size())
                .isEqualTo(5);

        return result;
    }

    private void assertSafeResponse(
            MvcResult result
    ) {

        var response = result.getResponse();

        assertThat(response.getContentType())
                .startsWith(MediaType.APPLICATION_JSON_VALUE);

        assertThat(response.getHeader("X-Trace-Id"))
                .isEqualTo(TRACE);

        assertThat(
                response.getHeader(HttpHeaders.CACHE_CONTROL)
        ).contains("no-store");

        assertThat(response.getCookie("JSESSIONID"))
                .isNull();

        assertThat(result.getRequest().getSession(false))
                .isNull();

        assertThat(response.getHeader(HttpHeaders.AUTHORIZATION))
                .isNull();
    }

    private void assertNoApplicationCalls() {

        verifyNoInteractions(
                initiation,
                completion,
                challenges
        );
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Infrastructure {

        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> redisContainer() {

            return new GenericContainer<>(
                    DockerImageName.parse("redis:7.4-alpine")
            ).withExposedPorts(6379);
        }
    }
}
