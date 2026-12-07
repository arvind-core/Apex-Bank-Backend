package com.apexbank.modules.auth.application.registration;

import com.apexbank.modules.auth.application.otp.RegistrationFlowOtpTestSupport;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService;
import com.apexbank.modules.auth.application.registration.context.RegistrationContext;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Address;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Profile;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.redis.RedisStringStore;

import java.time.*;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "spring.datasource.hikari.maximum-pool-size=5"
})
@ActiveProfiles("test")
@Import({
        TestcontainersConfiguration.class,
        RegistrationFlowIntegrationTest.Infrastructure.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RegistrationFlowIntegrationTest extends RegistrationFlowOtpTestSupport {

    private static final Instant NOW =
            Instant.parse("2026-12-07T10:00:00Z");

    private static final String IP = "192.0.2.10";

    private static final String PASSWORD =
            "  test registration password  ";

    private static final String CODE = "004729";

    private static final String REPLACEMENT = "835162";

    private static final String CACHE_PREFIX =
            "apexbank:otp:active:";

    private static final List<String> IDENTITY_TABLES = List.of(
            "user_account",
            "customer",
            "customer_preferences",
            "trust_score",
            "trust_score_history",
            "upi",
            "idempotency_record"
    );

    @Autowired
    private RegistrationInitiationService initiation;

    @Autowired
    private OtpChallengeApplicationService challenges;

    @Autowired
    private OtpChallengeRepository repository;

    @Autowired
    private UserAccountRepository users;

    @Autowired
    private CustomerIdentityService customerIdentityService;

    @Autowired
    private HmacOtpCodeHasher hasher;

    @Autowired
    private JdbcClient jdbc;

    @MockitoSpyBean
    private RedisStringStore cache;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private GenericContainer<?> redisContainer;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private TestClock clock;

    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    @MockitoSpyBean
    private SecureRandomOtpGenerator generator;

    @MockitoBean
    private EmailSender emailSender;


    @BeforeEach
    void setUp() throws Exception {

        clock.set(NOW);

        // These containers belong exclusively to this test context.
        var flush = redisContainer.execInContainer(
                "redis-cli", "FLUSHDB"
        );

        assertThat(flush.getExitCode()).isZero();

        jdbc.sql("""
                INSERT INTO bank_configuration (
                    id, otp_length, otp_validity_seconds,
                    otp_max_attempts, otp_consumption_seconds,
                    otp_resend_cooldown_seconds,
                    created_at, updated_at
                ) VALUES (
                    1, 6, 300, 3, 120, 60,
                    CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
                )
                """).update();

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

    // Successful registration initiation

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void initiatesRegistrationWithoutCreatingPermanentIdentity(CapturedOutput output) {

        RegistrationInput input = input(100);

        List<Long> before = identityCounts();

        long challengeCount = repository.count();

        doAnswer(invocation -> {

            assertOutsideTransaction();

            return invocation.callRealMethod();

        }).when(passwordEncoder)
                .encode(any(CharSequence.class));

        doAnswer(invocation -> {

            assertOutsideTransaction();

            assertThat(repository.count())
                    .isEqualTo(challengeCount + 1);

            assertThat(count("audit_log"))
                    .isPositive();

            return null;

        }).when(emailSender)
                .send(anyString(), anyString(), anyString());

        int logStart = output.getAll().length();
        var response = initiation.initiate(input, IP);
        assertThat(output.getAll().substring(logStart))
                .contains("OTP_CHALLENGE_ISSUED", "REGISTRATION_INITIATION_SUCCEEDED")
                .doesNotContain(input.password(), input.profile().email(), input.loginId());

        assertThat(response.status())
                .isEqualTo("VERIFICATION_REQUIRED");

        assertThat(response.expiresAt())
                .isEqualTo(NOW.plusSeconds(300));

        OtpChallenge stored = reload(response.challengeId());

        assertThat(stored.getPurpose())
                .isEqualTo(OtpPurpose.REGISTER_CUSTOMER);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(stored.getUserAccount()).isNull();

        assertThat(stored.getIdempotencyKey()).isNull();

        assertThat(stored.getAttemptCount()).isZero();

        assertThat(stored.getCodeHash())
                .isEqualTo(hasher.hash(
                        response.challengeId(),
                        OtpPurpose.REGISTER_CUSTOMER,
                        CODE
                ));

        RegistrationContext context =
                RegistrationContext.requireBoundContext(
                        stored,
                        customerIdentityService
                );

        assertThat(context.loginId())
                .isEqualTo(input.loginId());

        assertThat(context.passwordHash())
                .startsWith("$argon2id$");

        assertThat(passwordEncoder.matches(
                PASSWORD,
                context.passwordHash()
        )).isTrue();

        assertThat(passwordEncoder.matches(
                PASSWORD.trim(),
                context.passwordHash()
        )).isFalse();

        assertThat(stored.getContextPayload().toString())
                .doesNotContain(PASSWORD, CODE);

        assertThat(identityCounts())
                .isEqualTo(before);

        assertThat(repository.count())
                .isEqualTo(challengeCount + 1);

        assertThat(auditCount(stored, "OTP_CHALLENGE_ISSUED"))
                .isEqualTo(1);

        assertCache(stored);

        verify(emailSender).send(
                eq(input.profile().email()),
                anyString(),
                contains(CODE)
        );

        verify(passwordEncoder).encode(PASSWORD);
    }

    @Test
    void repeatedInitiationCreatesIndependentBoundChallenges() {

        RegistrationInput input = input(101);

        var first = initiation.initiate(input, IP);
        var second = initiation.initiate(input, IP);

        OtpChallenge a = reload(first.challengeId());
        OtpChallenge b = reload(second.challengeId());

        assertThat(first.challengeId())
                .isNotEqualTo(second.challengeId());

        assertThat(a.getRequestFingerprint())
                .isNotEqualTo(b.getRequestFingerprint());

        assertThat(a.getContextPayload().get("passwordHash"))
                .isNotEqualTo(
                        b.getContextPayload().get("passwordHash")
                );

        verify(emailSender, times(2))
                .send(anyString(), anyString(), anyString());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void activeCacheFailureDoesNotInvalidateCommittedRegistration(CapturedOutput output) {

        // Fail active OTP cache publication only.
        // Mandatory Redis rate limiting remains operational.
        doThrow(
                new org.springframework.dao.QueryTimeoutException(
                        "Test cache publication failure"
                )
        ).when(cache).set(
                startsWith(CACHE_PREFIX),
                anyString(),
                any(Duration.class)
        );

        int logStart = output.getAll().length();
        var initial = initiation.initiate(input(504), IP);

        OtpChallenge stored = reload(initial.challengeId());

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(auditCount(stored, "OTP_CHALLENGE_ISSUED"))
                .isEqualTo(1);

        assertThat(cache.get(
                CACHE_PREFIX + initial.challengeId()
        )).isEmpty();

        verify(emailSender).send(
                eq(stored.getTargetEmail()),
                anyString(),
                contains(CODE)
        );

        // PostgreSQL remains authoritative when the
        // optional active OTP cache is unavailable.
        var verified = challenges.verify(
                initial.challengeId(),
                CODE,
                IP
        );

        assertThat(verified.status())
                .isEqualTo("VERIFIED");

        assertThat(reload(initial.challengeId()).getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(output.getAll().substring(logStart))
                .contains("OTP_CACHE_PUBLICATION_FAILED", "OTP_CHALLENGE_VERIFIED")
                .doesNotContain("Test cache publication failure", CODE, stored.getTargetEmail());
    }

    // Early rejection and orchestration

    @Test
    void rejectsInvalidTrustedIpBeforeHashingOrDelivery() {

        long before = repository.count();

        assertError(
                () -> initiation.initiate(input(102), "invalid-ip"),
                "OTP_CLIENT_IP_UNAVAILABLE",
                503
        );

        assertNoIssuance(before);
    }

    @Test
    void rejectsInvalidPasswordBeforeHashing() {

        RegistrationInput valid = input(103);

        RegistrationInput invalid = new RegistrationInput(
                valid.loginId(),
                "too short",
                valid.profile()
        );

        long before = repository.count();

        assertError(
                () -> initiation.initiate(invalid, IP),
                "PASSWORD_POLICY_VIOLATION",
                400
        );

        assertNoIssuance(before);
    }

    @Test
    void rejectsMissingProfileBeforeHashing() {

        long before = repository.count();

        assertError(
                () -> initiation.initiate(
                        new RegistrationInput(
                                "example",
                                PASSWORD,
                                null
                        ),
                        IP
                ),
                "VALIDATION_FAILED",
                400
        );

        assertNoIssuance(before);
    }

    @Test
    void rejectsDuplicateLoginBeforeHashing() {

        RegistrationInput input = input(104);

        users.saveAndFlush(
                UserAccount.create(
                        input.loginId(),
                        "existing-test-hash",
                        UserRole.CUSTOMER,
                        NOW
                )
        );

        long before = repository.count();

        assertError(
                () -> initiation.initiate(input, IP),
                "LOGIN_ID_ALREADY_IN_USE",
                409
        );

        assertNoIssuance(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"email", "phone"})
    void rejectsExistingCustomerContactBeforeHashing(
            String duplicate
    ) {

        RegistrationInput existing =
                input(duplicate.equals("email") ? 105 : 106);

        new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> {

                    UserAccount user = users.saveAndFlush(
                            UserAccount.create(
                                    existing.loginId(),
                                    "existing-test-hash",
                                    UserRole.CUSTOMER,
                                    NOW
                            )
                    );

                    customerIdentityService.create(
                            user.getId(),
                            existing.profile(),
                            false,
                            false
                    );
                });

        RegistrationInput candidate = replaceIdentity(
                input(107),
                existing,
                duplicate
        );

        long before = repository.count();

        assertError(
                () -> initiation.initiate(candidate, IP),
                duplicate.equals("email")
                        ? "EMAIL_ALREADY_IN_USE"
                        : "MOBILE_NUMBER_ALREADY_IN_USE",
                409
        );

        assertNoIssuance(before);
    }

    @Test
    void missingPolicyPreventsPasswordHashing() {

        jdbc.sql("""
                DELETE FROM bank_configuration
                WHERE id = 1
                """).update();

        long before = repository.count();

        assertError(
                () -> initiation.initiate(input(108), IP),
                "OTP_POLICY_UNAVAILABLE",
                503
        );

        assertNoIssuance(before);
    }

    @Test
    void rejectsExecutionInsideCallerTransaction() {

        long before = repository.count();

        assertThatThrownBy(() ->
                new TransactionTemplate(transactionManager)
                        .executeWithoutResult(status ->
                                initiation.initiate(input(109), IP)
                        )
        ).isInstanceOf(
                IllegalTransactionStateException.class
        );

        assertNoIssuance(before);
    }

    @Test
    void passwordHashingFailureDoesNotPersistOrDeliverChallenge() {

        long before = repository.count();

        doThrow(new IllegalStateException("Test encoding failure"))
                .when(passwordEncoder).encode(PASSWORD);

        assertThatThrownBy(() ->
                initiation.initiate(input(110), IP)
        ).isInstanceOf(IllegalStateException.class);

        assertThat(repository.count()).isEqualTo(before);

        verifyNoInteractions(emailSender);
    }

    // Registration rate limiting against real Redis

    @ParameterizedTest
    @ValueSource(strings = {"login", "email", "phone"})
    void stableIdentityQuotaSurvivesOtherIdentifierAndIpChanges(
            String identifier
    ) {

        RegistrationInput target = input(200);

        long before = repository.count();

        for (int i = 0; i < 5; i++) {

            RegistrationInput candidate = replaceIdentity(
                    input(210 + i),
                    target,
                    identifier
            );

            initiation.initiate(
                    candidate,
                    "192.0.2." + (20 + i)
            );
        }

        clearInvocations(passwordEncoder, emailSender);

        RegistrationInput rejected = replaceIdentity(
                input(220),
                target,
                identifier
        );

        assertError(
                () -> initiation.initiate(rejected, "192.0.2.30"),
                "RATE_LIMIT_EXCEEDED",
                429
        );

        assertNoIssuance(before + 5);

        var keys = redis.keys("apexbank:auth:otp:rl:*");

        assertThat(keys).isNotEmpty();

        assertThat(keys).allSatisfy(key -> {

            assertThat(key)
                    .doesNotContain(
                            target.loginId(),
                            target.profile().email(),
                            target.profile().phoneNumber()
                    );

            assertThat(key)
                    .matches(".*:[0-9a-f]{64}");
        });
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void ipQuotaAppliesEvenToInvalidRegistrationInputs(CapturedOutput output) {

        int logStart = output.getAll().length();
        long before = repository.count();

        for (int i = 0; i < 30; i++) {

            assertError(
                    () -> initiation.initiate(null, IP),
                    "VALIDATION_FAILED",
                    400
            );
        }

        assertError(
                () -> initiation.initiate(input(230), IP),
                "RATE_LIMIT_EXCEEDED",
                429
        );

        assertNoIssuance(before);
        assertThat(output.getAll().substring(logStart)).contains("OTP_RATE_LIMIT_REJECTED", "RATE_LIMIT_EXCEEDED")
                .doesNotContain(IP);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void unavailableRedisPreventsRegistrationAndResend(CapturedOutput output)
            throws Exception {

        var initial = initiation.initiate(input(231), IP);

        OtpChallenge stored = reload(initial.challengeId());

        int logStart = output.getAll().length();
        long before = repository.count();

        clearInvocations(passwordEncoder, emailSender);

        try {

            var pause = redisContainer.execInContainer(
                    "redis-cli",
                    "CLIENT", "PAUSE", "15000", "ALL"
            );

            assertThat(pause.getExitCode()).isZero();

            assertError(
                    () -> initiation.initiate(input(232), IP),
                    "OTP_RATE_LIMIT_UNAVAILABLE",
                    503
            );

            assertError(
                    () -> challenges.resend(initial.challengeId(), IP),
                    "OTP_RATE_LIMIT_UNAVAILABLE",
                    503
            );

        } finally {

            var unpause = redisContainer.execInContainer(
                    "redis-cli", "CLIENT", "UNPAUSE"
            );

            assertThat(unpause.getExitCode()).isZero();
        }

        assertNoIssuance(before);

        assertUnchanged(stored, reload(initial.challengeId()));
        assertThat(output.getAll().substring(logStart)).contains("OTP_RATE_LIMIT_UNAVAILABLE")
                .doesNotContain(IP, initial.challengeId().toString(), stored.getTargetEmail());
    }

    // Resend lifecycle

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void resendWithinCooldownReusesMetadataWithoutDelivery(CapturedOutput output) {

        var initial = initiation.initiate(input(300), IP);

        OtpChallenge before = reload(initial.challengeId());

        clock.advance(Duration.ofSeconds(30));

        clearInvocations(emailSender, generator, passwordEncoder);

        int logStart = output.getAll().length();
        var result = challenges.resend(initial.challengeId(), IP);
        assertThat(output.getAll().substring(logStart)).contains("OTP_CHALLENGE_REUSED")
                .doesNotContain("event=\"OTP_CHALLENGE_RESENT\"");

        assertThat(result.status()).isEqualTo("RESENT");

        assertThat(result.challengeId())
                .isEqualTo(initial.challengeId());

        assertThat(result.expiresAt())
                .isEqualTo(initial.expiresAt());

        assertUnchanged(before, reload(initial.challengeId()));

        assertThat(auditCount(before, "OTP_CHALLENGE_RESENT"))
                .isZero();

        verifyNoInteractions(
                emailSender,
                generator,
                passwordEncoder
        );
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void resendRotatesCodeWithoutChangingRegistrationBinding(CapturedOutput output) {

        var initial = initiation.initiate(input(301), IP);
        int verificationLogStart = output.getAll().length();

        assertError(
                () -> challenges.verify(
                        initial.challengeId(),
                        "111111",
                        IP
                ),
                "INVALID_OTP",
                400
        );

        OtpChallenge before = reload(initial.challengeId());

        assertThat(before.getAttemptCount()).isEqualTo(1);

        clock.advance(Duration.ofSeconds(60));

        clearInvocations(emailSender, passwordEncoder);

        int logStart = output.getAll().length();
        var result = challenges.resend(initial.challengeId(), IP);
        assertThat(output.getAll().substring(logStart)).contains("OTP_CHALLENGE_RESENT");

        OtpChallenge after = reload(initial.challengeId());

        assertThat(result.challengeId())
                .isEqualTo(initial.challengeId());

        assertThat(result.expiresAt())
                .isEqualTo(initial.expiresAt());

        assertBindingPreserved(before, after);

        assertThat(after.getCodeHash())
                .isNotEqualTo(before.getCodeHash())
                .isEqualTo(hasher.hash(
                        initial.challengeId(),
                        OtpPurpose.REGISTER_CUSTOMER,
                        REPLACEMENT
                ));

        assertThat(after.getLastCodeIssuedAt())
                .isEqualTo(NOW.plusSeconds(60));

        assertThat(auditCount(after, "OTP_CHALLENGE_RESENT"))
                .isEqualTo(1);

        assertCache(after);

        verify(emailSender).send(
                eq(after.getTargetEmail()),
                anyString(),
                contains(REPLACEMENT)
        );

        verifyNoInteractions(passwordEncoder);

        assertError(
                () -> challenges.verify(
                        initial.challengeId(),
                        CODE,
                        IP
                ),
                "INVALID_OTP",
                400
        );

        var verified = challenges.verify(
                initial.challengeId(),
                REPLACEMENT,
                IP
        );

        assertThat(verified.status()).isEqualTo("VERIFIED");
        assertThat(output.getAll().substring(verificationLogStart))
                .contains("OTP_VERIFICATION_REJECTED", "INVALID_OTP", "OTP_CHALLENGE_VERIFIED")
                .doesNotContain(initial.challengeId().toString(), after.getTargetEmail(), after.getCodeHash());

        assertThat(reload(initial.challengeId()).getAttemptCount())
                .isEqualTo(2);

        assertThat(cache.get(
                CACHE_PREFIX + initial.challengeId()
        )).isEmpty();
    }

    @Test
    void rejectsExpiredRegistrationResend() {

        var initial = initiation.initiate(input(302), IP);

        OtpChallenge before = reload(initial.challengeId());

        clock.advance(Duration.ofMinutes(5));

        clearInvocations(emailSender);

        assertError(
                () -> challenges.resend(initial.challengeId(), IP),
                "CHALLENGE_EXPIRED",
                409
        );

        assertUnchanged(before, reload(initial.challengeId()));

        verifyNoInteractions(emailSender);
    }

    @Test
    void rejectsVerifiedRegistrationResend() {

        var initial = initiation.initiate(input(303), IP);

        challenges.verify(initial.challengeId(), CODE, IP);

        OtpChallenge before = reload(initial.challengeId());

        assertThat(before.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        clearInvocations(emailSender);

        assertError(
                () -> challenges.resend(initial.challengeId(), IP),
                "INVALID_CHALLENGE",
                400
        );

        assertUnchanged(before, reload(initial.challengeId()));

        verifyNoInteractions(emailSender);
    }

    @Test
    void exhaustedAttemptsCannotBeResetByResend() {

        var initial = initiation.initiate(input(304), IP);

        for (int i = 0; i < 3; i++) {

            assertError(
                    () -> challenges.verify(
                            initial.challengeId(),
                            "111111",
                            IP
                    ),
                    "INVALID_OTP",
                    400
            );
        }

        clock.advance(Duration.ofSeconds(60));

        OtpChallenge before = reload(initial.challengeId());

        clearInvocations(emailSender);

        assertError(
                () -> challenges.resend(initial.challengeId(), IP),
                "OTP_ATTEMPTS_EXCEEDED",
                409
        );

        assertThat(before.getAttemptCount()).isEqualTo(3);

        assertUnchanged(before, reload(initial.challengeId()));

        verifyNoInteractions(emailSender);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "version",
            "fingerprint",
            "destination",
            "idempotency"
    })
    void malformedOrMismatchedContextCannotBeResent(
            String corruption
    ) {

        var initial = initiation.initiate(input(305), IP);

        String assignment = switch (corruption) {

            case "version" ->
                    "context_payload = jsonb_set("
                            + "context_payload, '{version}', '2'::jsonb)";

            case "fingerprint" ->
                    "request_fingerprint = repeat('a', 64)";

            case "destination" ->
                    "target_email = 'different@example.com'";

            case "idempotency" ->
                    "idempotency_key = 'unexpected-key'";

            default -> throw new IllegalArgumentException();
        };

        jdbc.sql(
                "UPDATE otp_challenge SET " + assignment
                        + " WHERE challenge_reference = :reference"
        ).param("reference", initial.challengeId())
                .update();

        OtpChallenge before = reload(initial.challengeId());

        clock.advance(Duration.ofSeconds(60));

        clearInvocations(emailSender);

        assertError(
                () -> challenges.resend(initial.challengeId(), IP),
                "INVALID_CHALLENGE",
                400
        );

        assertUnchanged(before, reload(initial.challengeId()));

        verifyNoInteractions(emailSender);
    }

    @Test
    void rejectsUnknownChallenge() {

        assertError(
                () -> challenges.resend(UUID.randomUUID(), IP),
                "INVALID_CHALLENGE",
                400
        );

        verifyNoInteractions(emailSender);
    }

    @Test
    void resendChallengeQuotaCannotBeBypassedUsingDifferentIps() {

        var initial = initiation.initiate(input(306), IP);

        clearInvocations(emailSender);

        for (int i = 0; i < 3; i++) {

            challenges.resend(
                    initial.challengeId(),
                    "192.0.2." + (40 + i)
            );
        }

        assertError(
                () -> challenges.resend(
                        initial.challengeId(),
                        "192.0.2.44"
                ),
                "RATE_LIMIT_EXCEEDED",
                429
        );

        verifyNoInteractions(emailSender);
    }

    @Test
    void resendIdentityQuotaSpansMultipleRegistrationChallenges() {

        RegistrationInput input = input(307);

        var first = initiation.initiate(input, IP);
        var second = initiation.initiate(input, IP);

        clearInvocations(emailSender);

        for (int i = 0; i < 3; i++) {
            challenges.resend(first.challengeId(), IP);
        }

        for (int i = 0; i < 2; i++) {
            challenges.resend(second.challengeId(), IP);
        }

        assertError(
                () -> challenges.resend(second.challengeId(), IP),
                "RATE_LIMIT_EXCEEDED",
                429
        );

        verifyNoInteractions(emailSender);
    }

    // Transactional rollback and delivery failures

    @Test
    void auditFailureRollsBackRegistrationInitiation() {

        long before = repository.count();

        var beforeKeys = redis.keys(CACHE_PREFIX + "*");

        rejectAuditAction("OTP_CHALLENGE_ISSUED");

        try {

            assertThatThrownBy(() ->
                    initiation.initiate(input(400), IP)
            ).isInstanceOf(RuntimeException.class);

            assertThat(repository.count())
                    .isEqualTo(before);

            assertThat(redis.keys(CACHE_PREFIX + "*"))
                    .isEqualTo(beforeKeys);

            verifyNoInteractions(emailSender);

        } finally {

            removeAuditRejection();
        }
    }

    @Test
    void auditFailureRollsBackRegistrationCodeRotation() {

        var initial = initiation.initiate(input(401), IP);

        OtpChallenge before = reload(initial.challengeId());

        clock.advance(Duration.ofSeconds(60));

        clearInvocations(emailSender);

        rejectAuditAction("OTP_CHALLENGE_RESENT");

        try {

            assertThatThrownBy(() ->
                    challenges.resend(initial.challengeId(), IP)
            ).isInstanceOf(RuntimeException.class);

            assertUnchanged(before, reload(initial.challengeId()));

            assertCache(before);

            verifyNoInteractions(emailSender);

        } finally {

            removeAuditRejection();
        }
    }

    @Test
    void smtpFailureDoesNotRollBackCommittedRegistrationChallenge() {

        RegistrationInput input = input(402);

        long before = repository.count();

        doThrow(new EmailDeliveryException())
                .when(emailSender)
                .send(anyString(), anyString(), anyString());

        assertThatThrownBy(() ->
                initiation.initiate(input, IP)
        ).isInstanceOf(EmailDeliveryException.class);

        assertThat(repository.count())
                .isEqualTo(before + 1);

        UUID reference = jdbc.sql("""
                SELECT challenge_reference
                FROM otp_challenge
                WHERE target_email = :email
                  AND purpose = 'REGISTER_CUSTOMER'
                """)
                .param("email", input.profile().email())
                .query(UUID.class)
                .single();

        OtpChallenge stored = reload(reference);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertCache(stored);

        assertThat(auditCount(stored, "OTP_CHALLENGE_ISSUED"))
                .isEqualTo(1);
    }

    // Concurrency

    @Test
    void verificationWinningRacePreventsRegistrationResend()
            throws Exception {

        var initial = initiation.initiate(input(501), IP);

        UUID reference = initial.challengeId();

        OtpChallenge before = reload(reference);

        clock.advance(Duration.ofSeconds(60));

        clearInvocations(emailSender, generator, passwordEncoder);

        CountDownLatch admitted = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);

        // Pause resend after real Redis admission but before
        // the issuer enters its persistence transaction.
        pauseAfterResendAdmission(reference, admitted, proceed);

        try (ExecutorService executor =
                     Executors.newSingleThreadExecutor()) {

            Future<?> resend = executor.submit(() ->
                    assertError(
                            () -> challenges.resend(reference, IP),
                            "INVALID_CHALLENGE",
                            400
                    )
            );

            try {

                assertThat(admitted.await(10, TimeUnit.SECONDS))
                        .isTrue();

                var verified = challenges.verify(
                        reference,
                        CODE,
                        IP
                );

                assertThat(verified.status())
                        .isEqualTo("VERIFIED");

            } finally {

                proceed.countDown();
            }

            resend.get(15, TimeUnit.SECONDS);
        }

        OtpChallenge after = reload(reference);

        assertThat(after.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(after.getCodeHash())
                .isEqualTo(before.getCodeHash());

        assertThat(after.getContextPayload())
                .isEqualTo(before.getContextPayload());

        assertThat(after.getRequestFingerprint())
                .isEqualTo(before.getRequestFingerprint());

        assertThat(after.getLastCodeIssuedAt())
                .isEqualTo(before.getLastCodeIssuedAt());

        assertThat(auditCount(after, "OTP_CHALLENGE_RESENT"))
                .isZero();

        assertThat(cache.get(CACHE_PREFIX + reference))
                .isEmpty();

        verifyNoInteractions(
                emailSender,
                generator,
                passwordEncoder
        );
    }

    @Test
    void consumedRegistrationChallengeCannotBeResent() {

        var initial = initiation.initiate(input(502), IP);

        UUID reference = initial.challengeId();

        challenges.verify(reference, CODE, IP);

        // Seed a consumed lifecycle state for this test only.
        // Registration completion itself belongs to Increment 7D.
        new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> {

                    OtpChallenge challenge = repository
                            .findByChallengeReferenceForUpdate(reference)
                            .orElseThrow();

                    challenge.markConsumed(clock.instant());

                    repository.saveAndFlush(challenge);
                });

        OtpChallenge before = reload(reference);

        assertThat(before.getStatus())
                .isEqualTo(OtpChallengeStatus.CONSUMED);

        assertThat(before.getContextPayload())
                .isNull();

        clearInvocations(emailSender, generator, passwordEncoder);

        assertError(
                () -> challenges.resend(reference, IP),
                "INVALID_CHALLENGE",
                400
        );

        assertUnchanged(before, reload(reference));

        assertThat(auditCount(before, "OTP_CHALLENGE_RESENT"))
                .isZero();

        verifyNoInteractions(
                emailSender,
                generator,
                passwordEncoder
        );
    }

    @Test
    void registrationResendCannotRotateLoginChallenge() {

        UserAccount owner = users.saveAndFlush(
                UserAccount.create(
                        "resend-purpose-test",
                        "existing-test-hash",
                        UserRole.CUSTOMER,
                        NOW
                )
        );

        UUID reference = UUID.randomUUID();

        repository.saveAndFlush(
                OtpChallenge.create(
                        reference,
                        owner,
                        OtpPurpose.LOGIN,
                        "login@example.com",
                        null,
                        hasher.hash(
                                reference,
                                OtpPurpose.LOGIN,
                                CODE
                        ),
                        null,
                        null,
                        NOW.plusSeconds(300),
                        NOW
                )
        );

        clock.advance(Duration.ofSeconds(60));

        OtpChallenge before = reload(reference);

        assertError(
                () -> challenges.resend(reference, IP),
                "INVALID_CHALLENGE",
                400
        );

        assertUnchanged(before, reload(reference));

        assertThat(auditCount(before, "OTP_CHALLENGE_RESENT"))
                .isZero();

        verifyNoInteractions(
                emailSender,
                generator,
                passwordEncoder
        );
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void challengePersistenceFailurePreventsAuditCacheAndDelivery(
            CapturedOutput output
    ) {
        RegistrationInput registration = input(503);

        long challengeCount = repository.count();

        long auditCount = count("audit_log");

        var cacheKeys = redis.keys(CACHE_PREFIX + "*");

        jdbc.sql("""
        ALTER TABLE otp_challenge
        ADD CONSTRAINT chk_test_registration_insert
        CHECK (purpose <> 'REGISTER_CUSTOMER')
        NOT VALID
        """).update();

        try {

            int outputStart = output.getAll().length();

            assertThatThrownBy(() ->
                    initiation.initiate(registration, IP)
            ).isInstanceOf(
                    org.springframework.dao.DataIntegrityViolationException.class
            );

            assertThat(repository.count())
                    .isEqualTo(challengeCount);

            assertThat(count("audit_log"))
                    .isEqualTo(auditCount);

            assertThat(redis.keys(CACHE_PREFIX + "*"))
                    .isEqualTo(cacheKeys);

            verifyNoInteractions(emailSender);

            String failureOutput =
                    output.getAll().substring(outputStart);

            // Useful database diagnostics remain available.
            assertThat(failureOutput)
                    .contains("chk_test_registration_insert")
                    .doesNotContain("event=\"OTP_CHALLENGE_ISSUED\"",
                            "event=\"REGISTRATION_INITIATION_SUCCEEDED\"");

            // Sensitive registration values must not appear
            // in application error logs.
            assertThat(failureOutput)
                    .doesNotContain(
                            "Failing row contains",
                            registration.loginId(),
                            registration.password(),
                            registration.profile().fullName(),
                            registration.profile().email(),
                            registration.profile().phoneNumber(),
                            registration.profile().address().line1(),
                            "$argon2id$",
                            "passwordHash"
                    );

        } finally {

            jdbc.sql("""
            ALTER TABLE otp_challenge
            DROP CONSTRAINT chk_test_registration_insert
            """).update();
        }
    }

    @Test
    void concurrentResendsProduceOnlyOneRotationAndDelivery()
            throws Exception {

        var initial = initiation.initiate(input(500), IP);

        OtpChallenge before = reload(initial.challengeId());

        clock.advance(Duration.ofSeconds(60));

        clearInvocations(emailSender, generator, passwordEncoder);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor =
                     Executors.newFixedThreadPool(2)) {

            Callable<OtpChallengeApplicationService.ResendResponse>
                    task = () -> {

                ready.countDown();

                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("Start timeout");
                }

                return challenges.resend(
                        initial.challengeId(),
                        IP
                );
            };

            var first = executor.submit(task);
            var second = executor.submit(task);

            try {

                assertThat(ready.await(10, TimeUnit.SECONDS))
                        .isTrue();

            } finally {

                start.countDown();
            }

            assertThat(first.get(15, TimeUnit.SECONDS)
                    .challengeId()).isEqualTo(initial.challengeId());

            assertThat(second.get(15, TimeUnit.SECONDS)
                    .challengeId()).isEqualTo(initial.challengeId());
        }

        OtpChallenge after = reload(initial.challengeId());

        assertBindingPreserved(before, after);

        assertThat(after.getCodeHash())
                .isEqualTo(hasher.hash(
                        initial.challengeId(),
                        OtpPurpose.REGISTER_CUSTOMER,
                        REPLACEMENT
                ));

        assertThat(auditCount(after, "OTP_CHALLENGE_RESENT"))
                .isEqualTo(1);

        verify(emailSender, times(1)).send(
                eq(after.getTargetEmail()),
                anyString(),
                contains(REPLACEMENT)
        );

        verifyNoInteractions(passwordEncoder);

        assertCache(after);
    }

    // Helpers

    private static RegistrationInput input(int number) {

        return new RegistrationInput(
                "customer-" + number,
                PASSWORD,
                new Profile(
                        "Example Customer",
                        LocalDate.of(2000, 1, 15),
                        "customer-" + number + "@example.com",
                        String.format(
                                Locale.ROOT,
                                "9%09d",
                                number
                        ),
                        new Address(
                                "Example Road",
                                null,
                                "Bengaluru",
                                "Karnataka",
                                "560001",
                                "IN"
                        ),
                        null
                )
        );
    }

    private static RegistrationInput replaceIdentity(
            RegistrationInput candidate,
            RegistrationInput target,
            String field
    ) {

        Profile profile = candidate.profile();

        return new RegistrationInput(
                field.equals("login")
                        ? target.loginId()
                        : candidate.loginId(),
                candidate.password(),
                new Profile(
                        profile.fullName(),
                        profile.dateOfBirth(),
                        field.equals("email")
                                ? target.profile().email()
                                : profile.email(),
                        field.equals("phone")
                                ? target.profile().phoneNumber()
                                : profile.phoneNumber(),
                        profile.address(),
                        profile.nickname()
                )
        );
    }

    private OtpChallenge reload(UUID reference) {

        return repository.findByChallengeReference(reference)
                .orElseThrow();
    }

    private long count(String table) {

        return jdbc.sql("SELECT COUNT(*) FROM " + table)
                .query(Long.class)
                .single();
    }

    private List<Long> identityCounts() {

        return IDENTITY_TABLES.stream()
                .map(this::count)
                .toList();
    }

    private long auditCount(
            OtpChallenge challenge,
            String action
    ) {

        return jdbc.sql("""
                SELECT COUNT(*)
                FROM audit_log
                WHERE action = :action
                  AND entity_type = 'OTP_CHALLENGE'
                  AND entity_id = :entityId
                """)
                .param("action", action)
                .param("entityId", challenge.getId().toString())
                .query(Long.class)
                .single();
    }

    private void assertCache(OtpChallenge challenge) {

        assertThat(cache.get(
                CACHE_PREFIX + challenge.getChallengeReference()
        )).contains(
                challenge.getLastCodeIssuedAt()
                        + "|" + challenge.getCodeHash()
        );
    }

    private void assertNoIssuance(long previousCount) {

        assertThat(repository.count())
                .isEqualTo(previousCount);

        verify(passwordEncoder, never())
                .encode(any(CharSequence.class));

        verifyNoInteractions(emailSender);
    }

    private static void assertOutsideTransaction() {

        assertThat(TransactionSynchronizationManager
                .isActualTransactionActive()).isFalse();

        assertThat(TransactionSynchronizationManager
                .isSynchronizationActive()).isFalse();
    }

    private static void assertBindingPreserved(
            OtpChallenge before,
            OtpChallenge after
    ) {

        assertThat(after.getId())
                .isEqualTo(before.getId());

        assertThat(after.getChallengeReference())
                .isEqualTo(before.getChallengeReference());

        assertThat(after.getPurpose())
                .isEqualTo(before.getPurpose());

        assertThat(after.getTargetEmail())
                .isEqualTo(before.getTargetEmail());

        assertThat(after.getContextPayload())
                .isEqualTo(before.getContextPayload());

        assertThat(after.getRequestFingerprint())
                .isEqualTo(before.getRequestFingerprint());

        assertThat(after.getIdempotencyKey())
                .isEqualTo(before.getIdempotencyKey());

        assertThat(after.getExpiresAt())
                .isEqualTo(before.getExpiresAt());

        assertThat(after.getCreatedAt())
                .isEqualTo(before.getCreatedAt());

        assertThat(after.getAttemptCount())
                .isEqualTo(before.getAttemptCount());

        assertThat(after.getStatus())
                .isEqualTo(before.getStatus());
    }

    private static void assertUnchanged(
            OtpChallenge before,
            OtpChallenge after
    ) {

        assertBindingPreserved(before, after);

        assertThat(after.getCodeHash())
                .isEqualTo(before.getCodeHash());

        assertThat(after.getUpdatedAt())
                .isEqualTo(before.getUpdatedAt());

        assertThat(after.getLastCodeIssuedAt())
                .isEqualTo(before.getLastCodeIssuedAt());
    }

    private void rejectAuditAction(String action) {

        jdbc.sql("""
                ALTER TABLE audit_log
                ADD CONSTRAINT chk_test_registration_audit
                CHECK (action <> '%s') NOT VALID
                """.formatted(action))
                .update();
    }

    private void removeAuditRejection() {

        jdbc.sql("""
                ALTER TABLE audit_log
                DROP CONSTRAINT chk_test_registration_audit
                """).update();
    }

    private static void assertError(
            Runnable operation,
            String code,
            int status
    ) {

        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {

                            assertThat(exception.getErrorCode())
                                    .isEqualTo(code);

                            assertThat(exception.getStatus().value())
                                    .isEqualTo(status);
                        }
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

        @Bean
        @Primary
        TestClock registrationTestClock() {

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
