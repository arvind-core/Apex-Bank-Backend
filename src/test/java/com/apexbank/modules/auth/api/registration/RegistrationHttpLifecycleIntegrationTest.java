package com.apexbank.modules.auth.api.registration;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.cleanup.AuthenticationDataCleanup;
import com.apexbank.modules.auth.application.otp.EmployeeRecoveryChallengeFixture;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.redis.RedisStringStore;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;

import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.Map;
import java.net.InetAddress;
import java.net.ServerSocket;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.EnumSource;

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
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@SpringBootTest(properties = {
        "apexbank.customer.profile.http-enabled=true",
        "apexbank.auth.jwt.enabled=true",
        "apexbank.auth.jwt.access-signing-key=AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=",
        "apexbank.auth.jwt.refresh-signing-key=QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVpbXF1eX2A=",
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.http-enabled=true",
        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "apexbank.auth.registration.initial-marketing-email-enabled=false",
        "apexbank.auth.registration.initial-non-critical-telegram-enabled=true",
        "apexbank.auth.registration.idempotency-retention=10m",
        "apexbank.upi.bank-suffix=upi-test",
        "server.forward-headers-strategy=none",
        "spring.datasource.hikari.maximum-pool-size=5"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import({
        TestcontainersConfiguration.class,
        RegistrationHttpLifecycleIntegrationTest.Infrastructure.class
})
@DirtiesContext(
        classMode = DirtiesContext.ClassMode.AFTER_CLASS
)
@ExtendWith(OutputCaptureExtension.class)
class RegistrationHttpLifecycleIntegrationTest {

    private static final String REGISTER =
            "/api/v1/auth/register";

    private static final String COMPLETE =
            "/api/v1/auth/verify-registration";

    private static final String CHALLENGES =
            "/api/v1/auth/challenges";

    private static final Instant NOW =
            Instant.parse("2026-12-08T10:00:00Z");

    private static final String IP = "192.0.2.44";

    private static final String TRACE =
            "registration-lifecycle-test";

    private static final String PASSWORD =
            "  cafe\u0301 registration 🔒  ";

    private static final String CODE = "004729";

    private static final String REPLACEMENT = "835162";

    private static final String KEY =
            "registration-lifecycle-test-key";

    private static final int INITIAL_SCORE = 47;

    private static final AtomicInteger SEQUENCE =
            new AtomicInteger(10000);

    private static final List<String> BUSINESS_TABLES =
            List.of(
                    "user_account",
                    "customer",
                    "customer_preferences",
                    "trust_score",
                    "trust_score_history",
                    "upi",
                    "idempotency_record"
            );

    @Container
    static final GenericContainer<?> MAILPIT =
            new GenericContainer<>(
                    DockerImageName.parse(
                            "axllent/mailpit:v1.33.1"
                    )
            )
                    .withExposedPorts(1025, 8025)
                    .waitingFor(
                            Wait.forHttp("/readyz")
                                    .forPort(8025)
                                    .forStatusCode(200)
                    )
                    .withStartupTimeout(
                            Duration.ofSeconds(60)
                    );

    @DynamicPropertySource
    static void smtpProperties(
            DynamicPropertyRegistry registry
    ) {

        registry.add(
                "spring.mail.host",
                MAILPIT::getHost
        );

        registry.add(
                "spring.mail.port",
                () -> MAILPIT.getMappedPort(1025)
        );
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private OtpChallengeRepository otpRepository;

    @Autowired
    private UserAccountRepository users;

    @Autowired
    private HmacOtpCodeHasher hasher;

    @Autowired
    private RedisStringStore redisStringStore;

    @Autowired
    private GenericContainer<?> redisContainer;

    @Autowired
    private TestClock clock;

    @Autowired
    private AuthenticationDataCleanup authenticationCleanup;

    @Autowired
    private JavaMailSender javaMailSender;

    @MockitoSpyBean
    private SecureRandomOtpGenerator generator;

    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    @MockitoSpyBean
    private EmailSender emailSender;

    @BeforeEach
    void setUp() throws Exception {

        clock.set(NOW);

        var flush = redisContainer.execInContainer(
                "redis-cli",
                "FLUSHDB"
        );

        assertThat(flush.getExitCode()).isZero();

        jdbc.sql("""
                INSERT INTO bank_configuration (
                    id,
                    otp_length,
                    otp_validity_seconds,
                    otp_max_attempts,
                    otp_consumption_seconds,
                    otp_resend_cooldown_seconds,
                    initial_trust_score,
                    created_at,
                    updated_at
                ) VALUES (
                    1, 6, 300, 3, 120, 60,
                    :score,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """)
                .param("score", INITIAL_SCORE)
                .update();

        doReturn(CODE, REPLACEMENT)
                .when(generator).generate(6);
    }

    @AfterEach
    void removePolicy() {

        jdbc.sql("""
                DELETE FROM bank_configuration
                WHERE id = 1
                """).update();
    }

    // -------------------------------------------------------
    // Complete anonymous registration lifecycle
    // -------------------------------------------------------

    @Test
    void completesRegistrationThroughRealInfrastructureAndReplays(
            CapturedOutput output, @Autowired TokenOperations tokens
    ) throws Exception {

        CustomerFixture customer = customer();

        List<Long> before = businessCounts();

        long initialChallenges = count("otp_challenge");

        // 1. Initiate registration.

        UUID reference = initiate(
                customer,
                PASSWORD
        );

        assertThat(count("otp_challenge"))
                .isEqualTo(initialChallenges + 1);

        assertThat(businessCounts())
                .isEqualTo(before);

        OtpChallenge pending = reload(reference);

        assertThat(pending.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(pending.getPurpose())
                .isEqualTo(OtpPurpose.REGISTER_CUSTOMER);

        assertThat(pending.getUserAccount()).isNull();

        assertThat(pending.getTargetEmail())
                .isEqualTo(customer.email());

        assertThat(pending.getVerifiedAt()).isNull();

        assertThat(pending.getConsumedAt()).isNull();

        assertThat(pending.getIdempotencyKey()).isNull();

        assertThat(pending.getExpiresAt())
                .isEqualTo(NOW.plusSeconds(300));

        assertThat(pending.getCodeHash())
                .isEqualTo(
                        hasher.hash(
                                reference,
                                OtpPurpose.REGISTER_CUSTOMER,
                                CODE
                        )
                )
                .isNotEqualTo(CODE);

        assertThat(pending.getContextPayload())
                .isNotNull();

        String storedHash = (String) pending
                .getContextPayload()
                .get("passwordHash");

        assertThat(storedHash)
                .startsWith("$argon2id$")
                .isNotEqualTo(PASSWORD);

        assertThat(passwordEncoder.matches(
                PASSWORD,
                storedHash
        )).isTrue();

        assertThat(passwordEncoder.matches(
                PASSWORD.trim(),
                storedHash
        )).isFalse();

        assertThat(passwordEncoder.matches(
                Normalizer.normalize(
                        PASSWORD,
                        Normalizer.Form.NFC
                ),
                storedHash
        )).isFalse();

        verify(passwordEncoder, times(1))
                .encode(PASSWORD);

        assertCached(pending);

        assertMailpitMessage(
                customer.email(),
                CODE,
                REPLACEMENT
        );

        verify(emailSender, times(1))
                .send(
                        eq(customer.email()),
                        anyString(),
                        anyString()
                );

        // 2. Completion must not succeed before verification.

        Snapshot pendingSnapshot = snapshot();

        assertError(
                complete(reference, KEY),
                400,
                "INVALID_CHALLENGE"
        );

        assertThat(snapshot())
                .isEqualTo(pendingSnapshot);

        assertThat(reload(reference).getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        // 3. Resend during cooldown must not issue a new code.

        clock.advance(Duration.ofSeconds(30));

        clearInvocations(
                generator,
                emailSender,
                passwordEncoder
        );

        assertResendResponse(
                reference,
                pending.getExpiresAt()
        );

        OtpChallenge reused = reload(reference);

        assertThat(reused.getCodeHash())
                .isEqualTo(pending.getCodeHash());

        assertThat(reused.getLastCodeIssuedAt())
                .isEqualTo(pending.getLastCodeIssuedAt());

        assertThat(reused.getContextPayload())
                .isEqualTo(pending.getContextPayload());

        assertThat(snapshot())
                .isEqualTo(pendingSnapshot);

        verifyNoInteractions(
                generator,
                emailSender,
                passwordEncoder
        );

        assertCached(reused);

        // 4. Resend at the cooldown boundary rotates the OTP.

        clock.advance(Duration.ofSeconds(30));

        assertResendResponse(
                reference,
                pending.getExpiresAt()
        );

        OtpChallenge rotated = reload(reference);

        assertThat(rotated.getCodeHash())
                .isEqualTo(
                        hasher.hash(
                                reference,
                                OtpPurpose.REGISTER_CUSTOMER,
                                REPLACEMENT
                        )
                )
                .isNotEqualTo(pending.getCodeHash());

        assertThat(rotated.getLastCodeIssuedAt())
                .isEqualTo(NOW.plusSeconds(60));

        assertThat(rotated.getExpiresAt())
                .isEqualTo(pending.getExpiresAt());

        assertThat(rotated.getContextPayload())
                .isEqualTo(pending.getContextPayload());

        assertThat(rotated.getRequestFingerprint())
                .isEqualTo(pending.getRequestFingerprint());

        assertThat(businessCounts())
                .isEqualTo(before);

        assertThat(count("otp_challenge"))
                .isEqualTo(initialChallenges + 1);

        assertCached(rotated);

        assertMailpitMessage(
                customer.email(),
                REPLACEMENT,
                CODE
        );

        verify(generator, times(1)).generate(6);

        verify(emailSender, times(1))
                .send(
                        eq(customer.email()),
                        anyString(),
                        anyString()
                );

        verifyNoInteractions(passwordEncoder);

        clearInvocations(
                generator,
                emailSender,
                passwordEncoder
        );

        // 5. The replaced OTP must be rejected.

        assertError(
                verifyCode(reference, CODE),
                400,
                "INVALID_OTP"
        );

        assertThat(reload(reference).getAttemptCount())
                .isEqualTo(1);

        assertThat(reload(reference).getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        // 6. Verify the replacement OTP.

        MvcResult verification = verifyCode(
                reference,
                REPLACEMENT
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.challengeId")
                        .value(reference.toString()))
                .andExpect(jsonPath("$.purpose")
                        .value("REGISTER_CUSTOMER"))
                .andExpect(jsonPath("$.status")
                        .value("VERIFIED"))
                .andExpect(jsonPath("$.expiresAt")
                        .value(
                                clock.instant()
                                        .plusSeconds(120)
                                        .toString()
                        ))
                .andReturn();

        assertSafeResponse(verification, 6);
        assertThat(responseJson(verification).path("consumptionExpiresAt")).isEqualTo(responseJson(verification).path("expiresAt"));
        assertThat(responseJson(verification).path("resendAvailableAt").isMissingNode()).isTrue();

        OtpChallenge verified = reload(reference);

        assertThat(verified.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(verified.getAttemptCount())
                .isEqualTo(1);

        assertThat(verified.getVerifiedAt())
                .isEqualTo(clock.instant());

        assertThat(verified.getConsumedAt()).isNull();

        assertThat(verified.getUserAccount()).isNull();

        assertThat(verified.getContextPayload())
                .isEqualTo(pending.getContextPayload());

        assertThat(redisStringStore.get(cacheKey(reference)))
                .isEmpty();

        assertThat(businessCounts())
                .isEqualTo(before);

        verifyNoInteractions(
                generator,
                emailSender,
                passwordEncoder
        );

        // 7. Complete registration atomically.

        long auditsBeforeCompletion = count("audit_log");

        MvcResult completed = completeSuccessfully(
                reference,
                KEY
        );

        assertThat(businessCounts())
                .isEqualTo(
                        before.stream()
                                .map(value -> value + 1)
                                .toList()
                );

        assertThat(count("audit_log"))
                .isEqualTo(auditsBeforeCompletion + 2);

        assertProvisionedIdentity(
                customer,
                reference,
                storedHash
        );

        assertCurrentProfileAndPreferences(customer, tokens);

        OtpChallenge consumed = reload(reference);

        assertThat(consumed.getStatus())
                .isEqualTo(OtpChallengeStatus.CONSUMED);

        assertThat(consumed.getConsumedAt())
                .isEqualTo(clock.instant());

        assertThat(consumed.getContextPayload())
                .isNull();

        assertThat(consumed.getRequestFingerprint())
                .isEqualTo(pending.getRequestFingerprint());

        assertThat(consumed.getIdempotencyKey())
                .isEqualTo(IdempotencyService.digestKey(KEY))
                .isNotEqualTo(KEY);

        assertThat(redisStringStore.get(cacheKey(reference)))
                .isEmpty();

        assertThat(jdbc.sql("""
                SELECT COUNT(*)
                FROM audit_log
                WHERE action = 'OTP_CHALLENGE_CONSUMED'
                  AND entity_type = 'OTP_CHALLENGE'
                  AND entity_id = :id
                """)
                .param("id", consumed.getId().toString())
                .query(Long.class)
                .single())
                .isEqualTo(1L);

        verify(passwordEncoder, never())
                .encode(any(CharSequence.class));

        verifyNoInteractions(generator, emailSender);

        // 8. Identical completion request must replay.

        Snapshot committedSnapshot = snapshot();

        MvcResult replay = completeSuccessfully(
                reference,
                KEY
        );

        assertThat(responseJson(replay))
                .isEqualTo(responseJson(completed));

        assertThat(snapshot())
                .isEqualTo(committedSnapshot);

        // A different key must not create another identity.

        assertError(
                complete(
                        reference,
                        "different-completion-key"
                ),
                409,
                "CHALLENGE_ALREADY_CONSUMED"
        );

        assertThat(snapshot())
                .isEqualTo(committedSnapshot);

        // A consumed challenge cannot be verified again.

        assertError(
                verifyCode(reference, REPLACEMENT),
                400,
                "INVALID_CHALLENGE"
        );

        assertThat(snapshot())
                .isEqualTo(committedSnapshot);

        // 9. Run cleanup at the consumed OTP's expiry while replay is still retained.

        clock.set(consumed.getExpiresAt());
        assertThat(authenticationCleanup.runBatch(100).otpChallenges()).isPositive();

        assertThat(
                otpRepository.findByChallengeReference(
                        reference
                )
        ).isEmpty();

        Snapshot afterDeletion = snapshot();

        // 10. Replay must not depend on the deleted OTP.

        MvcResult replayAfterDeletion =
                completeSuccessfully(reference, KEY);

        assertThat(responseJson(replayAfterDeletion))
                .isEqualTo(responseJson(completed));

        assertThat(snapshot())
                .isEqualTo(afterDeletion);

        assertThat(
                otpRepository.findByChallengeReference(
                        reference
                )
        ).isEmpty();

        verify(passwordEncoder, never())
                .encode(any(CharSequence.class));

        verifyNoInteractions(generator, emailSender);

        clock.advance(Duration.ofMinutes(10));
        assertError(complete(reference, KEY), 409, "IDEMPOTENCY_CONFLICT");
        assertThat(snapshot()).isEqualTo(afterDeletion);

        assertThat(authenticationCleanup.runBatch(100).idempotencyRecords()).isPositive();
        Snapshot afterRetention = snapshot();
        assertError(complete(reference, KEY), 400, "INVALID_CHALLENGE");
        assertThat(snapshot()).isEqualTo(afterRetention);

        // 11. Operational logs must remain redacted.

        assertThat(output.getAll())
                .contains(
                        "REGISTRATION_INITIATION_SUCCEEDED",
                        "OTP_CHALLENGE_VERIFIED",
                        "OTP_CHALLENGE_CONSUMED",
                        "IDEMPOTENCY_REPLAYED",
                        "HTTP_REQUEST_COMPLETED"
                )
                .doesNotContain(
                        PASSWORD,
                        storedHash,
                        customer.email(),
                        customer.phoneNumber(),
                        customer.loginId(),
                        KEY,
                        CODE,
                        REPLACEMENT
                );
    }

    // -------------------------------------------------------
    // Real password-policy enforcement
    // -------------------------------------------------------

    @ParameterizedTest
    @CsvSource({
            "12,false",
            "128,false",
            "12,true",
            "128,true"
    })
    void acceptsPasswordCodePointBoundariesWithoutTruncation(
            int length,
            boolean supplementary
    ) throws Exception {

        CustomerFixture customer = customer();

        String password =
                (supplementary ? "🔒" : "a")
                        .repeat(length);

        assertThat(
                password.codePointCount(
                        0,
                        password.length()
                )
        ).isEqualTo(length);

        if (supplementary) {

            assertThat(password.length())
                    .isEqualTo(length * 2);
        }

        List<Long> before = businessCounts();

        UUID reference = initiate(
                customer,
                password
        );

        OtpChallenge pending = reload(reference);

        assertThat(pending.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        String storedHash = (String) pending
                .getContextPayload()
                .get("passwordHash");

        assertThat(passwordEncoder.matches(
                password,
                storedHash
        )).isTrue();

        int finalCodePoint =
                password.offsetByCodePoints(
                        0,
                        length - 1
                );

        String changedPassword =
                password.substring(0, finalCodePoint)
                        + "z";

        assertThat(passwordEncoder.matches(
                changedPassword,
                storedHash
        )).isFalse();

        verify(passwordEncoder, times(1))
                .encode(password);

        assertThat(businessCounts())
                .isEqualTo(before);

        assertMailpitMessage(
                customer.email(),
                CODE,
                REPLACEMENT
        );
    }

    @ParameterizedTest
    @CsvSource({
            "11,false",
            "129,false",
            "11,true",
            "129,true"
    })
    void rejectsPasswordsOutsideCodePointBoundariesBeforeHashing(
            int length,
            boolean supplementary
    ) throws Exception {

        CustomerFixture customer = customer();

        String password =
                (supplementary ? "🔒" : "a")
                        .repeat(length);

        Snapshot before = snapshot();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        assertError(
                mvc.perform(
                        jsonPost(
                                REGISTER,
                                registrationBody(
                                        customer,
                                        jsonMapper.writeValueAsString(
                                                password
                                        )
                                )
                        )
                ),
                400,
                "PASSWORD_POLICY_VIOLATION"
        );

        assertRejectedWithoutBusinessEffects(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\\uD800",
            "\\uDC00"
    })
    void rejectsUnpairedUnicodeSurrogatesBeforeHashing(
            String surrogateEscape
    ) throws Exception {

        CustomerFixture customer = customer();

        Snapshot before = snapshot();

        String passwordJson =
                "\"" + "a".repeat(12)
                        + surrogateEscape + "\"";

        assertMalformedUnicodeRejected(
                registrationBody(
                        customer,
                        passwordJson
                ).getBytes(StandardCharsets.UTF_8)
        );

        assertRejectedWithoutBusinessEffects(before);
    }

    @Test
    void rejectsMalformedUtf8BeforeHashing()
            throws Exception {

        CustomerFixture customer = customer();

        Snapshot before = snapshot();

        String marker = "INVALID_UTF8_MARKER";

        String body = registrationBody(
                customer,
                "\"aaaaaaaaaaaa" + marker + "\""
        );

        int markerStart = body.indexOf(marker);

        assertThat(markerStart)
                .isGreaterThanOrEqualTo(0);

        ByteArrayOutputStream malformed =
                new ByteArrayOutputStream();

        malformed.writeBytes(
                body.substring(0, markerStart)
                        .getBytes(StandardCharsets.UTF_8)
        );

        malformed.writeBytes(
                new byte[] {
                        (byte) 0xC3,
                        (byte) 0x28
                }
        );

        malformed.writeBytes(
                body.substring(
                                markerStart + marker.length()
                        )
                        .getBytes(StandardCharsets.UTF_8)
        );

        assertMalformedUnicodeRejected(
                malformed.toByteArray()
        );

        assertRejectedWithoutBusinessEffects(before);
    }

    // -------------------------------------------------------
    // Real OTP validation and lifecycle rejection
    // -------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "1234567890123",
            "ABCDEF",
            "12 456",
            "１２３４５６"
    })
    void rejectsInvalidOtpStringsWithoutChangingChallenge(
            String code
    ) throws Exception {

        UUID reference = initiate(
                customer(),
                PASSWORD
        );

        OtpChallenge original = reload(reference);

        Snapshot before = snapshot();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        assertError(
                verifyCode(reference, code),
                400,
                "VALIDATION_FAILED"
        );

        OtpChallenge after = reload(reference);

        assertThat(after.getAttemptCount())
                .isEqualTo(original.getAttemptCount());

        assertThat(after.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(after.getCodeHash())
                .isEqualTo(original.getCodeHash());

        assertThat(after.getContextPayload())
                .isEqualTo(original.getContextPayload());

        assertCached(after);

        assertRejectedWithoutBusinessEffects(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "1",
            "123",
            "123456789",
            "123456789012"
    })
    void structurallyValidButIncorrectLengthConsumesVerificationAttempt(
            String code
    ) throws Exception {

        UUID reference = initiate(
                customer(),
                PASSWORD
        );

        OtpChallenge original = reload(reference);

        Snapshot before = snapshot();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        assertError(
                verifyCode(reference, code),
                400,
                "INVALID_OTP"
        );

        OtpChallenge after = reload(reference);

        assertThat(after.getAttemptCount())
                .isEqualTo(
                        original.getAttemptCount() + 1
                );

        assertThat(after.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(after.getCodeHash())
                .isEqualTo(original.getCodeHash());

        assertThat(after.getExpiresAt())
                .isEqualTo(original.getExpiresAt());

        assertThat(after.getLastCodeIssuedAt())
                .isEqualTo(original.getLastCodeIssuedAt());

        assertThat(after.getContextPayload())
                .isEqualTo(original.getContextPayload());

        assertThat(after.getRequestFingerprint())
                .isEqualTo(original.getRequestFingerprint());

        assertThat(after.getVerifiedAt()).isNull();

        assertThat(after.getConsumedAt()).isNull();

        assertThat(businessCounts())
                .isEqualTo(before.businessCounts());

        assertThat(count("otp_challenge"))
                .isEqualTo(before.challengeCount());

        assertThat(count("audit_log"))
                .isEqualTo(before.auditCount() + 1);

        assertThat(jdbc.sql("""
                SELECT COUNT(*)
                FROM audit_log
                WHERE action = 'OTP_VERIFICATION_FAILED'
                  AND entity_type = 'OTP_CHALLENGE'
                  AND entity_id = :id
                """)
                .param("id", after.getId().toString())
                .query(Long.class)
                .single())
                .isEqualTo(1L);

        assertCached(after);

        verifyNoInteractions(
                passwordEncoder,
                emailSender,
                generator
        );
    }

    @Test
    void expiredPendingChallengeCannotBeVerifiedOrResent()
            throws Exception {

        UUID reference = initiate(
                customer(),
                PASSWORD
        );

        clock.advance(Duration.ofMinutes(5));

        Snapshot before = snapshot();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        assertError(
                verifyCode(reference, CODE),
                409,
                "CHALLENGE_EXPIRED"
        );

        assertError(
                mvc.perform(
                        request(
                                post(resendPath(reference))
                        )
                ),
                409,
                "CHALLENGE_EXPIRED"
        );

        assertThat(reload(reference).getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(reload(reference).getAttemptCount())
                .isZero();

        assertRejectedWithoutBusinessEffects(before);
    }

    @Test
    void verifiedChallengeCannotBeCompletedAfterConsumptionExpiry()
            throws Exception {

        UUID reference = initiate(
                customer(),
                PASSWORD
        );

        verifyCode(reference, CODE)
                .andExpect(status().isOk());

        clock.advance(Duration.ofSeconds(120));

        Snapshot before = snapshot();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        assertError(
                complete(reference, KEY),
                409,
                "CHALLENGE_EXPIRED"
        );

        OtpChallenge expired = reload(reference);

        assertThat(expired.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(expired.getConsumedAt())
                .isNull();

        assertThat(expired.getContextPayload())
                .isNotNull();

        assertRejectedWithoutBusinessEffects(before);
    }

    @Test
    void exhaustedAttemptsCannotBeResetThroughResend()
            throws Exception {

        UUID reference = initiate(
                customer(),
                PASSWORD
        );

        List<Long> before = businessCounts();

        for (int attempt = 0; attempt < 3; attempt++) {

            assertError(
                    verifyCode(reference, "111111"),
                    400,
                    "INVALID_OTP"
            );
        }

        OtpChallenge exhausted = reload(reference);

        assertThat(exhausted.getAttemptCount())
                .isEqualTo(3);

        clock.advance(Duration.ofSeconds(60));

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        assertError(
                verifyCode(reference, CODE),
                409,
                "OTP_ATTEMPTS_EXCEEDED"
        );

        assertError(
                mvc.perform(
                        request(
                                post(resendPath(reference))
                        )
                ),
                409,
                "OTP_ATTEMPTS_EXCEEDED"
        );

        OtpChallenge after = reload(reference);

        assertThat(after.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(after.getAttemptCount())
                .isEqualTo(3);

        assertThat(after.getCodeHash())
                .isEqualTo(exhausted.getCodeHash());

        assertThat(after.getContextPayload())
                .isEqualTo(exhausted.getContextPayload());

        assertThat(businessCounts())
                .isEqualTo(before);

        verifyNoInteractions(
                passwordEncoder,
                emailSender,
                generator
        );
    }

    // -------------------------------------------------------
    // Concurrent registration completion
    // -------------------------------------------------------

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentCompletionCreatesExactlyOneIdentity(
            boolean sameKey
    ) throws Exception {

        UUID reference = initiate(customer(), PASSWORD);

        verifyCode(reference, CODE)
                .andExpect(status().isOk());

        Snapshot before = snapshot();

        String secondKey = sameKey
                ? KEY
                : "concurrent-completion-second-key";

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        List<MvcResult> results = race(
                () -> complete(reference, KEY).andReturn(),
                () -> complete(reference, secondKey).andReturn()
        );

        List<Integer> statuses = results.stream()
                .map(result -> result.getResponse().getStatus())
                .toList();

        if (sameKey) {

            assertThat(statuses)
                    .containsExactly(201, 201);

            assertThat(responseJson(results.getFirst()))
                    .isEqualTo(responseJson(results.getLast()));

        } else {

            assertThat(statuses)
                    .containsExactlyInAnyOrder(201, 409);
        }

        for (MvcResult result : results) {

            if (result.getResponse().getStatus() == 201) {

                assertSafeResponse(result, 1);

                assertThat(responseJson(result)
                        .get("status").stringValue())
                        .isEqualTo("REGISTERED");

            } else {

                assertSafeResponse(result, 5);

                assertThat(responseJson(result)
                        .get("code").stringValue())
                        .isEqualTo("CHALLENGE_ALREADY_CONSUMED");
            }
        }

        assertSingleNewRegistration(before);

        String winningKey = statuses.getFirst() == 201
                ? KEY
                : secondKey;

        assertConsumedExactlyOnce(reference, winningKey);

        Snapshot committed = snapshot();

        completeSuccessfully(reference, winningKey);

        assertThat(snapshot()).isEqualTo(committed);

        verifyNoInteractions(
                passwordEncoder,
                emailSender,
                generator
        );
    }

    // -------------------------------------------------------
    // Concurrent identity uniqueness conflicts
    // -------------------------------------------------------

    @ParameterizedTest
    @CsvSource({
            "login, LOGIN_ID_ALREADY_IN_USE",
            "email, EMAIL_ALREADY_IN_USE",
            "phone, MOBILE_NUMBER_ALREADY_IN_USE"
    })
    void concurrentConflictingIdentitiesCannotBothRegister(
            String conflictingField,
            String expectedError
    ) throws Exception {

        CustomerFixture firstCustomer = customer();

        CustomerFixture uniqueCustomer = customer();

        CustomerFixture secondCustomer =
                switch (conflictingField) {

                    case "login" -> new CustomerFixture(
                            firstCustomer.loginId(),
                            uniqueCustomer.email(),
                            uniqueCustomer.phoneNumber()
                    );

                    case "email" -> new CustomerFixture(
                            uniqueCustomer.loginId(),
                            firstCustomer.email(),
                            uniqueCustomer.phoneNumber()
                    );

                    case "phone" -> new CustomerFixture(
                            uniqueCustomer.loginId(),
                            uniqueCustomer.email(),
                            firstCustomer.phoneNumber()
                    );

                    default -> throw new AssertionError(
                            "Unsupported identity conflict"
                    );
                };

        UUID first = initiate(firstCustomer, PASSWORD);

        UUID second = initiate(secondCustomer, PASSWORD);

        assertThat(first).isNotEqualTo(second);

        // The generator supplies CODE on its first invocation
        // and REPLACEMENT on its second invocation.

        verifyCode(first, CODE)
                .andExpect(status().isOk());

        verifyCode(second, REPLACEMENT)
                .andExpect(status().isOk());

        OtpChallenge firstOriginal = reload(first);

        OtpChallenge secondOriginal = reload(second);

        Snapshot before = snapshot();

        String secondKey = "identity-conflict-second-key";

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        List<MvcResult> results = race(
                () -> complete(first, KEY).andReturn(),
                () -> complete(second, secondKey).andReturn()
        );

        List<Integer> statuses = results.stream()
                .map(result -> result.getResponse().getStatus())
                .toList();

        assertThat(statuses)
                .containsExactlyInAnyOrder(201, 409);

        boolean firstWon = statuses.getFirst() == 201;

        MvcResult success = firstWon
                ? results.getFirst()
                : results.getLast();

        MvcResult conflict = firstWon
                ? results.getLast()
                : results.getFirst();

        assertSafeResponse(success, 1);

        assertSafeResponse(conflict, 5);

        assertThat(responseJson(success)
                .get("status").stringValue())
                .isEqualTo("REGISTERED");

        assertThat(responseJson(conflict)
                .get("code").stringValue())
                .isEqualTo(expectedError);

        assertThat(conflict.getResponse().getContentAsString())
                .doesNotContain(
                        firstCustomer.loginId(),
                        secondCustomer.loginId(),
                        firstCustomer.email(),
                        secondCustomer.email(),
                        firstCustomer.phoneNumber(),
                        secondCustomer.phoneNumber(),
                        PASSWORD,
                        KEY,
                        secondKey
                );

        assertSingleNewRegistration(before);

        UUID winner = firstWon ? first : second;

        UUID loser = firstWon ? second : first;

        String winningKey = firstWon ? KEY : secondKey;

        String losingKey = firstWon ? secondKey : KEY;

        OtpChallenge losingOriginal = firstWon
                ? secondOriginal
                : firstOriginal;

        assertConsumedExactlyOnce(winner, winningKey);

        assertVerifiedChallengeUnchanged(
                losingOriginal,
                reload(loser)
        );

        assertThat(idempotencyCount(loser)).isZero();

        Snapshot committed = snapshot();

        assertError(
                complete(loser, losingKey),
                409,
                expectedError
        );

        CustomerFixture losingCustomer = firstWon
                ? secondCustomer
                : firstCustomer;

        // Preliminary availability checks must also reject
        // subsequent initiation requests before hashing.

        assertError(
                registerRequest(losingCustomer, PASSWORD),
                409,
                expectedError
        );

        assertThat(snapshot()).isEqualTo(committed);

        assertVerifiedChallengeUnchanged(
                losingOriginal,
                reload(loser)
        );

        verifyNoInteractions(
                passwordEncoder,
                emailSender,
                generator
        );
    }

    // -------------------------------------------------------
    // Missing database configuration
    // -------------------------------------------------------

    @Test
    void missingOtpPolicyFailsClosedAtHttpBoundary()
            throws Exception {

        UUID reference = initiate(customer(), PASSWORD);

        OtpChallenge original = reload(reference);

        jdbc.sql("""
                DELETE FROM bank_configuration
                WHERE id = 1
                """).update();

        Snapshot before = snapshot();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        assertError(
                registerRequest(customer(), PASSWORD),
                503,
                "OTP_POLICY_UNAVAILABLE"
        );

        assertError(
                verifyCode(reference, CODE),
                503,
                "OTP_POLICY_UNAVAILABLE"
        );

        assertError(
                mvc.perform(request(post(resendPath(reference)))),
                503,
                "OTP_POLICY_UNAVAILABLE"
        );

        assertPendingChallengeUnchanged(
                original,
                reload(reference)
        );

        assertCached(reload(reference));

        assertRejectedWithoutBusinessEffects(before);
    }

    @Test
    void missingTrustScorePolicyRollsBackCompletion()
            throws Exception {

        UUID reference = initiate(customer(), PASSWORD);

        verifyCode(reference, CODE)
                .andExpect(status().isOk());

        OtpChallenge original = reload(reference);

        jdbc.sql("""
                UPDATE bank_configuration
                SET initial_trust_score = NULL
                WHERE id = 1
                """).update();

        Snapshot before = snapshot();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        assertError(
                complete(reference, KEY),
                503,
                "TRUST_SCORE_POLICY_UNAVAILABLE"
        );

        assertThat(snapshot()).isEqualTo(before);

        assertVerifiedChallengeUnchanged(
                original,
                reload(reference)
        );

        assertThat(idempotencyCount(reference)).isZero();

        // Repair the isolated test configuration and retry
        // using exactly the same challenge and idempotency key.

        jdbc.sql("""
                UPDATE bank_configuration
                SET initial_trust_score = :score
                WHERE id = 1
                """)
                .param("score", INITIAL_SCORE)
                .update();

        completeSuccessfully(reference, KEY);

        assertSingleNewRegistration(before);

        assertConsumedExactlyOnce(reference, KEY);

        verifyNoInteractions(
                passwordEncoder,
                emailSender,
                generator
        );
    }

    // -------------------------------------------------------
    // Real Redis-backed rate-limit exhaustion
    // -------------------------------------------------------

    @Test
    void registrationIdentityQuotaAppliesBeforePasswordHashing()
            throws Exception {

        CustomerFixture customer = customer();

        Snapshot before = snapshot();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        // Existing test policy permits five issue requests
        // per stable registration identity in each window.

        for (int i = 0; i < 5; i++) {

            assertError(
                    registerRequest(customer, "too-short"),
                    400,
                    "PASSWORD_POLICY_VIOLATION"
            );
        }

        assertError(
                registerRequest(customer, PASSWORD),
                429,
                "RATE_LIMIT_EXCEEDED"
        );

        assertRejectedWithoutBusinessEffects(before);
    }

    @Test
    void spoofedForwardingHeadersCannotBypassIpQuota()
            throws Exception {

        Snapshot before = snapshot();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        // Use a fresh identity for every request so that the
        // identity-specific quota cannot mask the IP quota.

        for (int i = 0; i < 30; i++) {

            CustomerFixture customer = customer();

            assertError(
                    mvc.perform(
                            jsonPost(
                                    REGISTER,
                                    registrationBody(
                                            customer,
                                            jsonMapper.writeValueAsString(
                                                    "too-short"
                                            )
                                    )
                            )
                                    .header(
                                            "X-Forwarded-For",
                                            "198.51.100." + (i + 1)
                                    )
                    ),
                    400,
                    "PASSWORD_POLICY_VIOLATION"
            );
        }

        CustomerFixture blocked = customer();

        assertError(
                mvc.perform(
                        jsonPost(
                                REGISTER,
                                registrationBody(
                                        blocked,
                                        jsonMapper.writeValueAsString(
                                                PASSWORD
                                        )
                                )
                        )
                                .header(
                                        "X-Forwarded-For",
                                        "203.0.113.50"
                                )
                                .header(
                                        "Forwarded",
                                        "for=203.0.113.51"
                                )
                                .header(
                                        "X-Real-IP",
                                        "203.0.113.52"
                                )
                ),
                429,
                "RATE_LIMIT_EXCEEDED"
        );

        assertRejectedWithoutBusinessEffects(before);
    }

    @Test
    void completionReplayRemainsSubjectToRateLimits()
            throws Exception {

        UUID reference = initiate(customer(), PASSWORD);

        verifyCode(reference, CODE)
                .andExpect(status().isOk());

        Snapshot before = snapshot();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        completeSuccessfully(reference, KEY);

        assertSingleNewRegistration(before);

        Snapshot committed = snapshot();

        // Completion has its own verification-based quota.
        // The original successful request consumes one slot.

        for (int i = 0; i < 9; i++) {

            completeSuccessfully(reference, KEY);
        }

        assertError(
                complete(reference, KEY),
                429,
                "RATE_LIMIT_EXCEEDED"
        );

        assertThat(snapshot()).isEqualTo(committed);

        assertConsumedExactlyOnce(reference, KEY);

        verifyNoInteractions(
                passwordEncoder,
                emailSender,
                generator
        );
    }

    @Test
    void legacyPendingRegistrationDoesNotGuessTheCodeLength() throws Exception {
        UUID reference = initiate(customer(), PASSWORD);
        var original = reload(reference);
        jdbc.sql("UPDATE otp_challenge SET code_length = NULL WHERE challenge_reference = :id")
                .param("id", reference).update();

        mvc.perform(request(post(resendPath(reference)))).andExpect(status().isOk())
                .andExpect(jsonPath("$.resendOutcome").value("REUSED"))
                .andExpect(jsonPath("$.codeLength").doesNotExist())
                .andExpect(jsonPath("$.expiresAt").value(original.getExpiresAt().toString()));
        assertThat(reload(reference).getCodeHash()).isEqualTo(original.getCodeHash());
        verifyCode(reference, CODE).andExpect(status().isOk())
                .andExpect(jsonPath("$.consumptionExpiresAt").isString())
                .andExpect(jsonPath("$.resendAvailableAt").doesNotExist());
    }

    @Test
    void cooldownResendsStillConsumeResendQuota()
            throws Exception {

        UUID reference = initiate(customer(), PASSWORD);

        OtpChallenge original = reload(reference);

        Snapshot before = snapshot();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        // The clock has not advanced beyond the cooldown.
        // All three requests reuse the current code.

        for (int i = 0; i < 3; i++) {

            assertResendResponse(
                    reference,
                    original.getExpiresAt()
            );
        }

        assertError(
                mvc.perform(request(post(resendPath(reference)))),
                429,
                "RATE_LIMIT_EXCEEDED"
        );

        assertPendingChallengeUnchanged(
                original,
                reload(reference)
        );

        assertCached(reload(reference));

        assertRejectedWithoutBusinessEffects(before);
    }

    @Test
    void verificationQuotaAlsoAppliesToExhaustedChallenges()
            throws Exception {

        UUID reference = initiate(customer(), PASSWORD);

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        for (int i = 0; i < 3; i++) {

            assertError(
                    verifyCode(reference, "111111"),
                    400,
                    "INVALID_OTP"
            );
        }

        OtpChallenge exhausted = reload(reference);

        assertThat(exhausted.getAttemptCount())
                .isEqualTo(3);

        Snapshot before = snapshot();

        // The challenge is exhausted, but requests still
        // consume admission quota until the limit is reached.

        for (int i = 0; i < 7; i++) {

            assertError(
                    verifyCode(reference, CODE),
                    409,
                    "OTP_ATTEMPTS_EXCEEDED"
            );
        }

        assertError(
                verifyCode(reference, CODE),
                429,
                "RATE_LIMIT_EXCEEDED"
        );

        assertPendingChallengeUnchanged(
                exhausted,
                reload(reference)
        );

        assertRejectedWithoutBusinessEffects(before);
    }

    // -------------------------------------------------------
    // Actual Redis timeout
    // -------------------------------------------------------

    @Test
    void redisTimeoutPreventsAllRegistrationOperations()
            throws Exception {

        UUID pending = initiate(customer(), PASSWORD);

        UUID verified = initiate(customer(), PASSWORD);

        verifyCode(verified, REPLACEMENT)
                .andExpect(status().isOk());

        OtpChallenge originalPending = reload(pending);

        OtpChallenge originalVerified = reload(verified);

        Snapshot before = snapshot();

        CustomerFixture fresh = customer();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        // Pause commands in the isolated Redis container.
        // This is a real Redis timeout, not a mocked exception.

        try {

            var pause = redisContainer.execInContainer(
                    "redis-cli",
                    "CLIENT",
                    "PAUSE",
                    "15000",
                    "ALL"
            );

            assertThat(pause.getExitCode()).isZero();

            assertThat(pause.getStdout().trim())
                    .isEqualTo("OK");

            assertError(
                    registerRequest(fresh, PASSWORD),
                    503,
                    "OTP_RATE_LIMIT_UNAVAILABLE"
            );

            assertError(
                    verifyCode(pending, CODE),
                    503,
                    "OTP_RATE_LIMIT_UNAVAILABLE"
            );

            assertError(
                    mvc.perform(request(post(resendPath(pending)))),
                    503,
                    "OTP_RATE_LIMIT_UNAVAILABLE"
            );

            assertError(
                    complete(verified, KEY),
                    503,
                    "OTP_RATE_LIMIT_UNAVAILABLE"
            );

            assertPendingChallengeUnchanged(
                    originalPending,
                    reload(pending)
            );

            assertVerifiedChallengeUnchanged(
                    originalVerified,
                    reload(verified)
            );

            assertRejectedWithoutBusinessEffects(before);

        } finally {

            var unpause = redisContainer.execInContainer(
                    "redis-cli",
                    "CLIENT",
                    "UNPAUSE"
            );

            assertThat(unpause.getExitCode()).isZero();
        }

        // Recovery must not require a new challenge.

        assertCached(reload(pending));

        completeSuccessfully(verified, KEY);

        assertSingleNewRegistration(before);

        assertConsumedExactlyOnce(verified, KEY);
    }

    // -------------------------------------------------------
    // Actual SMTP delivery failure and recovery
    // -------------------------------------------------------

    @Test
    void smtpTimeoutPreservesCommittedChallengeAndAllowsResend()
            throws Exception {

        CustomerFixture customer = customer();

        Snapshot before = snapshot();

        assertThat(javaMailSender)
                .isInstanceOf(JavaMailSenderImpl.class);

        JavaMailSenderImpl smtp =
                (JavaMailSenderImpl) javaMailSender;

        String originalHost = smtp.getHost();

        int originalPort = smtp.getPort();

        // A listening TCP socket intentionally sends no
        // SMTP greeting. The real mail client must time out.

        try (ServerSocket silentSmtp = new ServerSocket(
                0,
                1,
                InetAddress.getByName("127.0.0.1")
        )) {

            silentSmtp.setSoTimeout(1000);

            try {

                smtp.setHost("127.0.0.1");

                smtp.setPort(silentSmtp.getLocalPort());

                assertError(
                        registerRequest(customer, PASSWORD),
                        503,
                        "EMAIL_DELIVERY_UNAVAILABLE"
                );

                // Confirm that the SMTP client actually
                // established a connection to the test socket.

                try (var connection = silentSmtp.accept()) {

                    assertThat(connection.isConnected())
                            .isTrue();
                }

            } finally {

                smtp.setHost(originalHost);

                smtp.setPort(originalPort);
            }
        }

        assertThat(businessCounts())
                .isEqualTo(before.businessCounts());

        assertThat(count("otp_challenge"))
                .isEqualTo(before.challengeCount() + 1);

        assertThat(count("audit_log"))
                .isEqualTo(before.auditCount() + 1);

        UUID reference = jdbc.sql("""
                SELECT challenge_reference
                FROM otp_challenge
                WHERE target_email = :email
                  AND purpose = 'REGISTER_CUSTOMER'
                """)
                .param("email", customer.email())
                .query(UUID.class)
                .single();

        OtpChallenge pending = reload(reference);

        assertThat(pending.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(pending.getAttemptCount()).isZero();

        assertThat(pending.getUserAccount()).isNull();

        assertThat(pending.getContextPayload()).isNotNull();

        assertThat(pending.getConsumedAt()).isNull();

        assertCached(pending);

        verify(passwordEncoder, times(1))
                .encode(PASSWORD);

        verify(emailSender, times(1))
                .send(
                        eq(customer.email()),
                        anyString(),
                        anyString()
                );

        clock.advance(Duration.ofSeconds(60));

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        assertResendResponse(
                reference,
                pending.getExpiresAt()
        );

        OtpChallenge rotated = reload(reference);

        assertThat(rotated.getCodeHash())
                .isNotEqualTo(pending.getCodeHash());

        assertThat(rotated.getContextPayload())
                .isEqualTo(pending.getContextPayload());

        assertThat(rotated.getExpiresAt())
                .isEqualTo(pending.getExpiresAt());

        assertCached(rotated);

        assertMailpitMessage(
                customer.email(),
                REPLACEMENT,
                CODE
        );

        verifyNoInteractions(passwordEncoder);

        verify(generator, times(1)).generate(6);

        verify(emailSender, times(1))
                .send(
                        eq(customer.email()),
                        anyString(),
                        anyString()
                );

        verifyCode(reference, REPLACEMENT)
                .andExpect(status().isOk());

        Snapshot beforeCompletion = snapshot();

        completeSuccessfully(reference, KEY);

        assertSingleNewRegistration(beforeCompletion);

        assertConsumedExactlyOnce(reference, KEY);
    }

    // -------------------------------------------------------
    // Customer identity persistence assertions
    // -------------------------------------------------------

    private void assertCurrentProfileAndPreferences(CustomerFixture customer, TokenOperations tokens)
            throws Exception {
        UUID accountId = jdbc.sql("SELECT id FROM user_account WHERE login_id = :login")
                .param("login", customer.loginId()).query(UUID.class).single();
        UUID customerId = jdbc.sql("SELECT id FROM customer WHERE user_account_id = :account")
                .param("account", accountId).query(UUID.class).single();
        var access = tokens.issueAccessToken(accountId, UserRole.CUSTOMER);
        var result = mvc.perform(get("/api/v1/customers/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + access.tokenValue()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andReturn();

        assertThat(responseJson(result)).isEqualTo(jsonMapper.readTree("""
                {
                    "customerId": "%s",
                    "userId": "%s",
                    "fullName": "Lifecycle Customer",
                    "dateOfBirth": "2000-01-15",
                    "email": "%s",
                    "mobileNumber": "%s",
                    "address": {
                        "line1": "12 Lifecycle Street", "line2": null,
                        "city": "Bengaluru", "state": "Karnataka", "postalCode": "560001", "country": "IN"
                    },
                    "nickname": null,
                    "telegram": {"linked": false},
                    "profilePhoto": {"available": false}
                }
                """.formatted(customerId, customer.loginId(), customer.email(), customer.phoneNumber())));

        var preferences = mvc.perform(get("/api/v1/customers/me/preferences")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + access.tokenValue()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andReturn();
        assertThat(responseJson(preferences)).isEqualTo(jsonMapper.readTree("""
                {"marketingEmailEnabled":false,"nonCriticalTelegramEnabled":true}
                """));
    }

    private void assertProvisionedIdentity(
            CustomerFixture customer,
            UUID reference,
            String storedHash
    ) {

        UUID userId = jdbc.sql("""
                SELECT id
                FROM user_account
                WHERE login_id = :login
                """)
                .param("login", customer.loginId())
                .query(UUID.class)
                .single();

        var user = users.findById(userId)
                .orElseThrow();

        assertThat(user.getRole().name())
                .isEqualTo("CUSTOMER");

        assertThat(user.getStatus().name())
                .isEqualTo("ACTIVE");

        assertThat(user.getLastLoginAt())
                .isNull();

        assertThat(user.getPasswordHash())
                .isEqualTo(storedHash);

        assertThat(passwordEncoder.matches(
                PASSWORD,
                user.getPasswordHash()
        )).isTrue();

        assertThat(passwordEncoder.matches(
                PASSWORD.trim(),
                user.getPasswordHash()
        )).isFalse();

        UUID customerId = jdbc.sql("""
                SELECT id
                FROM customer
                WHERE user_account_id = :userId
                  AND full_name = 'Lifecycle Customer'
                  AND date_of_birth = :dob
                  AND email = :email
                  AND phone_number = :phone
                  AND address_line1 = '12 Lifecycle Street'
                  AND address_line2 IS NULL
                  AND city = 'Bengaluru'
                  AND state = 'Karnataka'
                  AND postal_code = '560001'
                  AND country = 'IN'
                  AND nickname IS NULL
                  AND telegram_chat_id IS NULL
                  AND profile_photo_object_key IS NULL
                """)
                .param("userId", userId)
                .param("dob", LocalDate.of(2000, 1, 15))
                .param("email", customer.email())
                .param("phone", customer.phoneNumber())
                .query(UUID.class)
                .single();

        assertThat(jdbc.sql("""
                SELECT COUNT(*)
                FROM customer_preferences
                WHERE customer_id = :id
                  AND marketing_email_enabled = FALSE
                  AND non_critical_telegram_enabled = TRUE
                """)
                .param("id", customerId)
                .query(Long.class)
                .single())
                .isEqualTo(1L);

        UUID scoreId = jdbc.sql("""
                SELECT id
                FROM trust_score
                WHERE customer_id = :id
                  AND current_score = :score
                """)
                .param("id", customerId)
                .param("score", INITIAL_SCORE)
                .query(UUID.class)
                .single();

        assertThat(jdbc.sql("""
                SELECT COUNT(*)
                FROM trust_score_history
                WHERE trust_score_id = :id
                  AND previous_score IS NULL
                  AND new_score = :score
                  AND reason = 'CUSTOMER_REGISTRATION'
                """)
                .param("id", scoreId)
                .param("score", INITIAL_SCORE)
                .query(Long.class)
                .single())
                .isEqualTo(1L);

        assertThat(jdbc.sql("""
                SELECT upi_address
                FROM upi
                WHERE customer_id = :id
                  AND type = 'DEFAULT_PHONE'
                  AND status = 'RESERVED'
                  AND account_id IS NULL
                """)
                .param("id", customerId)
                .query(String.class)
                .single())
                .isEqualTo(
                        customer.phoneNumber() + "@upi-test"
                );

        String fingerprint =
                RequestFingerprint.builder(
                                "REGISTRATION_COMPLETION_V1"
                        )
                        .uuid(
                                "verificationChallengeId",
                                reference
                        )
                        .build()
                        .digest();

        assertThat(jdbc.sql("""
                SELECT result_reference
                FROM idempotency_record
                WHERE registration_challenge_reference = :ref
                  AND user_account_id IS NULL
                  AND operation_type = 'REGISTRATION_COMPLETION'
                  AND status = 'COMPLETED'
                  AND idempotency_key_digest = :digest
                  AND request_fingerprint = :fingerprint
                """)
                .param("ref", reference)
                .param(
                        "digest",
                        IdempotencyService.digestKey(KEY)
                )
                .param("fingerprint", fingerprint)
                .query(UUID.class)
                .single())
                .isEqualTo(customerId);

        assertThat(jdbc.sql("""
                SELECT COUNT(*)
                FROM audit_log
                WHERE action = 'CUSTOMER_REGISTRATION_COMPLETED'
                  AND entity_type = 'USER_ACCOUNT'
                  AND entity_id = :id
                """)
                .param("id", userId.toString())
                .query(Long.class)
                .single())
                .isEqualTo(1L);
    }

    // -------------------------------------------------------
    // Real Mailpit SMTP delivery assertions
    // -------------------------------------------------------

    private void assertMailpitMessage(
            String expectedRecipient,
            String expectedCode,
            String unexpectedCode
    ) throws Exception {

        URI uri = new URI(
                "http",
                null,
                MAILPIT.getHost(),
                MAILPIT.getMappedPort(8025),
                "/api/v1/message/latest/raw",
                null,
                null
        );

        try (HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build()) {

            long deadline =
                    System.nanoTime()
                            + Duration.ofSeconds(5).toNanos();

            do {

                HttpResponse<byte[]> response =
                        client.send(
                                HttpRequest.newBuilder(uri)
                                        .timeout(
                                                Duration.ofSeconds(5)
                                        )
                                        .GET()
                                        .build(),
                                HttpResponse.BodyHandlers
                                        .ofByteArray()
                        );

                if (response.statusCode() == 200) {

                    MimeMessage message = new MimeMessage(
                            Session.getInstance(new Properties()),
                            new ByteArrayInputStream(
                                    response.body()
                            )
                    );

                    var recipients = message.getRecipients(
                            Message.RecipientType.TO
                    );

                    if (recipients != null
                            && recipients.length == 1
                            && expectedRecipient.equals(
                            recipients[0].toString()
                    )) {

                        assertThat(
                                message.isMimeType("text/plain")
                        ).isTrue();

                        String body =
                                (String) message.getContent();

                        if (body.contains(expectedCode)) {

                            assertThat(body)
                                    .doesNotContain(
                                            unexpectedCode
                                    );

                            assertThat(message.getSubject())
                                    .isNotBlank()
                                    .doesNotContain(
                                            expectedCode,
                                            unexpectedCode
                                    );

                            return;
                        }
                    }
                }

                Thread.sleep(50);

            } while (System.nanoTime() - deadline < 0);

            throw new AssertionError(
                    "Expected registration OTP email "
                            + "was not received by isolated Mailpit"
            );
        }
    }

    // -------------------------------------------------------
    // Request helpers
    // -------------------------------------------------------

    private UUID initiate(
            CustomerFixture customer,
            String password
    ) throws Exception {

        MvcResult result = mvc.perform(
                        jsonPost(
                                REGISTER,
                                registrationBody(
                                        customer,
                                        jsonMapper.writeValueAsString(
                                                password
                                        )
                                )
                        )
                )
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status")
                        .value("VERIFICATION_REQUIRED"))
                .andExpect(jsonPath("$.challengeId")
                        .isString())
                .andExpect(jsonPath("$.expiresAt")
                        .value(
                                clock.instant()
                                        .plusSeconds(300)
                                        .toString()
                        ))
                .andReturn();

        assertSafeResponse(result, 6);
        var timing = responseJson(result);
        assertThat(timing.path("codeLength").asInt()).isEqualTo(6);
        assertThat(timing.path("serverTime").asString()).isEqualTo(clock.instant().toString());

        return UUID.fromString(
                responseJson(result)
                        .get("challengeId")
                        .stringValue()
        );
    }

    private ResultActions verifyCode(
            UUID reference,
            String code
    ) throws Exception {

        String body = """
                {"code":%s}
                """.formatted(
                jsonMapper.writeValueAsString(code)
        );

        return mvc.perform(
                jsonPost(
                        CHALLENGES + "/" + reference + "/verify",
                        body
                )
        );
    }

    private static String resendPath(
            UUID reference
    ) {

        return CHALLENGES + "/" + reference + "/resend";
    }

    private void assertResendResponse(
            UUID reference,
            Instant expiresAt
    ) throws Exception {

        MvcResult result = mvc.perform(
                        request(
                                post(resendPath(reference))
                        )
                )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.challengeId")
                        .value(reference.toString()))
                .andExpect(jsonPath("$.status")
                        .value("RESENT"))
                .andExpect(jsonPath("$.expiresAt")
                        .value(expiresAt.toString()))
                .andReturn();

        assertSafeResponse(result, 7);
        var timing = responseJson(result);
        assertThat(timing.path("codeLength").asInt()).isEqualTo(6);
        assertThat(timing.path("resendOutcome").asString()).isIn("REUSED", "REQUESTED");
        var active = reload(reference);
        assertThat(Instant.parse(timing.path("resendAvailableAt").asString()))
                .isEqualTo(active.getLastCodeIssuedAt().plusSeconds(60));
    }

    private ResultActions complete(
            UUID reference,
            String key
    ) throws Exception {

        String body = """
                {"verificationChallengeId":"%s"}
                """.formatted(reference);

        return mvc.perform(
                jsonPost(COMPLETE, body)
                        .header("Idempotency-Key", key)
        );
    }

    private MvcResult completeSuccessfully(
            UUID reference,
            String key
    ) throws Exception {

        MvcResult result = complete(reference, key)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status")
                        .value("REGISTERED"))
                .andReturn();

        assertSafeResponse(result, 1);

        return result;
    }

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
                        .characterEncoding(
                                StandardCharsets.UTF_8.name()
                        )
                        .content(body)
        );
    }

    private static String registrationBody(
            CustomerFixture customer,
            String passwordJson
    ) {

        return """
                {
                    "loginId": "%s",
                    "password": %s,
                    "fullName": "Lifecycle Customer",
                    "dateOfBirth": "2000-01-15",
                    "email": "%s",
                    "phoneNumber": "%s",
                    "address": {
                        "line1": "12 Lifecycle Street",
                        "line2": null,
                        "city": "Bengaluru",
                        "state": "Karnataka",
                        "postalCode": "560001",
                        "country": "IN"
                    },
                    "nickname": null
                }
                """.formatted(
                customer.loginId(),
                passwordJson,
                customer.email(),
                customer.phoneNumber()
        );
    }

    // -------------------------------------------------------
    // Response safety
    // -------------------------------------------------------

    private JsonNode responseJson(
            MvcResult result
    ) throws Exception {

        return jsonMapper.readTree(
                result.getResponse()
                        .getContentAsString()
        );
    }

    private void assertSafeResponse(
            MvcResult result,
            int expectedFields
    ) throws Exception {

        var response = result.getResponse();

        assertThat(response.getContentType())
                .startsWith(MediaType.APPLICATION_JSON_VALUE);

        assertThat(response.getHeader("X-Trace-Id"))
                .isEqualTo(TRACE);

        assertThat(
                response.getHeader(HttpHeaders.CACHE_CONTROL)
        ).contains("no-store");

        assertThat(
                response.getHeader(HttpHeaders.AUTHORIZATION)
        ).isNull();

        assertThat(response.getCookie("JSESSIONID"))
                .isNull();

        assertThat(result.getRequest().getSession(false))
                .isNull();

        assertThat(responseJson(result).size())
                .isEqualTo(expectedFields);
    }

    private void assertError(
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

        assertSafeResponse(result, 5);
    }

    private void assertMalformedUnicodeRejected(
            byte[] body
    ) throws Exception {

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        MvcResult result = mvc.perform(
                        request(
                                post(REGISTER)
                                        .contentType(
                                                MediaType.APPLICATION_JSON
                                        )
                                        .characterEncoding(
                                                StandardCharsets.UTF_8.name()
                                        )
                                        .content(body)
                        )
                )
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.traceId")
                        .value(TRACE))
                .andReturn();

        assertThat(
                responseJson(result)
                        .get("code")
                        .stringValue()
        ).isIn(
                "MALFORMED_REQUEST_BODY",
                "PASSWORD_POLICY_VIOLATION"
        );

        assertSafeResponse(result, 5);
    }

    // -------------------------------------------------------
    // Persistence and cache helpers
    // -------------------------------------------------------

    private OtpChallenge reload(
            UUID reference
    ) {

        return otpRepository
                .findByChallengeReference(reference)
                .orElseThrow();
    }

    private static String cacheKey(
            UUID reference
    ) {

        return "apexbank:otp:active:" + reference;
    }

    private void assertCached(
            OtpChallenge challenge
    ) {

        assertThat(
                redisStringStore.get(
                        cacheKey(
                                challenge.getChallengeReference()
                        )
                )
        ).contains(
                challenge.getLastCodeIssuedAt()
                        + "|"
                        + challenge.getCodeHash()
        );
    }

    private long count(String table) {

        return jdbc.sql(
                        "SELECT COUNT(*) FROM " + table
                )
                .query(Long.class)
                .single();
    }

    private List<Long> businessCounts() {

        return BUSINESS_TABLES.stream()
                .map(this::count)
                .toList();
    }

    private Snapshot snapshot() {

        return new Snapshot(
                businessCounts(),
                count("otp_challenge"),
                count("audit_log")
        );
    }

    private void assertRejectedWithoutBusinessEffects(
            Snapshot before
    ) {

        assertThat(snapshot())
                .isEqualTo(before);

        verifyNoInteractions(
                passwordEncoder,
                emailSender,
                generator
        );
    }

    private record Snapshot(
            List<Long> businessCounts,
            long challengeCount,
            long auditCount
    ) {
    }

    // -------------------------------------------------------
    // Cross-purpose OTP challenge isolation
    // -------------------------------------------------------

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = "REGISTER_CUSTOMER",
            mode = EnumSource.Mode.EXCLUDE
    )
    void ownedNonRegistrationChallengesCannotEnterRegistrationFlow(
            OtpPurpose purpose,
            @Autowired UserAccountRepository users,
            @Autowired EmployeeRepository employees,
            @Autowired OtpChallengeRepository challenges,
            @Autowired HmacOtpCodeHasher codeHasher,
            @Autowired OtpRateLimiter limiter
    ) throws Exception {

        CustomerFixture customer = customer();

        var employee = purpose.isEmployeeRecovery() ? EmployeeRecoveryChallengeFixture.create(purpose,
                clock.instant().minusSeconds(3600), users, employees, limiter) : null;
        UserAccount owner = employee != null ? employee.owner() : users.saveAndFlush(
                UserAccount.create(
                        customer.loginId(),
                        "synthetic-test-password-hash",
                        UserRole.CUSTOMER,
                        clock.instant().minusSeconds(3600)
                )
        );
        String code = employee == null ? CODE : EmployeeRecoveryChallengeFixture.CODE;

        // A pending challenge must not be verified or rotated
        // through the generic registration-only HTTP routes.

        UUID pendingReference = UUID.randomUUID();

        boolean bound = purpose.isProvisioningStepUp() || purpose.isCustomerBoundAction();
        OtpChallenge pending = OtpChallenge.create(
                pendingReference,
                owner,
                purpose,
                employee == null ? customer.email() : employee.email(),
                employee == null ? isolationContext(purpose, owner) : employee.context(),
                codeHasher.hash(
                        pendingReference,
                        purpose,
                        code
                ),
                bound ? "a".repeat(64) : null,
                bound ? "b".repeat(64) : null,
                clock.instant().plusSeconds(300),
                clock.instant().minusSeconds(60)
        );

        challenges.saveAndFlush(pending);

        assertNonRegistrationChallengeRejected(
                pendingReference, code
        );

        // Even an already verified challenge for another
        // purpose must never authorize customer registration.

        pending.markVerified(
                clock.instant(),
                clock.instant().plusSeconds(120)
        );

        challenges.saveAndFlush(pending);

        assertNonRegistrationChallengeRejected(
                pendingReference, code
        );
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {
                    "FORGOT_USER_ID",
                    "FORGOT_PASSWORD"
            }
    )
    void syntheticRecoveryChallengesCannotEnterRegistrationFlow(
            OtpPurpose purpose,
            @Autowired OtpChallengeRepository challenges,
            @Autowired HmacOtpCodeHasher codeHasher
    ) throws Exception {

        UUID reference = UUID.randomUUID();

        OtpChallenge synthetic = OtpChallenge.create(
                reference,
                null,
                purpose,
                null,
                isolationContext(purpose, null),
                codeHasher.hash(
                        reference,
                        purpose,
                        CODE
                ),
                null,
                null,
                clock.instant().plusSeconds(300),
                clock.instant().minusSeconds(60)
        );

        challenges.saveAndFlush(synthetic);

        assertThat(reload(reference).isSynthetic()).isTrue();

        assertNonRegistrationChallengeRejected(reference);

        assertThat(reload(reference).isSynthetic()).isTrue();
    }

    // -------------------------------------------------------
    // Ambiguous HTTP framing
    // -------------------------------------------------------

    @Test
    void duplicateContentLengthIsRejectedBeforeRegistration()
            throws Exception {

        CustomerFixture customer = customer();

        Snapshot before = snapshot();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        assertError(
                mvc.perform(
                        jsonPost(
                                REGISTER,
                                registrationBody(
                                        customer,
                                        jsonMapper.writeValueAsString(
                                                PASSWORD
                                        )
                                )
                        )
                                .header(
                                        "Content-Length",
                                        "100",
                                        "200"
                                )
                ),
                400,
                "VALIDATION_FAILED"
        );

        assertRejectedWithoutBusinessEffects(before);
    }

    @Test
    void conflictingContentLengthAndTransferEncodingAreRejected()
            throws Exception {

        CustomerFixture customer = customer();

        Snapshot before = snapshot();

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        assertError(
                mvc.perform(
                        jsonPost(
                                REGISTER,
                                registrationBody(
                                        customer,
                                        jsonMapper.writeValueAsString(
                                                PASSWORD
                                        )
                                )
                        )
                                .header(
                                        "Content-Length",
                                        "100"
                                )
                                .header(
                                        "Transfer-Encoding",
                                        "chunked"
                                )
                ),
                400,
                "VALIDATION_FAILED"
        );

        assertRejectedWithoutBusinessEffects(before);
    }

    private static Map<String, Object> isolationContext(
            OtpPurpose purpose,
            UserAccount owner
    ) {
        if (purpose == OtpPurpose.CUSTOMER_PHONE_NUMBER_CHANGE) {
            return Map.of("userAccountId", owner.getId().toString(), "generation", "d".repeat(64) + ":",
                    "authRevision", Long.toString(owner.getAuthRevision()));
        }
        if (purpose == OtpPurpose.CUSTOMER_UPI_PIN_MANAGEMENT) {
            return Map.of("customerId", UUID.randomUUID().toString(), "generation", "UNCONFIGURED", "authRevision", "1");
        }
        if (purpose.isCardAction()) {
            return Map.of("cardId", UUID.randomUUID().toString(), "generation", "ISSUED", "authRevision", "1");
        }
        if (purpose.isLoanAction()) {
            return Map.of("loanSubjectId", UUID.randomUUID().toString(), "generation", "d".repeat(64), "authRevision", "1");
        }
        if (purpose.isCustomerBoundAction()) {
            return Map.of("accountId", UUID.randomUUID().toString(), "generation", "ACTIVE:1", "authRevision", "1");
        }
        if (purpose.isProvisioningStepUp()) {
            return Map.of("version", 1, "binding", "c".repeat(64));
        }
        if (purpose == OtpPurpose.EMPLOYEE_CHANGE_PASSWORD) {
            return Map.of("passwordChangeBindingVersion", 2, "authRevision", 1,
                    "passwordBinding", "c".repeat(64), "employeeId", UUID.randomUUID().toString(), "role", "MANAGER");
        }
        if (purpose == OtpPurpose.FORGOT_USER_ID
                || purpose == OtpPurpose.FORGOT_PASSWORD) {

            return Map.of(
                    "recoveryIdentityDigest", "a".repeat(64),
                    "recoveryRateLimitDigest", "b".repeat(64)
            );
        }

        return null;
    }

    private void assertNonRegistrationChallengeRejected(
            UUID reference
    ) throws Exception {
        assertNonRegistrationChallengeRejected(reference, CODE);
    }

    private void assertNonRegistrationChallengeRejected(UUID reference, String code) throws Exception {

        Snapshot before = snapshot();

        String originalRow = challengeRow(reference);

        var originalCache =
                redisStringStore.get(cacheKey(reference));

        clearInvocations(
                passwordEncoder,
                emailSender,
                generator
        );

        assertError(
                verifyCode(reference, code),
                400,
                "INVALID_CHALLENGE"
        );

        assertError(
                mvc.perform(request(post(resendPath(reference)))),
                400,
                "INVALID_CHALLENGE"
        );

        assertError(
                complete(reference, KEY),
                400,
                "INVALID_CHALLENGE"
        );

        assertThat(challengeRow(reference))
                .isEqualTo(originalRow);

        assertThat(redisStringStore.get(cacheKey(reference)))
                .isEqualTo(originalCache);

        assertThat(idempotencyCount(reference)).isZero();

        assertRejectedWithoutBusinessEffects(before);
    }

    private String challengeRow(UUID reference) {

        return jdbc.sql("""
                SELECT to_jsonb(c)::text
                FROM otp_challenge c
                WHERE challenge_reference = :ref
                """)
                .param("ref", reference)
                .query(String.class)
                .single();
    }

    // -------------------------------------------------------
    // Adverse-scenario test helpers
    // -------------------------------------------------------

    private ResultActions registerRequest(
            CustomerFixture customer,
            String password
    ) throws Exception {

        return mvc.perform(
                jsonPost(
                        REGISTER,
                        registrationBody(
                                customer,
                                jsonMapper.writeValueAsString(
                                        password
                                )
                        )
                )
        );
    }

    private static List<MvcResult> race(
            Callable<MvcResult> first,
            Callable<MvcResult> second
    ) throws Exception {

        CountDownLatch ready = new CountDownLatch(2);

        CountDownLatch start = new CountDownLatch(1);

        var executor = Executors.newFixedThreadPool(2);

        try {

            var firstFuture = executor.submit(() -> {

                ready.countDown();

                if (!start.await(10, TimeUnit.SECONDS)) {

                    throw new AssertionError(
                            "Concurrent request start timed out"
                    );
                }

                return first.call();
            });

            var secondFuture = executor.submit(() -> {

                ready.countDown();

                if (!start.await(10, TimeUnit.SECONDS)) {

                    throw new AssertionError(
                            "Concurrent request start timed out"
                    );
                }

                return second.call();
            });

            assertThat(ready.await(10, TimeUnit.SECONDS))
                    .isTrue();

            start.countDown();

            return List.of(
                    firstFuture.get(30, TimeUnit.SECONDS),
                    secondFuture.get(30, TimeUnit.SECONDS)
            );

        } finally {

            start.countDown();

            executor.shutdownNow();

            assertThat(
                    executor.awaitTermination(
                            30,
                            TimeUnit.SECONDS
                    )
            ).isTrue();
        }
    }

    private void assertSingleNewRegistration(
            Snapshot before
    ) {

        assertThat(businessCounts())
                .isEqualTo(
                        before.businessCounts().stream()
                                .map(value -> value + 1)
                                .toList()
                );

        assertThat(count("otp_challenge"))
                .isEqualTo(before.challengeCount());

        assertThat(count("audit_log"))
                .isEqualTo(before.auditCount() + 2);
    }

    private long idempotencyCount(UUID reference) {

        return jdbc.sql("""
                SELECT COUNT(*)
                FROM idempotency_record
                WHERE registration_challenge_reference = :ref
                """)
                .param("ref", reference)
                .query(Long.class)
                .single();
    }

    private void assertConsumedExactlyOnce(
            UUID reference,
            String key
    ) {

        OtpChallenge consumed = reload(reference);

        assertThat(consumed.getStatus())
                .isEqualTo(OtpChallengeStatus.CONSUMED);

        assertThat(consumed.getConsumedAt())
                .isEqualTo(clock.instant());

        assertThat(consumed.getContextPayload()).isNull();

        assertThat(consumed.getUserAccount()).isNull();

        assertThat(consumed.getIdempotencyKey())
                .isEqualTo(IdempotencyService.digestKey(key));

        assertThat(idempotencyCount(reference))
                .isEqualTo(1L);

        assertThat(jdbc.sql("""
                SELECT COUNT(*)
                FROM idempotency_record
                WHERE registration_challenge_reference = :ref
                  AND operation_type = 'REGISTRATION_COMPLETION'
                  AND status = 'COMPLETED'
                  AND result_reference IS NOT NULL
                  AND idempotency_key_digest = :digest
                """)
                .param("ref", reference)
                .param(
                        "digest",
                        IdempotencyService.digestKey(key)
                )
                .query(Long.class)
                .single())
                .isEqualTo(1L);

        assertThat(jdbc.sql("""
                SELECT COUNT(*)
                FROM audit_log
                WHERE action = 'OTP_CHALLENGE_CONSUMED'
                  AND entity_type = 'OTP_CHALLENGE'
                  AND entity_id = :id
                """)
                .param("id", consumed.getId().toString())
                .query(Long.class)
                .single())
                .isEqualTo(1L);

        assertThat(redisStringStore.get(cacheKey(reference)))
                .isEmpty();
    }

    private void assertPendingChallengeUnchanged(
            OtpChallenge original,
            OtpChallenge actual
    ) {

        assertThat(original.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(actual.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertChallengeStateUnchanged(original, actual);
    }

    private void assertVerifiedChallengeUnchanged(
            OtpChallenge original,
            OtpChallenge actual
    ) {

        assertThat(original.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(actual.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(actual.getConsumedAt()).isNull();

        assertThat(actual.getIdempotencyKey()).isNull();

        assertThat(actual.getContextPayload()).isNotNull();

        assertChallengeStateUnchanged(original, actual);
    }

    private void assertChallengeStateUnchanged(
            OtpChallenge original,
            OtpChallenge actual
    ) {

        assertThat(actual.getId())
                .isEqualTo(original.getId());

        assertThat(actual.getChallengeReference())
                .isEqualTo(original.getChallengeReference());

        assertThat(actual.getPurpose())
                .isEqualTo(original.getPurpose());

        assertThat(actual.getStatus())
                .isEqualTo(original.getStatus());

        assertThat(actual.getUserAccount()).isNull();

        assertThat(actual.getTargetEmail())
                .isEqualTo(original.getTargetEmail());

        assertThat(actual.getAttemptCount())
                .isEqualTo(original.getAttemptCount());

        assertThat(actual.getCodeHash())
                .isEqualTo(original.getCodeHash());

        assertThat(actual.getExpiresAt())
                .isEqualTo(original.getExpiresAt());

        assertThat(actual.getLastCodeIssuedAt())
                .isEqualTo(original.getLastCodeIssuedAt());

        assertThat(actual.getVerifiedAt())
                .isEqualTo(original.getVerifiedAt());

        assertThat(actual.getConsumedAt())
                .isEqualTo(original.getConsumedAt());

        assertThat(actual.getContextPayload())
                .isEqualTo(original.getContextPayload());

        assertThat(actual.getRequestFingerprint())
                .isEqualTo(original.getRequestFingerprint());

        assertThat(actual.getIdempotencyKey())
                .isEqualTo(original.getIdempotencyKey());

        assertThat(actual.getCreatedAt())
                .isEqualTo(original.getCreatedAt());

        assertThat(actual.getUpdatedAt())
                .isEqualTo(original.getUpdatedAt());
    }

    // -------------------------------------------------------
    // Unique synthetic customer fixtures
    // -------------------------------------------------------

    private static CustomerFixture customer() {

        int number = SEQUENCE.incrementAndGet();

        return new CustomerFixture(
                "http-lifecycle-" + number,
                "http-lifecycle-" + number + "@example.com",
                String.format(
                        Locale.ROOT,
                        "9%09d",
                        number
                )
        );
    }

    private record CustomerFixture(
            String loginId,
            String email,
            String phoneNumber
    ) {

        @Override
        public String toString() {

            return "CustomerFixture[REDACTED]";
        }
    }

    // -------------------------------------------------------
    // Isolated infrastructure and controllable clock
    // -------------------------------------------------------

    @TestConfiguration(proxyBeanMethods = false)
    static class Infrastructure {

        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> redisContainer() {

            return new GenericContainer<>(
                    DockerImageName.parse("redis:7.4-alpine")
            ).withExposedPorts(6379);
        }

        @Bean
        @Primary
        TestClock registrationHttpClock() {

            return new TestClock(
                    new AtomicReference<>(NOW),
                    ZoneOffset.UTC
            );
        }
    }

    static final class TestClock extends Clock {

        private final AtomicReference<Instant> time;

        private final ZoneId zone;

        TestClock(
                AtomicReference<Instant> time,
                ZoneId zone
        ) {

            this.time = time;
            this.zone = zone;
        }

        void set(Instant instant) {

            time.set(instant);
        }

        void advance(Duration duration) {

            time.updateAndGet(
                    current -> current.plus(duration)
            );
        }

        @Override
        public Instant instant() {

            return time.get();
        }

        @Override
        public ZoneId getZone() {

            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {

            return new TestClock(time, zone);
        }
    }
}
