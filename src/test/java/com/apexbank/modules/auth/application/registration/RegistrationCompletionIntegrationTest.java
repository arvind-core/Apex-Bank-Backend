package com.apexbank.modules.auth.application.registration;

import org.springframework.context.ApplicationContext;
import com.apexbank.modules.auth.application.otp.OtpConsumerTestAccess;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService;
import com.apexbank.modules.auth.application.registration.context.RegistrationContext;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.config.registration.RegistrationCompletionProperties;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Address;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Profile;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.exception.ApexBankException;

import jakarta.persistence.EntityManager;

import java.time.*;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "apexbank.upi.bank-suffix=upi-test",
        "spring.datasource.hikari.maximum-pool-size=5"
})
@ActiveProfiles("test")
@Import({
        TestcontainersConfiguration.class,
        RegistrationCompletionIntegrationTest.Infrastructure.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class RegistrationCompletionIntegrationTest {

    private static final Instant NOW =
            Instant.parse("2026-12-07T10:00:00Z");

    private static final String IP = "192.0.2.10";

    private static final String OTHER_IP = "192.0.2.11";

    private static final String PASSWORD =
            "  completion test password  ";

    private static final String CODE = "004729";

    private static final String KEY =
            "registration-completion-secret-test-key";

    private static final String OTHER_KEY =
            "registration-completion-other-key";

    private static final Duration RETENTION =
            Duration.ofMinutes(10);

    private static final int INITIAL_SCORE = 47;

    private static final AtomicInteger SEQUENCE =
            new AtomicInteger(10000);

    private static final List<String> BUSINESS_TABLES = List.of(
            "user_account",
            "customer",
            "customer_preferences",
            "trust_score",
            "trust_score_history",
            "upi",
            "idempotency_record"
    );

    private static final RegistrationCompletionProperties
            TEST_PROPERTIES =
            new RegistrationCompletionProperties(
                    false,
                    true,
                    RETENTION
            );

    @Autowired
    private RegistrationInitiationService initiation;

    @Autowired
    private RegistrationCompletionService completion;

    @Autowired
    private OtpChallengeApplicationService challenges;

    @Autowired
    private ApplicationContext applicationContext;

    private OtpConsumerTestAccess consumer;

    @Autowired
    private OtpChallengeRepository repository;

    @Autowired
    private UserAccountRepository users;

    @Autowired
    private CustomerIdentityService customerIdentityService;

    @Autowired
    private IdempotencyService idempotencyService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private GenericContainer<?> redisContainer;

    @Autowired
    private TestClock clock;

    @MockitoSpyBean
    private SecureRandomOtpGenerator generator;

    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    @MockitoSpyBean
    private RegistrationIdentityValidator identityValidator;

    @MockitoBean
    private EmailSender emailSender;

    @MockitoBean
    private RegistrationCompletionProperties properties;

    @BeforeEach
    void setUp() throws Exception {

        consumer = new OtpConsumerTestAccess(
                applicationContext
        );

        clock.set(NOW);

        var flush = redisContainer.execInContainer(
                "redis-cli", "FLUSHDB"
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

        doReturn(CODE)
                .when(generator).generate(6);

        when(properties.requireInitialPreferences())
                .thenAnswer(invocation ->
                        TEST_PROPERTIES.requireInitialPreferences()
                );

        when(properties.usableIdempotencyRetention())
                .thenAnswer(invocation ->
                        TEST_PROPERTIES.usableIdempotencyRetention()
                );
    }

    @AfterEach
    void removePolicy() {

        jdbc.sql("""
                DELETE FROM bank_configuration
                WHERE id = 1
                """).update();
    }

    // Successful atomic registration

    @Test
    void createsCompleteCustomerIdentityAndPreservesStoredHash() {

        RegistrationInput input = input();

        UUID reference = verified(input);

        OtpChallenge original = reload(reference);

        RegistrationContext context =
                RegistrationContext.requireBoundContext(
                        original,
                        customerIdentityService
                );

        String storedHash = context.passwordHash();

        List<Long> before = businessCounts();

        long audits = count("audit_log");

        clearInvocations(passwordEncoder, emailSender);

        var result = completion.complete(
                reference,
                KEY,
                IP
        );

        assertThat(result.status()).isEqualTo("REGISTERED");

        assertSingleRegistration(before);

        assertThat(count("audit_log"))
                .isEqualTo(audits + 2);

        UUID userId = jdbc.sql("""
                SELECT id
                FROM user_account
                WHERE login_id = :login
                """)
                .param("login", input.loginId())
                .query(UUID.class)
                .single();

        var user = users.findById(userId).orElseThrow();

        assertThat(user.getRole().name())
                .isEqualTo("CUSTOMER");

        assertThat(user.getStatus().name())
                .isEqualTo("ACTIVE");

        assertThat(user.getLastLoginAt()).isNull();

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

        verify(passwordEncoder, never())
                .encode(any(CharSequence.class));

        verifyNoInteractions(emailSender);

        UUID customerId = jdbc.sql("""
                SELECT id
                FROM customer
                WHERE user_account_id = :id
                """)
                .param("id", userId)
                .query(UUID.class)
                .single();

        assertThat(jdbc.sql("""
                SELECT full_name
                FROM customer
                WHERE id = :id
                """)
                .param("id", customerId)
                .query(String.class)
                .single())
                .isEqualTo(input.profile().fullName());

        assertThat(jdbc.sql("""
                SELECT email
                FROM customer
                WHERE id = :id
                """)
                .param("id", customerId)
                .query(String.class)
                .single())
                .isEqualTo(input.profile().email());

        assertThat(jdbc.sql("""
                SELECT phone_number
                FROM customer
                WHERE id = :id
                """)
                .param("id", customerId)
                .query(String.class)
                .single())
                .isEqualTo(input.profile().phoneNumber());

        assertThat(jdbc.sql("""
                SELECT marketing_email_enabled
                FROM customer_preferences
                WHERE customer_id = :id
                """)
                .param("id", customerId)
                .query(Boolean.class)
                .single())
                .isFalse();

        assertThat(jdbc.sql("""
                SELECT non_critical_telegram_enabled
                FROM customer_preferences
                WHERE customer_id = :id
                """)
                .param("id", customerId)
                .query(Boolean.class)
                .single())
                .isTrue();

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
                        input.profile().phoneNumber()
                                + "@upi-test"
                );

        OtpChallenge consumed = reload(reference);

        assertThat(consumed.getStatus())
                .isEqualTo(OtpChallengeStatus.CONSUMED);

        assertThat(consumed.getConsumedAt())
                .isEqualTo(NOW);

        assertThat(consumed.getContextPayload()).isNull();

        assertThat(consumed.getRequestFingerprint())
                .isEqualTo(original.getRequestFingerprint());

        assertThat(consumed.getIdempotencyKey())
                .isEqualTo(IdempotencyService.digestKey(KEY))
                .isNotEqualTo(KEY);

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
                .param("digest", IdempotencyService.digestKey(KEY))
                .param(
                        "fingerprint",
                        completionFingerprint(reference).digest()
                )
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

        assertThat(otpAuditCount(consumed))
                .isEqualTo(1L);
    }

    // Invalid request and challenge states

    @Test
    void rejectsMissingChallengeReference() {

        var before = snapshot();

        assertError(
                () -> completion.complete(null, KEY, IP),
                "VALIDATION_FAILED",
                400
        );

        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "invalid key",
            "invalid/key",
            "invalid\nkey"
    })
    void rejectsMalformedIdempotencyKeys(String key) {

        UUID reference = verified(input());

        var before = snapshot();

        assertError(
                () -> completion.complete(reference, key, IP),
                "VALIDATION_FAILED",
                400
        );

        assertThat(snapshot()).isEqualTo(before);

        assertVerifiedAndUnbound(reference);
    }

    @Test
    void rejectsNullIdempotencyKey() {

        UUID reference = verified(input());

        var before = snapshot();

        assertError(
                () -> completion.complete(reference, null, IP),
                "VALIDATION_FAILED",
                400
        );

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void rejectsUnknownChallengeAndRollsBackClaim() {

        var before = snapshot();

        assertError(
                () -> completion.complete(
                        UUID.randomUUID(),
                        KEY,
                        IP
                ),
                "INVALID_CHALLENGE",
                400
        );

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void rejectsPendingChallenge() {

        UUID reference = initiation.initiate(
                input(),
                IP
        ).challengeId();

        var before = snapshot();

        assertError(
                () -> completion.complete(reference, KEY, IP),
                "INVALID_CHALLENGE",
                400
        );

        assertThat(snapshot()).isEqualTo(before);

        assertThat(reload(reference).getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);
    }

    @Test
    void rejectsVerifiedChallengeAtExpirationBoundary() {

        UUID reference = verified(input());

        clock.set(reload(reference).getExpiresAt());

        var before = snapshot();

        assertError(
                () -> completion.complete(reference, KEY, IP),
                "CHALLENGE_EXPIRED",
                409
        );

        assertThat(snapshot()).isEqualTo(before);

        assertVerifiedAndUnbound(reference);
    }

    @Test
    void rejectsOwnedLoginChallenge() {

        RegistrationInput input = input();

        UserAccount owner = users.saveAndFlush(
                UserAccount.create(
                        input.loginId(),
                        "test-owner-hash",
                        UserRole.CUSTOMER,
                        NOW
                )
        );

        UUID reference = UUID.randomUUID();

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                owner,
                OtpPurpose.LOGIN,
                input.profile().email(),
                null,
                "test-code-hash",
                null,
                null,
                NOW.plusSeconds(300),
                NOW
        );

        challenge.markVerified(
                NOW,
                NOW.plusSeconds(120)
        );

        repository.saveAndFlush(challenge);

        var before = snapshot();

        assertError(
                () -> completion.complete(reference, KEY, IP),
                "INVALID_CHALLENGE",
                400
        );

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void rejectsInvalidTrustedIp() {

        UUID reference = verified(input());

        var before = snapshot();

        assertError(
                () -> completion.complete(
                        reference,
                        KEY,
                        "invalid-ip"
                ),
                "OTP_CLIENT_IP_UNAVAILABLE",
                503
        );

        assertThat(snapshot()).isEqualTo(before);

        assertVerifiedAndUnbound(reference);
    }

    @Test
    void rejectsCallerOwnedTransaction() {

        UUID reference = verified(input());

        var before = snapshot();

        assertThatThrownBy(() ->
                transaction().executeWithoutResult(status ->
                        completion.complete(reference, KEY, IP)
                )
        ).isInstanceOf(
                IllegalTransactionStateException.class
        );

        assertThat(snapshot()).isEqualTo(before);
    }

    // Authoritative context validation

    @ParameterizedTest
    @ValueSource(strings = {
            "version",
            "passwordHash",
            "email",
            "missingField",
            "fingerprint",
            "targetEmail"
    })
    void rejectsTamperedRegistrationSnapshot(String tampering) {

        UUID reference = verified(input());

        String update = switch (tampering) {

            case "version" -> """
                    context_payload = jsonb_set(
                        context_payload,
                        '{version}',
                        '99'::jsonb
                    )
                    """;

            case "passwordHash" -> """
                    context_payload = jsonb_set(
                        context_payload,
                        '{passwordHash}',
                        '"invalid-hash"'::jsonb
                    )
                    """;

            case "email" -> """
                    context_payload = jsonb_set(
                        context_payload,
                        '{email}',
                        '"tampered@example.com"'::jsonb
                    )
                    """;

            case "missingField" -> """
                    context_payload =
                        context_payload - 'phoneNumber'
                    """;

            case "fingerprint" -> """
                    request_fingerprint = repeat('f', 64)
                    """;

            case "targetEmail" -> """
                    target_email = 'tampered@example.com'
                    """;

            default -> throw new AssertionError(tampering);
        };

        jdbc.sql("""
                UPDATE otp_challenge
                SET %s
                WHERE challenge_reference = :ref
                """.formatted(update))
                .param("ref", reference)
                .update();

        var before = snapshot();

        OtpChallenge original = reload(reference);

        assertError(
                () -> completion.complete(reference, KEY, IP),
                "INVALID_CHALLENGE",
                400
        );

        assertThat(snapshot()).isEqualTo(before);

        assertChallengeUnchanged(
                original,
                reload(reference)
        );
    }

    @Test
    void rejectsExistingDifferentCompletionBinding() {

        UUID reference = verified(input());

        jdbc.sql("""
                UPDATE otp_challenge
                SET idempotency_key = :digest
                WHERE challenge_reference = :ref
                """)
                .param(
                        "digest",
                        IdempotencyService.digestKey(OTHER_KEY)
                )
                .param("ref", reference)
                .update();

        var before = snapshot();

        OtpChallenge original = reload(reference);

        assertError(
                () -> completion.complete(reference, KEY, IP),
                "INVALID_CHALLENGE",
                400
        );

        assertThat(snapshot()).isEqualTo(before);

        assertChallengeUnchanged(
                original,
                reload(reference)
        );
    }

    @Test
    void consumerRefreshesAuthoritativeStateUnderLock() {

        UUID reference = verified(input());

        OtpChallenge original = reload(reference);

        transaction().executeWithoutResult(status -> {

            OtpChallenge cached = repository
                    .findByChallengeReference(reference)
                    .orElseThrow();

            assertThat(entityManager.contains(cached))
                    .isTrue();

            String changedFingerprint = "f".repeat(64);

            jdbc.sql("""
                    UPDATE otp_challenge
                    SET request_fingerprint = :fingerprint
                    WHERE challenge_reference = :ref
                    """)
                    .param("fingerprint", changedFingerprint)
                    .param("ref", reference)
                    .update();

            OtpChallenge authoritative =
                    consumer.lockVerifiedRegistration(reference);

            assertThat(authoritative.getRequestFingerprint())
                    .isEqualTo(changedFingerprint);

            status.setRollbackOnly();
        });

        assertChallengeUnchanged(
                original,
                reload(reference)
        );
    }

    @Test
    void flushedBindingSurvivesConsumerRefreshWithinTransaction() {

        UUID reference = verified(input());

        OtpChallenge original = reload(reference);

        String digest = IdempotencyService.digestKey(KEY);

        var before = snapshot();

        transaction().executeWithoutResult(status -> {

            OtpChallenge locked =
                    consumer.lockVerifiedRegistration(reference);

            consumer.bindRegistrationCompletion(
                    reference,
                    locked.getRequestFingerprint(),
                    digest
            );

            consumer.consumeBoundRegistration(
                    reference,
                    locked.getRequestFingerprint(),
                    digest
            );

            OtpChallenge consumed = reload(reference);

            assertThat(consumed.getStatus())
                    .isEqualTo(OtpChallengeStatus.CONSUMED);

            assertThat(consumed.getContextPayload()).isNull();

            assertThat(consumed.getIdempotencyKey())
                    .isEqualTo(digest);

            status.setRollbackOnly();
        });

        assertThat(snapshot()).isEqualTo(before);

        assertChallengeUnchanged(
                original,
                reload(reference)
        );
    }

    @Test
    void newConsumerMethodsRequireCallerTransaction() {

        UUID reference = verified(input());

        assertThatThrownBy(() ->
                consumer.lockVerifiedRegistration(reference)
        ).isInstanceOf(
                IllegalTransactionStateException.class
        );

        assertThatThrownBy(() ->
                consumer.bindRegistrationCompletion(
                        reference,
                        "a".repeat(64),
                        IdempotencyService.digestKey(KEY)
                )
        ).isInstanceOf(
                IllegalTransactionStateException.class
        );
    }

    @Test
    void consumerRejectsReadOnlyTransaction() {

        UUID reference = verified(input());

        TransactionTemplate readOnly = transaction();

        readOnly.setReadOnly(true);

        assertThatThrownBy(() ->
                readOnly.execute(status ->
                        consumer.lockVerifiedRegistration(reference)
                )
        ).isInstanceOf(
                IllegalTransactionStateException.class
        );
    }

    // Missing operational configuration

    @ParameterizedTest
    @ValueSource(strings = {"marketing", "telegram"})
    void missingPreferencePreventsNewRegistration(String preference) {

        UUID reference = verified(input());

        RegistrationCompletionProperties incomplete =
                new RegistrationCompletionProperties(
                        preference.equals("marketing")
                                ? null : Boolean.FALSE,
                        preference.equals("telegram")
                                ? null : Boolean.TRUE,
                        RETENTION
                );

        when(properties.requireInitialPreferences())
                .thenAnswer(invocation ->
                        incomplete.requireInitialPreferences()
                );

        var before = snapshot();

        OtpChallenge original = reload(reference);

        assertError(
                () -> completion.complete(reference, KEY, IP),
                "REGISTRATION_CONFIGURATION_UNAVAILABLE",
                503
        );

        assertThat(snapshot()).isEqualTo(before);

        assertChallengeUnchanged(
                original,
                reload(reference)
        );
    }

    @Test
    void missingRetentionDoesNotCreateProcessingClaim() {

        UUID reference = verified(input());

        when(properties.usableIdempotencyRetention())
                .thenReturn(Optional.empty());

        var before = snapshot();

        assertError(
                () -> completion.complete(reference, KEY, IP),
                "REGISTRATION_CONFIGURATION_UNAVAILABLE",
                503
        );

        assertThat(snapshot()).isEqualTo(before);

        assertVerifiedAndUnbound(reference);
    }

    @Test
    void missingInitialTrustScoreRollsBackEarlierWrites() {

        UUID reference = verified(input());

        jdbc.sql("""
                UPDATE bank_configuration
                SET initial_trust_score = NULL
                WHERE id = 1
                """).update();

        var before = snapshot();

        OtpChallenge original = reload(reference);

        assertError(
                () -> completion.complete(reference, KEY, IP),
                "TRUST_SCORE_POLICY_UNAVAILABLE",
                503
        );

        assertThat(snapshot()).isEqualTo(before);

        assertChallengeUnchanged(
                original,
                reload(reference)
        );
    }

    // Identifier availability rechecks

    @ParameterizedTest
    @CsvSource({
            "login, LOGIN_ID_ALREADY_IN_USE",
            "email, EMAIL_ALREADY_IN_USE",
            "phone, MOBILE_NUMBER_ALREADY_IN_USE"
    })
    void rechecksIdentifiersAfterVerification(
            String field,
            String expectedCode
    ) {

        RegistrationInput existing = input();

        RegistrationInput candidate = replaceIdentity(
                input(),
                existing,
                field
        );

        UUID first = verified(existing);

        UUID second = verified(candidate);

        completion.complete(first, KEY, IP);

        var before = snapshot();

        assertError(
                () -> completion.complete(
                        second,
                        OTHER_KEY,
                        OTHER_IP
                ),
                expectedCode,
                409
        );

        assertThat(snapshot()).isEqualTo(before);

        assertVerifiedAndUnbound(second);
    }

    // Idempotent completion and retained replay

    @Test
    void sameKeyReplaysWithoutAdditionalWrites(CapturedOutput output) {

        UUID reference = verified(input());
        int logStart = output.getAll().length();

        var first = completion.complete(
                reference,
                KEY,
                IP
        );

        var before = snapshot();

        clearInvocations(identityValidator, emailSender);

        var replay = completion.complete(
                reference,
                KEY,
                OTHER_IP
        );

        assertThat(replay).isEqualTo(first);

        String eventLogs = output.getAll().substring(logStart);
        assertThat(eventLogs).contains("IDEMPOTENCY_REPLAYED", "OTP_CHALLENGE_CONSUMED");
        assertThat(eventLogs.split("event=\"CUSTOMER_REGISTRATION_COMPLETED\"", -1)).hasSize(2);
        assertThat(eventLogs.split("event=\"IDEMPOTENCY_COMPLETED\"", -1)).hasSize(2);
        assertThat(eventLogs.split("event=\"IDEMPOTENCY_REPLAYED\"", -1)).hasSize(2);
        assertThat(eventLogs).doesNotContain(KEY, PASSWORD);

        assertThat(snapshot()).isEqualTo(before);

        verify(identityValidator, never())
                .requireAvailableIdentifiers(any());

        verifyNoInteractions(emailSender);
    }

    @Test
    void differentKeyCannotReuseConsumedChallenge() {

        UUID reference = verified(input());

        completion.complete(reference, KEY, IP);

        var before = snapshot();

        assertError(
                () -> completion.complete(
                        reference,
                        OTHER_KEY,
                        IP
                ),
                "CHALLENGE_ALREADY_CONSUMED",
                409
        );

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void retainedReplayWorksAfterOtpChallengeDeletion() {

        UUID reference = verified(input());

        var first = completion.complete(
                reference,
                KEY,
                IP
        );

        clock.advance(Duration.ofSeconds(121));

        deleteChallenge(reference);

        var before = snapshot();

        assertThat(
                completion.complete(reference, KEY, IP)
        ).isEqualTo(first);

        assertThat(snapshot()).isEqualTo(before);

        assertError(
                () -> completion.complete(
                        reference,
                        OTHER_KEY,
                        IP
                ),
                "INVALID_CHALLENGE",
                400
        );

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void retainedReplayDoesNotRequireCurrentProductConfiguration() {

        UUID reference = verified(input());

        var first = completion.complete(
                reference,
                KEY,
                IP
        );

        clock.advance(Duration.ofSeconds(121));

        deleteChallenge(reference);

        when(properties.usableIdempotencyRetention())
                .thenReturn(Optional.empty());

        when(properties.requireInitialPreferences())
                .thenThrow(
                        RegistrationCompletionProperties.unavailable()
                );

        jdbc.sql("""
                DELETE FROM bank_configuration
                WHERE id = 1
                """).update();

        clearInvocations(properties);

        var before = snapshot();

        assertThat(
                completion.complete(reference, KEY, IP)
        ).isEqualTo(first);

        assertThat(snapshot()).isEqualTo(before);

        verify(properties, never())
                .requireInitialPreferences();

        assertError(
                () -> completion.complete(
                        reference,
                        OTHER_KEY,
                        IP
                ),
                "REGISTRATION_CONFIGURATION_UNAVAILABLE",
                503
        );

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void replayWithValidRetentionIgnoresMissingPreferences() {

        UUID reference = verified(input());

        var first = completion.complete(reference, KEY, IP);

        when(properties.requireInitialPreferences())
                .thenThrow(
                        RegistrationCompletionProperties.unavailable()
                );

        clearInvocations(properties);

        var before = snapshot();

        assertThat(
                completion.complete(reference, KEY, IP)
        ).isEqualTo(first);

        assertThat(snapshot()).isEqualTo(before);

        verify(properties, never())
                .requireInitialPreferences();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void expiredIdempotencyContextIsRejected(
            boolean retentionConfigured
    ) {

        UUID reference = verified(input());

        completion.complete(reference, KEY, IP);

        clock.advance(RETENTION);

        if (!retentionConfigured) {

            when(properties.usableIdempotencyRetention())
                    .thenReturn(Optional.empty());
        }

        var before = snapshot();

        assertError(
                () -> completion.complete(reference, KEY, IP),
                "IDEMPOTENCY_CONFLICT",
                409
        );

        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void mismatchedRetainedFingerprintIsRejected(
            boolean retentionConfigured
    ) {

        UUID reference = verified(input());

        completion.complete(reference, KEY, IP);

        jdbc.sql("""
                UPDATE idempotency_record
                SET request_fingerprint = repeat('f', 64)
                WHERE registration_challenge_reference = :ref
                """)
                .param("ref", reference)
                .update();

        if (!retentionConfigured) {

            when(properties.usableIdempotencyRetention())
                    .thenReturn(Optional.empty());
        }

        var before = snapshot();

        assertError(
                () -> completion.complete(reference, KEY, IP),
                "IDEMPOTENCY_CONFLICT",
                409
        );

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void replayOnlyLookupRequiresWritableTransaction() {

        UUID reference = UUID.randomUUID();

        assertThatThrownBy(() ->
                idempotencyService.replayRegistration(
                        reference,
                        KEY,
                        completionFingerprint(reference)
                )
        ).isInstanceOf(
                IllegalTransactionStateException.class
        );
    }

    @Test
    void replayOnlyLookupDoesNotCreateRecordForMissingResult() {

        UUID reference = UUID.randomUUID();

        var before = snapshot();

        var result = transaction().execute(status ->
                idempotencyService.replayRegistration(
                        reference,
                        KEY,
                        completionFingerprint(reference)
                )
        );

        assertThat(result).isEmpty();

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void identicalKeyCanBeUsedForDifferentRegistrationChallenges() {

        UUID first = verified(input());

        UUID second = verified(input());

        List<Long> before = businessCounts();

        completion.complete(first, KEY, IP);

        completion.complete(second, KEY, IP);

        assertThat(businessCounts())
                .isEqualTo(
                        before.stream()
                                .map(value -> value + 2)
                                .toList()
                );
    }

    // Database failure injection and atomic rollback

    @ParameterizedTest
    @CsvSource({
            "idempotency_record, false",
            "otp_challenge, idempotency_key IS NULL",
            "user_account, false",
            "customer, false",
            "customer_preferences, false",
            "trust_score, false",
            "trust_score_history, false",
            "upi, false",
            "otp_challenge, status <> 'CONSUMED'",
            "audit_log, action <> 'OTP_CHALLENGE_CONSUMED'",
            "audit_log, action <> 'CUSTOMER_REGISTRATION_COMPLETED'",
            "idempotency_record, status <> 'COMPLETED'"
    })
    void rollsBackEveryWriteWhenPersistenceStageFails(
            String table,
            String predicate
    ) {

        UUID reference = verified(input());

        OtpChallenge original = reload(reference);

        var before = snapshot();

        clearInvocations(emailSender, passwordEncoder);

        // Only fixed, test-defined table names and predicates
        // reach this SQL helper.
        rejectWrites(table, predicate);

        try {

            assertThatThrownBy(() ->
                    completion.complete(reference, KEY, IP)
            ).isInstanceOf(RuntimeException.class);

            assertThat(snapshot()).isEqualTo(before);

            assertChallengeUnchanged(
                    original,
                    reload(reference)
            );

            verifyNoInteractions(emailSender);

            verify(passwordEncoder, never())
                    .encode(any(CharSequence.class));

        } finally {

            removeWriteRejection(table);
        }

        // The failed operation must not poison the key
        // or permanently alter the verified challenge.
        assertThat(
                completion.complete(reference, KEY, IP)
                        .status()
        ).isEqualTo("REGISTERED");

        assertSingleRegistration(before.businessCounts());

        assertThat(count("audit_log"))
                .isEqualTo(before.auditCount() + 2);
    }

    @Test
    void unexpectedUpiFailureRollsBackEntireRegistration() {

        UUID reference = verified(input());

        var before = snapshot();

        OtpChallenge original = reload(reference);

        rejectWrites("upi", "false");

        try {

            assertThatThrownBy(() ->
                    completion.complete(reference, KEY, IP)
            )
                    .isInstanceOf(RuntimeException.class)
                    .isNotInstanceOf(ApexBankException.class);

            assertThat(snapshot()).isEqualTo(before);

            assertChallengeUnchanged(
                    original,
                    reload(reference)
            );

        } finally {

            removeWriteRejection("upi");
        }
    }

    // Actual Redis protection

    @Test
    void challengeQuotaProtectsCommittedReplaysAcrossIps() {

        UUID reference = verified(input());

        completion.complete(reference, KEY, IP);

        var before = snapshot();

        // The configured challenge limit is ten.
        // First completion has already consumed one.
        for (int i = 0; i < 9; i++) {

            assertThat(
                    completion.complete(
                            reference,
                            KEY,
                            "192.0.2." + (20 + i)
                    ).status()
            ).isEqualTo("REGISTERED");
        }

        assertError(
                () -> completion.complete(
                        reference,
                        KEY,
                        OTHER_IP
                ),
                "RATE_LIMIT_EXCEEDED",
                429
        );

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void unknownChallengeReferencesAreRateLimited() {

        UUID unknown = UUID.randomUUID();

        var before = snapshot();

        for (int i = 0; i < 10; i++) {

            assertError(
                    () -> completion.complete(
                            unknown,
                            KEY,
                            IP
                    ),
                    "INVALID_CHALLENGE",
                    400
            );
        }

        assertError(
                () -> completion.complete(
                        unknown,
                        KEY,
                        OTHER_IP
                ),
                "RATE_LIMIT_EXCEEDED",
                429
        );

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void ipQuotaProtectsRequestsWithoutChallengeReferences() {

        var before = snapshot();

        for (int i = 0; i < 120; i++) {

            assertError(
                    () -> completion.complete(null, KEY, IP),
                    "VALIDATION_FAILED",
                    400
            );
        }

        assertError(
                () -> completion.complete(null, KEY, IP),
                "RATE_LIMIT_EXCEEDED",
                429
        );

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void verificationAndCompletionHaveIndependentChallengeBudgets() {

        UUID reference = verified(input());

        completion.complete(reference, KEY, IP);

        for (int i = 0; i < 9; i++) {

            assertThat(
                    completion.complete(reference, KEY, IP)
                            .status()
            ).isEqualTo("REGISTERED");
        }

        assertError(
                () -> completion.complete(reference, KEY, IP),
                "RATE_LIMIT_EXCEEDED",
                429
        );
    }

    @Test
    void unavailableRedisPreventsNewCompletionAndReplay()
            throws Exception {

        UUID completed = verified(input());

        completion.complete(completed, KEY, IP);

        UUID pendingCompletion = verified(input());

        var before = snapshot();

        try {

            var pause = redisContainer.execInContainer(
                    "redis-cli",
                    "CLIENT", "PAUSE", "15000", "ALL"
            );

            assertThat(pause.getExitCode()).isZero();

            assertError(
                    () -> completion.complete(
                            pendingCompletion,
                            KEY,
                            IP
                    ),
                    "OTP_RATE_LIMIT_UNAVAILABLE",
                    503
            );

            assertError(
                    () -> completion.complete(
                            completed,
                            KEY,
                            IP
                    ),
                    "OTP_RATE_LIMIT_UNAVAILABLE",
                    503
            );

        } finally {

            var unpause = redisContainer.execInContainer(
                    "redis-cli",
                    "CLIENT", "UNPAUSE"
            );

            assertThat(unpause.getExitCode()).isZero();
        }

        assertThat(snapshot()).isEqualTo(before);

        assertVerifiedAndUnbound(pendingCompletion);
    }

    // Concurrent completion of the same challenge

    @Test
    void concurrentSameKeyRequestsCreateExactlyOneIdentity()
            throws Exception {

        UUID reference = verified(input());

        List<Long> before = businessCounts();

        long audits = count("audit_log");

        List<String> outcomes = race(
                () -> outcome(reference, KEY, IP),
                () -> outcome(reference, KEY, OTHER_IP)
        );

        assertThat(outcomes)
                .containsExactly(
                        "REGISTERED",
                        "REGISTERED"
                );

        assertSingleRegistration(before);

        assertThat(count("audit_log"))
                .isEqualTo(audits + 2);

        assertThat(otpAuditCount(reload(reference)))
                .isEqualTo(1L);
    }

    @Test
    void concurrentDifferentKeysConsumeChallengeOnlyOnce()
            throws Exception {

        UUID reference = verified(input());

        List<Long> before = businessCounts();

        long audits = count("audit_log");

        List<String> outcomes = race(
                () -> outcome(reference, KEY, IP),
                () -> outcome(reference, OTHER_KEY, OTHER_IP)
        );

        assertThat(outcomes)
                .containsExactlyInAnyOrder(
                        "REGISTERED",
                        "CHALLENGE_ALREADY_CONSUMED"
                );

        assertSingleRegistration(before);

        assertThat(count("audit_log"))
                .isEqualTo(audits + 2);

        assertThat(otpAuditCount(reload(reference)))
                .isEqualTo(1L);
    }

    // Concurrent uniqueness checks against real PostgreSQL

    @ParameterizedTest
    @CsvSource({
            "login, LOGIN_ID_ALREADY_IN_USE",
            "email, EMAIL_ALREADY_IN_USE",
            "phone, MOBILE_NUMBER_ALREADY_IN_USE"
    })
    void concurrentIdentityConflictsAreMappedAfterRollback(
            String field,
            String expectedConflict,
            CapturedOutput output
    ) throws Exception {

        RegistrationInput firstInput = input();

        RegistrationInput secondInput =
                replaceIdentity(
                        input(),
                        firstInput,
                        field
                );

        UUID first = verified(firstInput);

        UUID second = verified(secondInput);

        OtpChallenge firstOriginal = reload(first);

        OtpChallenge secondOriginal = reload(second);

        List<Long> before = businessCounts();

        long audits = count("audit_log");

        // Force both transactions to finish their real
        // availability checks before either starts
        // inserting permanent identity records.
        CyclicBarrier bothChecked = new CyclicBarrier(2);

        doAnswer(invocation -> {

            invocation.callRealMethod();

            bothChecked.await(15, TimeUnit.SECONDS);

            return null;

        }).when(identityValidator)
                .requireAvailableIdentifiers(any());

        int outputStart = output.getAll().length();

        List<String> outcomes = race(
                () -> outcome(first, KEY, IP),
                () -> outcome(second, OTHER_KEY, OTHER_IP)
        );

        assertThat(outcomes)
                .containsExactlyInAnyOrder(
                        "REGISTERED",
                        expectedConflict
                );

        assertSingleRegistration(before);

        assertThat(count("audit_log"))
                .isEqualTo(audits + 2);

        UUID loser = outcomes.getFirst().equals("REGISTERED")
                ? second : first;

        OtpChallenge loserOriginal =
                loser.equals(first)
                        ? firstOriginal
                        : secondOriginal;

        assertChallengeUnchanged(
                loserOriginal,
                reload(loser)
        );

        assertVerifiedAndUnbound(loser);

        assertThat(idempotencyCount(loser)).isZero();

        String failureOutput =
                output.getAll().substring(outputStart);

        String expectedConstraint = switch (field) {

            case "login" -> "uk_user_account_login_id";

            case "email" -> "uk_customer_email_lower";

            case "phone" -> "uk_customer_phone_number";

            default -> throw new AssertionError(field);
        };

        assertThat(failureOutput)
                .contains(expectedConstraint);

        assertThat(failureOutput)
                .doesNotContain(
                        firstInput.loginId(),
                        secondInput.loginId(),
                        firstInput.profile().email(),
                        secondInput.profile().email(),
                        firstInput.profile().phoneNumber(),
                        secondInput.profile().phoneNumber(),
                        PASSWORD,
                        KEY,
                        OTHER_KEY,
                        "$argon2id$",
                        "Failing row contains"
                );
    }

    // Sensitive-data protection

    @Test
    void persistenceFailureDoesNotExposeRegistrationSecrets(
            CapturedOutput output
    ) {

        RegistrationInput input = input();

        UUID reference = verified(input);

        OtpChallenge original = reload(reference);

        String hash = RegistrationContext.requireBoundContext(
                original,
                customerIdentityService
        ).passwordHash();

        var before = snapshot();

        rejectWrites(
                "audit_log",
                "action <> 'CUSTOMER_REGISTRATION_COMPLETED'"
        );

        try {

            int outputStart = output.getAll().length();

            assertThatThrownBy(() ->
                    completion.complete(reference, KEY, IP)
            ).isInstanceOf(RuntimeException.class);

            String logs =
                    output.getAll().substring(outputStart);

            assertThat(logs)
                    .contains("chk_test_registration_completion")
                    .doesNotContain("event=\"CUSTOMER_REGISTRATION_COMPLETED\"",
                            "event=\"OTP_CHALLENGE_CONSUMED\"",
                            "event=\"IDEMPOTENCY_COMPLETED\"");

            assertThat(logs)
                    .doesNotContain(
                            PASSWORD,
                            KEY,
                            hash,
                            input.loginId(),
                            input.profile().email(),
                            input.profile().phoneNumber(),
                            input.profile().address().line1(),
                            "passwordHash",
                            "Failing row contains"
                    );

            assertThat(snapshot()).isEqualTo(before);

            assertChallengeUnchanged(
                    original,
                    reload(reference)
            );

        } finally {

            removeWriteRejection("audit_log");
        }
    }

    @Test
    void rateLimitRedisKeysDoNotExposeRegistrationIdentifiers() {

        RegistrationInput input = input();

        UUID reference = verified(input);

        completion.complete(reference, KEY, IP);

        var keys = redis.keys("apexbank:auth:otp:rl:*");

        assertThat(keys).isNotEmpty();

        assertThat(keys).allSatisfy(key -> {

            assertThat(key)
                    .matches(".*:[0-9a-f]{64}");

            assertThat(key)
                    .doesNotContain(
                            reference.toString(),
                            input.loginId(),
                            input.profile().email(),
                            input.profile().phoneNumber(),
                            KEY,
                            IP
                    );
        });
    }

    // Registration fixtures

    private static RegistrationInput input() {

        int number = SEQUENCE.incrementAndGet();

        return new RegistrationInput(
                "completion-" + number,
                PASSWORD,
                new Profile(
                        "Completion Customer",
                        LocalDate.of(2000, 1, 15),
                        "completion-" + number + "@example.com",
                        String.format(
                                Locale.ROOT,
                                "9%09d",
                                number
                        ),
                        new Address(
                                "Completion Test Road",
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
            RegistrationInput existing,
            String field
    ) {

        Profile profile = candidate.profile();

        return new RegistrationInput(
                field.equals("login")
                        ? existing.loginId()
                        : candidate.loginId(),
                candidate.password(),
                new Profile(
                        profile.fullName(),
                        profile.dateOfBirth(),
                        field.equals("email")
                                ? existing.profile().email()
                                : profile.email(),
                        field.equals("phone")
                                ? existing.profile().phoneNumber()
                                : profile.phoneNumber(),
                        profile.address(),
                        profile.nickname()
                )
        );
    }

    private UUID verified(RegistrationInput input) {

        UUID reference = initiation.initiate(
                input,
                IP
        ).challengeId();

        assertThat(
                challenges.verify(reference, CODE, IP).status()
        ).isEqualTo("VERIFIED");

        return reference;
    }

    private OtpChallenge reload(UUID reference) {

        return repository
                .findByChallengeReference(reference)
                .orElseThrow();
    }

    private TransactionTemplate transaction() {

        return new TransactionTemplate(transactionManager);
    }

    private void deleteChallenge(UUID reference) {

        assertThat(jdbc.sql("""
                DELETE FROM otp_challenge
                WHERE challenge_reference = :ref
                """)
                .param("ref", reference)
                .update())
                .isEqualTo(1);
    }

    private static RequestFingerprint completionFingerprint(
            UUID reference
    ) {

        return RequestFingerprint.builder(
                        "REGISTRATION_COMPLETION_V1"
                )
                .uuid("verificationChallengeId", reference)
                .build();
    }

    // Persistence assertions

    private long count(String table) {

        return jdbc.sql("SELECT COUNT(*) FROM " + table)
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

    private void assertSingleRegistration(
            List<Long> previousCounts
    ) {

        assertThat(businessCounts())
                .isEqualTo(
                        previousCounts.stream()
                                .map(value -> value + 1)
                                .toList()
                );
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

    private long otpAuditCount(OtpChallenge challenge) {

        return jdbc.sql("""
                SELECT COUNT(*)
                FROM audit_log
                WHERE action = 'OTP_CHALLENGE_CONSUMED'
                  AND entity_type = 'OTP_CHALLENGE'
                  AND entity_id = :id
                """)
                .param("id", challenge.getId().toString())
                .query(Long.class)
                .single();
    }

    private void assertVerifiedAndUnbound(UUID reference) {

        OtpChallenge challenge = reload(reference);

        assertThat(challenge.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(challenge.getContextPayload())
                .isNotNull();

        assertThat(challenge.getIdempotencyKey()).isNull();

        assertThat(challenge.getConsumedAt()).isNull();
    }

    private static void assertChallengeUnchanged(
            OtpChallenge before,
            OtpChallenge after
    ) {

        assertThat(after.getId())
                .isEqualTo(before.getId());

        assertThat(after.getStatus())
                .isEqualTo(before.getStatus());

        assertThat(after.getContextPayload())
                .isEqualTo(before.getContextPayload());

        assertThat(after.getIdempotencyKey())
                .isEqualTo(before.getIdempotencyKey());

        assertThat(after.getRequestFingerprint())
                .isEqualTo(before.getRequestFingerprint());

        assertThat(after.getCodeHash())
                .isEqualTo(before.getCodeHash());

        assertThat(after.getTargetEmail())
                .isEqualTo(before.getTargetEmail());

        assertThat(after.getVerifiedAt())
                .isEqualTo(before.getVerifiedAt());

        assertThat(after.getConsumedAt())
                .isEqualTo(before.getConsumedAt());

        assertThat(after.getExpiresAt())
                .isEqualTo(before.getExpiresAt());

        assertThat(after.getUpdatedAt())
                .isEqualTo(before.getUpdatedAt());

        assertThat(after.getAttemptCount())
                .isEqualTo(before.getAttemptCount());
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

                            assertThat(exception.getDetails())
                                    .isNull();
                        }
                );
    }

    // Database failure injection

    private void rejectWrites(
            String table,
            String predicate
    ) {

        jdbc.sql("""
                ALTER TABLE %s
                ADD CONSTRAINT chk_test_registration_completion
                CHECK (%s)
                NOT VALID
                """.formatted(table, predicate))
                .update();
    }

    private void removeWriteRejection(String table) {

        jdbc.sql("""
                ALTER TABLE %s
                DROP CONSTRAINT chk_test_registration_completion
                """.formatted(table))
                .update();
    }

    // Concurrency helpers

    private String outcome(
            UUID reference,
            String key,
            String ip
    ) {

        try {

            return completion.complete(
                    reference,
                    key,
                    ip
            ).status();

        } catch (ApexBankException exception) {

            return exception.getErrorCode();
        }
    }

    private static List<String> race(
            Callable<String> first,
            Callable<String> second
    ) throws Exception {

        CountDownLatch ready = new CountDownLatch(2);

        CountDownLatch start = new CountDownLatch(1);

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        try {

            Future<String> firstResult =
                    executor.submit(() -> {

                        ready.countDown();

                        if (!start.await(10, TimeUnit.SECONDS)) {

                            throw new AssertionError(
                                    "Concurrent start timeout"
                            );
                        }

                        return first.call();
                    });

            Future<String> secondResult =
                    executor.submit(() -> {

                        ready.countDown();

                        if (!start.await(10, TimeUnit.SECONDS)) {

                            throw new AssertionError(
                                    "Concurrent start timeout"
                            );
                        }

                        return second.call();
                    });

            assertThat(
                    ready.await(10, TimeUnit.SECONDS)
            ).isTrue();

            start.countDown();

            return List.of(
                    firstResult.get(30, TimeUnit.SECONDS),
                    secondResult.get(30, TimeUnit.SECONDS)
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

    private record Snapshot(
            List<Long> businessCounts,
            long challengeCount,
            long auditCount
    ) {
    }

    // Isolated test infrastructure

    @TestConfiguration(proxyBeanMethods = false)
    static class Infrastructure {

        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> redisContainer() {

            return new GenericContainer<>(
                    DockerImageName.parse(
                            "redis:7.4-alpine"
                    )
            ).withExposedPorts(6379);
        }

        @Bean
        @Primary
        TestClock registrationCompletionClock() {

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
