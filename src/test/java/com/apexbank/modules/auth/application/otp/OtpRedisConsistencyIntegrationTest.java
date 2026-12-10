package com.apexbank.modules.auth.application.otp;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.redis.RedisStringStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "spring.datasource.hikari.maximum-pool-size=4",
        "spring.datasource.hikari.minimum-idle=4"
})
@ActiveProfiles("test")
@Import({
        TestcontainersConfiguration.class,
        OtpRedisConsistencyIntegrationTest.RedisTestConfig.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OtpRedisConsistencyIntegrationTest {

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver loginEmailResolver;

    @org.junit.jupiter.api.BeforeEach
    void configureLoginDestinationFixture() {
        org.mockito.Mockito.when(loginEmailResolver.resolve(org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.Optional.of(EMAIL));
    }


    @org.junit.jupiter.api.BeforeEach
    void configureRecoveryBinding() {
        org.mockito.Mockito.doAnswer(invocation ->
                OtpIssuanceTestSupport.digest(
                        invocation.getArgument(0, String.class))
        ).when(verificationRateLimiter)
                .recoveryIdentityDigest(
                        org.mockito.ArgumentMatchers.anyString());
    }


    private static final OtpRequestContext REQUEST_CONTEXT =
            new OtpRequestContext("192.0.2.10");

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private OtpPolicyResolver verificationPolicyResolver;

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter
            verificationRateLimiter;

    @org.junit.jupiter.api.BeforeEach
    void configureVerificationDependencies() {
        org.mockito.Mockito.doReturn(POLICY)
                .when(verificationPolicyResolver).resolve();

        org.mockito.Mockito.doNothing()
                .when(verificationRateLimiter)
                .enforce(org.mockito.ArgumentMatchers.anyList());
    }


    private static final Instant NOW =
            Instant.parse("2026-12-01T10:00:00Z");

    private static final String EMAIL =
            "customer@example.com";

    private static final String CODE = "004729";

    private static final String REPLACEMENT = "835162";

    private static final String WRONG_CODE = "123456";

    private static final String PREFIX =
            "apexbank:otp:active:";

    private static final OtpPolicy POLICY =
            new OtpPolicy(
                    6,
                    Duration.ofMinutes(5),
                    3,
                    Duration.ofMinutes(2),
                    Duration.ofSeconds(60)
            );

    @Autowired
    private OtpChallengeIssuer issuer;

    @Autowired
    private RecoveryOtpIssuer recoveryIssuer;

    @Autowired
    private OtpChallengeVerifier verifier;

    @Autowired
    private OtpChallengeRepository repository;

    @Autowired
    private UserAccountRepository userAccountRepository;

    @Autowired
    private OtpChallengeConsumer consumer;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    @Qualifier("redisContainer")
    private GenericContainer<?> redisContainer;

    @Autowired
    private JdbcClient jdbcClient;

    @MockitoSpyBean
    private RedisStringStore redisStringStore;

    @Autowired
    private HmacOtpCodeHasher hasher;

    @MockitoSpyBean
    private SecureRandomOtpGenerator generator;

    @MockitoBean
    private EmailSender emailSender;

    // Malformed cache values are advisory, never authoritative.

    @ParameterizedTest
    @ValueSource(strings = {"malformed", "invalid-timestamp", "extra-field"})
    void malformedCacheFallsBackToPostgresql(String format) {
        UserAccount owner = createOwner();
        OtpChallenge challenge = seed(owner, OtpPurpose.LOGIN);
        UUID reference = challenge.getChallengeReference();
        String value = switch (format) {
            case "invalid-timestamp" -> "not-an-instant|" + challenge.getCodeHash();
            case "extra-field" -> cacheValue(challenge) + "|extra";
            default -> "not-a-cache-entry";
        };

        redisStringStore.set(key(reference), value, Duration.ofMinutes(1));
        clearInvocations(redisStringStore);

        assertThat(verifyLogin(owner, challenge, CODE))
                .isEqualTo(OtpVerificationOutcome.VERIFIED);
        verify(redisStringStore).get(key(reference));
        assertThat(reload(reference).getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(redisStringStore.get(key(reference))).isEmpty();
    }

    @Test
    void cacheMatchCannotBypassOwnerOrPurposeChecks() {
        UserAccount owner = createOwner();
        UserAccount otherOwner = createOwner();
        OtpChallenge challenge = seed(owner, OtpPurpose.LOGIN);
        UUID reference = challenge.getChallengeReference();
        cacheFixture(challenge);

        assertThat(verifyLogin(otherOwner, challenge, CODE))
                .isEqualTo(OtpVerificationOutcome.INVALID_CHALLENGE);
        assertThat(verifier.verifyPublicRecovery(
                reference, OtpPurpose.FORGOT_PASSWORD, CODE, REQUEST_CONTEXT
        )).isEqualTo(OtpVerificationOutcome.INVALID_CHALLENGE);

        OtpChallenge stored = reload(reference);
        assertThat(stored.getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(stored.getAttemptCount()).isZero();
        assertThat(redisStringStore.get(key(reference)))
                .contains(cacheValue(challenge));
        assertThat(verifyLogin(owner, challenge, CODE))
                .isEqualTo(OtpVerificationOutcome.VERIFIED);
    }

    @Test
    void syntheticChallengeCannotVerifyEvenWithMatchingCachedAndDurableHmac() {
        UUID reference = UUID.randomUUID();
        OtpPurpose purpose = OtpPurpose.FORGOT_PASSWORD;
        OtpChallenge challenge = repository.saveAndFlush(OtpChallenge.create(
                reference, null, purpose, null,
                java.util.Map.of("recoveryIdentityDigest", "a".repeat(64),
                        "recoveryRateLimitDigest", "b".repeat(64)),
                hasher.hash(reference, purpose, CODE), null, null,
                NOW.plusSeconds(180), NOW.minusSeconds(120)
        ));
        cacheFixture(challenge);

        assertThat(verifier.verifyPublicRecovery(reference, purpose, CODE, REQUEST_CONTEXT))
                .isEqualTo(OtpVerificationOutcome.INVALID_OTP);
        OtpChallenge stored = reload(reference);
        assertThat(stored.isSynthetic()).isTrue();
        assertThat(stored.getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(stored.getAttemptCount()).isEqualTo(1);
        assertThat(stored.getVerifiedAt()).isNull();
    }

    // A durable verification rollback must not invalidate the cache.

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void verificationAuditFailureRollsBackTransitionAndRetainsCache(boolean correctCode) {
        UserAccount owner = createOwner();
        OtpChallenge challenge = seed(owner, OtpPurpose.LOGIN);
        if (!correctCode) {
            for (int i = 0; i < POLICY.maxAttempts() - 1; i++) {
                challenge.recordFailedAttempt(NOW.minusSeconds(10));
            }
            repository.saveAndFlush(challenge);
        }
        UUID reference = challenge.getChallengeReference();
        cacheFixture(challenge);
        clearInvocations(redisStringStore);
        String action = correctCode ? "OTP_CHALLENGE_VERIFIED" : "OTP_VERIFICATION_FAILED";

        rejectAuditInserts();
        try {
            assertThatThrownBy(() -> verifyLogin(owner, challenge, correctCode ? CODE : WRONG_CODE))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasStackTraceContaining("chk_test_otp_consistency_audit");
            OtpChallenge stored = reload(reference);
            assertUnchanged(challenge, stored);
            assertAuditCount(stored, action, 0L);
            verify(redisStringStore).get(key(reference));
            verify(redisStringStore, times(0)).delete(anyString());
            assertThat(redisStringStore.get(key(reference))).contains(cacheValue(challenge));
        } finally {
            restoreAuditInserts();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void issuanceAuditFailurePublishesNeitherCacheNorEmail(boolean rotation) {
        UserAccount owner = createOwner();
        OtpChallenge original = rotation ? seed(owner, OtpPurpose.LOGIN) : null;
        if (rotation) {
            cacheFixture(original);
        }
        doReturn(REPLACEMENT).when(generator).generate(POLICY.length());
        clearInvocations(redisStringStore, emailSender);

        rejectAuditInserts();
        try {
            assertThatThrownBy(() -> {
                if (rotation) {
                    issuer.resendLogin(owner.getId(), original.getChallengeReference(), REQUEST_CONTEXT);
                } else {
                    issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT);
                }
            }).isInstanceOf(DataIntegrityViolationException.class)
                    .hasStackTraceContaining("chk_test_otp_consistency_audit");

            verifyNoInteractions(redisStringStore, emailSender);
            if (rotation) {
                OtpChallenge stored = reload(original.getChallengeReference());
                assertUnchanged(original, stored);
                assertAuditCount(stored, "OTP_CHALLENGE_RESENT", 0L);
                assertThat(redisStringStore.get(key(original.getChallengeReference())))
                        .contains(cacheValue(original));
            } else {
                assertThat(jdbcClient.sql("""
                        SELECT COUNT(*) FROM otp_challenge WHERE user_account_id = :ownerId
                        """).param("ownerId", owner.getId()).query(Long.class).single()).isZero();
            }
        } finally {
            restoreAuditInserts();
        }
    }

    @Test
    void smtpFailureRetainsPublishedVerifierAndRespectsCooldown() {
        UserAccount owner = createOwner();
        doReturn(CODE).when(generator).generate(POLICY.length());
        doThrow(new EmailDeliveryException()).when(emailSender)
                .send(anyString(), anyString(), anyString());
        assertThatThrownBy(() -> issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT))
                .isExactlyInstanceOf(EmailDeliveryException.class)
                .hasMessage("Email submission failed.");
        UUID reference = jdbcClient.sql("""
                SELECT challenge_reference FROM otp_challenge WHERE user_account_id = :ownerId
                """).param("ownerId", owner.getId()).query(UUID.class).single();
        OtpChallenge challenge = reload(reference);
        assertThat(challenge.getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertAuditCount(challenge, "OTP_CHALLENGE_ISSUED", 1L);
        assertThat(redisStringStore.get(key(reference))).contains(cacheValue(challenge));
        clearInvocations(redisStringStore, generator, emailSender);
        assertThat(issuer.resendLogin(owner.getId(), reference, REQUEST_CONTEXT).delivery()).isNull();
        verifyNoInteractions(redisStringStore, generator, emailSender);
        assertThat(verifyLogin(owner, challenge, CODE)).isEqualTo(OtpVerificationOutcome.VERIFIED);
    }

    @Test
    void syntheticCooldownReuseDoesNotRepublishVerifier() {
        OtpPurpose purpose = OtpPurpose.FORGOT_USER_ID;
        var issued = recoveryIssuer.issueSyntheticRecovery(purpose, OtpIssuanceTestSupport.identifier(null, purpose), REQUEST_CONTEXT);
        UUID reference = issued.challengeReference();
        OtpChallenge challenge = reload(reference);
        clearInvocations(redisStringStore, generator, emailSender);
        var reused = recoveryIssuer.resendSyntheticRecovery(reference, purpose, REQUEST_CONTEXT);
        assertThat(reused.challengeReference()).isEqualTo(reference);
        assertThat(reused.expiresAt()).isEqualTo(issued.expiresAt());
        assertThat(reused.delivery()).isNull();
        verifyNoInteractions(redisStringStore, generator, emailSender);
        assertUnchanged(challenge, reload(reference));
        assertThat(redisStringStore.get(key(reference))).contains(cacheValue(challenge));
        assertAuditCount(challenge, "OTP_CHALLENGE_RESENT", 0L);
    }

    // Concurrent resend: only one committed rotation and one publication.

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentResendsRotateOnlyOnce(boolean synthetic) throws Exception {
        UserAccount owner = synthetic ? null : createOwner();
        OtpPurpose purpose = synthetic ? OtpPurpose.FORGOT_PASSWORD : OtpPurpose.LOGIN;
        OtpChallenge original = seed(owner, purpose);
        UUID reference = original.getChallengeReference();
        cacheFixture(original);
        doReturn(REPLACEMENT).when(generator).generate(POLICY.length());
        clearInvocations(redisStringStore, generator, emailSender);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<OtpChallengeIssuer.IssuedChallenge> operation = () -> {
                ready.countDown();
                await(start);
                return synthetic
                        ? recoveryIssuer.resendSyntheticRecovery(reference, purpose, REQUEST_CONTEXT)
                        : issuer.resendLogin(owner.getId(), reference, REQUEST_CONTEXT);
            };
            Future<OtpChallengeIssuer.IssuedChallenge> first = executor.submit(operation);
            Future<OtpChallengeIssuer.IssuedChallenge> second = executor.submit(operation);
            await(ready);
            start.countDown();
            var a = first.get(15, TimeUnit.SECONDS);
            var b = second.get(15, TimeUnit.SECONDS);
            assertThat(a.challengeReference()).isEqualTo(reference);
            assertThat(b.challengeReference()).isEqualTo(reference);
            assertThat(a.expiresAt()).isEqualTo(original.getExpiresAt());
            assertThat(b.expiresAt()).isEqualTo(original.getExpiresAt());
            OtpChallenge stored = reload(reference);
            assertThat(stored.getLastCodeIssuedAt()).isEqualTo(NOW);
            assertThat(stored.getCodeHash()).isNotEqualTo(original.getCodeHash());
            assertThat(stored.getAttemptCount()).isEqualTo(original.getAttemptCount());
            assertAuditCount(stored, "OTP_CHALLENGE_RESENT", 1L);
            verify(redisStringStore, times(1)).set(eq(key(reference)), eq(cacheValue(stored)), any(Duration.class));
            assertThat(redisStringStore.get(key(reference))).contains(cacheValue(stored));
            if (synthetic) {
                assertThat(a.delivery()).isNull();
                assertThat(b.delivery()).isNull();
                verifyNoInteractions(generator, emailSender);
            } else {
                assertThat((a.delivery() != null) ^ (b.delivery() != null)).isTrue();
                verify(generator).generate(POLICY.length());
                verify(emailSender).send(eq(EMAIL), anyString(), anyString());
            }
        } finally {
            start.countDown();
            stop(executor);
        }
    }

    // Force a cache read to finish before a committed rotation, then
    // let the verifier acquire the authoritative database lock.

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cacheReadRacingWithRotationUsesLockedCurrentVerifier(boolean submitCurrentCode) throws Exception {
        UserAccount owner = createOwner();
        OtpChallenge original = seed(owner, OtpPurpose.LOGIN);
        UUID reference = original.getChallengeReference();
        String cacheKey = key(reference);
        cacheFixture(original);
        doReturn(REPLACEMENT).when(generator).generate(POLICY.length());

        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertOutsideTransaction();
            Object oldValue = invocation.callRealMethod();
            read.countDown();
            await(resume);
            return oldValue;
        }).when(redisStringStore).get(cacheKey);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<OtpVerificationOutcome> result = executor.submit(() -> verifyLogin(
                    owner, original, submitCurrentCode ? REPLACEMENT : CODE
            ));
            await(read);
            issuer.resendLogin(owner.getId(), reference, REQUEST_CONTEXT);
            resume.countDown();
            assertThat(result.get(15, TimeUnit.SECONDS)).isEqualTo(submitCurrentCode
                    ? OtpVerificationOutcome.VERIFIED : OtpVerificationOutcome.INVALID_OTP);
            OtpChallenge stored = reload(reference);
            assertThat(stored.getStatus()).isEqualTo(submitCurrentCode
                    ? OtpChallengeStatus.VERIFIED : OtpChallengeStatus.PENDING);
            assertThat(stored.getAttemptCount()).isEqualTo(submitCurrentCode ? 0 : 1);
        } finally {
            resume.countDown();
            stop(executor);
        }
    }

    // Post-commit publication can be delayed past successful verification.
    // Such a stale entry must not permit replay.

    @Test
    void delayedPublicationCannotResurrectVerifiedChallenge() throws Exception {
        UserAccount owner = createOwner();
        doReturn(CODE).when(generator).generate(POLICY.length());
        CountDownLatch publishing = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertOutsideTransaction();
            publishing.countDown();
            await(resume);
            return invocation.callRealMethod();
        }).when(redisStringStore).set(anyString(), anyString(), any(Duration.class));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<OtpChallengeIssuer.IssuedChallenge> issued = executor.submit(() ->
                    issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT));
            await(publishing);
            UUID reference = jdbcClient.sql("""
                    SELECT challenge_reference FROM otp_challenge WHERE user_account_id = :ownerId
                    """).param("ownerId", owner.getId()).query(UUID.class).single();
            OtpChallenge challenge = reload(reference);
            assertThat(verifyLogin(owner, challenge, CODE)).isEqualTo(OtpVerificationOutcome.VERIFIED);
            resume.countDown();
            assertThatThrownBy(() -> issued.get(15, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class)
                    .hasCauseInstanceOf(com.apexbank.shared.exception.ApexBankException.class);
            verifyNoInteractions(emailSender);
            assertThat(verifyLogin(owner, challenge, CODE)).isEqualTo(OtpVerificationOutcome.INVALID_CHALLENGE);
            assertThat(reload(reference).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
            assertThat(redisStringStore.get(key(reference))).isEmpty();
            assertAuditCount(challenge, "OTP_CHALLENGE_VERIFIED", 1L);
        } finally {
            resume.countDown();
            stop(executor);
        }
    }

    // Test real Redis client timeouts, not just Mockito exceptions.

    @Test
    void cacheTimeoutPreservesDurableVerificationWhenLimiterPermits() throws Exception {
        UserAccount owner = createOwner();
        OtpChallenge challenge = seed(owner, OtpPurpose.LOGIN);
        cacheFixture(challenge);
        String cacheKey = key(challenge.getChallengeReference());
        UserAccount validOwner = createOwner();
        OtpChallenge validChallenge = seed(validOwner, OtpPurpose.LOGIN);
        cacheFixture(validChallenge);
        try {
            var pause = redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "60000", "ALL");
            assertThat(pause.getExitCode()).isZero();
            assertThat(pause.getStdout().trim()).isEqualTo("OK");
            assertThatThrownBy(() -> redisStringStore.get(cacheKey))
                    .isInstanceOf(QueryTimeoutException.class);
            for (int i = 0; i < POLICY.maxAttempts(); i++) {
                assertThat(verifyLogin(owner, challenge, WRONG_CODE))
                        .isEqualTo(OtpVerificationOutcome.INVALID_OTP);
            }
            assertThat(verifyLogin(owner, challenge, CODE))
                    .isEqualTo(OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED);
            assertThat(reload(challenge.getChallengeReference()).getAttemptCount())
                    .isEqualTo(POLICY.maxAttempts());
            assertThat(verifyLogin(validOwner, validChallenge, CODE))
                    .isEqualTo(OtpVerificationOutcome.VERIFIED);
            assertThat(reload(validChallenge.getChallengeReference()).getStatus())
                    .isEqualTo(OtpChallengeStatus.VERIFIED);
        } finally {
            var unpause = redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE");
            assertThat(unpause.getExitCode()).isZero();
        }
    }

    @Test
    void staleCacheCannotAuthorizeAfterConsumptionAndRollbackRemainsCallerOwned() {
        UserAccount owner = createOwner();
        OtpChallenge challenge = seed(owner, OtpPurpose.LOGIN);
        UUID reference = challenge.getChallengeReference();
        cacheFixture(challenge);
        assertThat(verifyLogin(owner, challenge, CODE)).isEqualTo(OtpVerificationOutcome.VERIFIED);
        assertThat(redisStringStore.get(key(reference))).isEmpty();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.executeWithoutResult(status -> {
            consumer.consumeLogin(owner.getId(), reference);
            status.setRollbackOnly();
        });
        assertThat(reload(reference).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertAuditCount(challenge, "OTP_CHALLENGE_CONSUMED", 0L);
        // Reintroduce an old verifier as a deliberate stale-cache fixture.
        cacheFixture(challenge);
        transaction.executeWithoutResult(status -> consumer.consumeLogin(owner.getId(), reference));
        assertThat(reload(reference).getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
        assertAuditCount(challenge, "OTP_CHALLENGE_CONSUMED", 1L);
        assertThat(verifyLogin(owner, challenge, CODE)).isEqualTo(OtpVerificationOutcome.INVALID_CHALLENGE);
        assertThat(redisStringStore.get(key(reference))).isEmpty();
    }

    @Test
    void cachedMatchCannotBypassDurableExpiry() {
        UserAccount owner = createOwner();
        UUID reference = UUID.randomUUID();
        OtpChallenge challenge = repository.saveAndFlush(OtpChallenge.create(
                reference, owner, OtpPurpose.LOGIN, EMAIL, LoginChallengeState.context(owner),
                hasher.hash(reference, OtpPurpose.LOGIN, CODE), null, null,
                NOW, NOW.minusSeconds(120)
        ));
        redisStringStore.set(key(reference), cacheValue(challenge), Duration.ofMinutes(1));
        assertThat(verifyLogin(owner, challenge, CODE)).isEqualTo(OtpVerificationOutcome.CHALLENGE_EXPIRED);
        assertThat(reload(reference).getAttemptCount()).isZero();
        assertThat(redisStringStore.get(key(reference))).isEmpty();
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(15, TimeUnit.SECONDS)).as("Coordination latch timed out").isTrue();
    }

    private static void stop(ExecutorService executor) throws InterruptedException {
        executor.shutdownNow();
        assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
    }

    private void rejectAuditInserts() {
        jdbcClient.sql("""
                ALTER TABLE audit_log
                ADD CONSTRAINT chk_test_otp_consistency_audit
                CHECK (entity_type <> 'OTP_CHALLENGE') NOT VALID
                """).update();
    }

    private void restoreAuditInserts() {
        jdbcClient.sql("""
                ALTER TABLE audit_log DROP CONSTRAINT chk_test_otp_consistency_audit
                """).update();
    }

    private void assertUnchanged(OtpChallenge before, OtpChallenge after) {
        assertThat(after.getCodeHash()).isEqualTo(before.getCodeHash());
        assertThat(after.getLastCodeIssuedAt()).isEqualTo(before.getLastCodeIssuedAt());
        assertThat(after.getUpdatedAt()).isEqualTo(before.getUpdatedAt());
        assertThat(after.getExpiresAt()).isEqualTo(before.getExpiresAt());
        assertThat(after.getAttemptCount()).isEqualTo(before.getAttemptCount());
        assertThat(after.getStatus()).isEqualTo(before.getStatus());
        assertThat(after.getVerifiedAt()).isEqualTo(before.getVerifiedAt());
        assertThat(after.getConsumedAt()).isEqualTo(before.getConsumedAt());
    }

    private void assertAuditCount(OtpChallenge challenge, String action, long expected) {
        assertThat(jdbcClient.sql("""
                SELECT COUNT(*) FROM audit_log WHERE entity_id = :id
                  AND entity_type = 'OTP_CHALLENGE' AND action = :action
                """).param("id", challenge.getId().toString())
                .param("action", action).query(Long.class).single()).isEqualTo(expected);
    }

    @Test
    void mandatoryVerificationLimiterRejectsExcessiveRequests() {

        org.mockito.Mockito.doCallRealMethod()
                .when(verificationRateLimiter)
                .enforce(org.mockito.ArgumentMatchers.anyList());

        UserAccount owner = createOwner();

        OtpChallenge challenge =
                seed(owner, OtpPurpose.LOGIN);

        UUID reference = challenge.getChallengeReference();

        for (int i = 0; i < 10; i++) {

            OtpVerificationOutcome expected =
                    i < POLICY.maxAttempts()
                            ? OtpVerificationOutcome.INVALID_OTP
                            : OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED;

            assertThat(verifyLogin(
                    owner, challenge, WRONG_CODE
            )).isEqualTo(expected);
        }

        clearInvocations(redisStringStore);

        assertThatThrownBy(() ->
                verifyLogin(owner, challenge, CODE))
                .isInstanceOfSatisfying(
                        com.apexbank.shared.exception.ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo("RATE_LIMIT_EXCEEDED");

                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            org.springframework.http.HttpStatus.TOO_MANY_REQUESTS
                                    );
                        }
                );

        verifyNoInteractions(redisStringStore);

        assertThat(reload(reference).getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(reload(reference).getAttemptCount())
                .isEqualTo(POLICY.maxAttempts());

        assertAuditCount(
                challenge,
                "OTP_VERIFICATION_FAILED",
                (long) POLICY.maxAttempts()
        );
    }

    @Test
    void mandatoryLimiterTimeoutPreventsVerification()
            throws Exception {

        org.mockito.Mockito.doCallRealMethod()
                .when(verificationRateLimiter)
                .enforce(org.mockito.ArgumentMatchers.anyList());

        UserAccount owner = createOwner();

        OtpChallenge challenge =
                seed(owner, OtpPurpose.LOGIN);

        UUID reference = challenge.getChallengeReference();

        cacheFixture(challenge);

        clearInvocations(redisStringStore);

        try {
            var pause = redisContainer.execInContainer(
                    "redis-cli",
                    "CLIENT", "PAUSE", "15000", "ALL"
            );

            assertThat(pause.getExitCode()).isZero();
            assertThat(pause.getStdout().trim())
                    .isEqualTo("OK");

            assertThatThrownBy(() ->
                    verifyLogin(owner, challenge, CODE))
                    .isInstanceOfSatisfying(
                            com.apexbank.shared.exception.ApexBankException.class,
                            exception -> {
                                assertThat(exception.getErrorCode())
                                        .isEqualTo(
                                                "OTP_RATE_LIMIT_UNAVAILABLE"
                                        );

                                assertThat(exception.getStatus())
                                        .isEqualTo(
                                                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE
                                        );
                            }
                    );

            verifyNoInteractions(redisStringStore);

            OtpChallenge stored = reload(reference);

            assertThat(stored.getStatus())
                    .isEqualTo(OtpChallengeStatus.PENDING);

            assertThat(stored.getAttemptCount())
                    .isZero();

            assertThat(stored.getVerifiedAt())
                    .isNull();

            assertAuditCount(
                    challenge,
                    "OTP_CHALLENGE_VERIFIED",
                    0L
            );

        } finally {
            var unpause = redisContainer.execInContainer(
                    "redis-cli", "CLIENT", "UNPAUSE"
            );

            assertThat(unpause.getExitCode()).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void realAndSyntheticRecoveryHaveEquivalentRateLimits(
            boolean synthetic
    ) {
        org.mockito.Mockito.doCallRealMethod()
                .when(verificationRateLimiter)
                .recoveryIdentityDigest(org.mockito.ArgumentMatchers.anyString());


        org.mockito.Mockito.doCallRealMethod()
                .when(verificationRateLimiter)
                .enforce(org.mockito.ArgumentMatchers.anyList());

        UserAccount owner =
                synthetic ? null : createOwner();

        String submitted =
                OtpIssuanceTestSupport.identifier(
                        owner == null ? null : owner.getId(),
                        OtpPurpose.FORGOT_PASSWORD
                );

        OtpRequestContext context = new OtpRequestContext(
                synthetic ? "192.0.2.44" : "192.0.2.45"
        );

        java.util.function.Supplier<
                OtpChallengeIssuer.IssuedChallenge> issue =
                () -> synthetic
                        ? recoveryIssuer.issueSyntheticRecovery(
                        OtpPurpose.FORGOT_PASSWORD,
                        submitted,
                        context)
                        : recoveryIssuer.issueRecovery(
                        owner.getId(),
                        OtpPurpose.FORGOT_PASSWORD,
                        EMAIL,
                        submitted,
                        context);

        var initial = issue.get();

        OtpChallenge original =
                reload(initial.challengeReference());

        for (int i = 0; i < 4; i++) {

            var reused = issue.get();

            assertThat(reused.challengeReference())
                    .isEqualTo(initial.challengeReference());

            assertThat(reused.expiresAt())
                    .isEqualTo(initial.expiresAt());

            assertThat(reused.delivery()).isNull();
        }

        clearInvocations(
                generator,
                redisStringStore,
                emailSender
        );

        assertThatThrownBy(issue::get)
                .isInstanceOfSatisfying(
                        com.apexbank.shared.exception.ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo("RATE_LIMIT_EXCEEDED");

                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            org.springframework.http.HttpStatus.TOO_MANY_REQUESTS
                                    );
                        }
                );

        verifyNoInteractions(
                generator,
                redisStringStore,
                emailSender
        );

        OtpChallenge stored =
                reload(initial.challengeReference());

        assertUnchanged(original, stored);

        assertAuditCount(
                stored, "OTP_CHALLENGE_ISSUED", 1L);

        assertAuditCount(
                stored, "OTP_CHALLENGE_RESENT", 0L);
    }

    @Test
    void mandatoryResendLimiterRejectsFourthRequest() {

        org.mockito.Mockito.doCallRealMethod()
                .when(verificationRateLimiter)
                .enforce(org.mockito.ArgumentMatchers.anyList());

        UserAccount owner = createOwner();

        OtpRequestContext context =
                new OtpRequestContext("192.0.2.46");

        var initial = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                context);

        UUID reference = initial.challengeReference();

        OtpChallenge original = reload(reference);

        for (int i = 0; i < 3; i++) {

            var reused = issuer.resendLogin(
                    owner.getId(), reference, context);

            assertThat(reused.challengeReference())
                    .isEqualTo(reference);

            assertThat(reused.delivery()).isNull();
        }

        clearInvocations(
                generator,
                redisStringStore,
                emailSender
        );

        assertThatThrownBy(() ->
                issuer.resendLogin(
                        owner.getId(), reference, context))
                .isInstanceOfSatisfying(
                        com.apexbank.shared.exception.ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo("RATE_LIMIT_EXCEEDED");

                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            org.springframework.http.HttpStatus.TOO_MANY_REQUESTS
                                    );
                        }
                );

        verifyNoInteractions(
                generator,
                redisStringStore,
                emailSender
        );

        assertUnchanged(original, reload(reference));

        assertAuditCount(
                original, "OTP_CHALLENGE_RESENT", 0L);
    }

    @Test
    void mandatoryLimiterTimeoutPreventsIssuance()
            throws Exception {

        org.mockito.Mockito.doCallRealMethod()
                .when(verificationRateLimiter)
                .enforce(org.mockito.ArgumentMatchers.anyList());

        UserAccount owner = createOwner();

        OtpRequestContext context =
                new OtpRequestContext("192.0.2.47");

        clearInvocations(
                generator,
                redisStringStore,
                emailSender
        );

        try {
            var pause = redisContainer.execInContainer(
                    "redis-cli", "CLIENT",
                    "PAUSE", "15000", "ALL"
            );

            assertThat(pause.getExitCode()).isZero();
            assertThat(pause.getStdout().trim()).isEqualTo("OK");

            assertThatThrownBy(() ->
                    issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                context))
                    .isInstanceOfSatisfying(
                            com.apexbank.shared.exception.ApexBankException.class,
                            exception -> {
                                assertThat(exception.getErrorCode())
                                        .isEqualTo(
                                                "OTP_RATE_LIMIT_UNAVAILABLE");

                                assertThat(exception.getStatus())
                                        .isEqualTo(
                                                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE
                                        );
                            }
                    );

            long count = jdbcClient.sql("""
                    SELECT COUNT(*)
                    FROM otp_challenge
                    WHERE user_account_id = :ownerId
                    """)
                    .param("ownerId", owner.getId())
                    .query(Long.class)
                    .single();

            assertThat(count).isZero();

            verifyNoInteractions(
                    generator,
                    redisStringStore,
                    emailSender
            );

        } finally {

            var unpause = redisContainer.execInContainer(
                    "redis-cli", "CLIENT", "UNPAUSE"
            );

            assertThat(unpause.getExitCode()).isZero();
        }
    }

    // Test helpers

    private UserAccount createOwner() {
        return userAccountRepository.saveAndFlush(
                UserAccount.create(
                        "otp-d-" + UUID.randomUUID(),
                        "test-password-hash",
                        UserRole.CUSTOMER,
                        NOW.minusSeconds(3600)
                )
        );
    }

    private OtpChallenge seed(
            UserAccount owner,
            OtpPurpose purpose
    ) {
        UUID reference = UUID.randomUUID();

        Instant createdAt = NOW.minusSeconds(120);

        String hash = owner == null
                ? hasher.generateSyntheticVerifier()
                : hasher.hash(reference, purpose, CODE);

        return repository.saveAndFlush(
                OtpChallenge.create(
                        reference,
                        owner,
                        purpose,
                        owner == null ? null : EMAIL,
                        (purpose == OtpPurpose.FORGOT_USER_ID
                                || purpose == OtpPurpose.FORGOT_PASSWORD)
                                ? java.util.Map.of(
                                        "recoveryIdentityDigest",
                                        "a".repeat(64),
                                        "recoveryRateLimitDigest", "b".repeat(64))
                                : purpose == OtpPurpose.LOGIN ? LoginChallengeState.context(owner) : null,
                        hash,
                        null,
                        null,
                        createdAt.plus(
                                POLICY.validityDuration()
                        ),
                        createdAt
                )
        );
    }

    private OtpChallenge reload(UUID reference) {
        return repository.findByChallengeReference(reference)
                .orElseThrow();
    }

    private OtpVerificationOutcome verifyLogin(
            UserAccount owner,
            OtpChallenge challenge,
            String code
    ) {
        return verifier.verifyOwned(
                owner.getId(),
                challenge.getChallengeReference(),
                OtpPurpose.LOGIN,
                code,
                REQUEST_CONTEXT
        );
    }

    private static String key(UUID reference) {
        return PREFIX + reference;
    }

    private static String cacheValue(
            OtpChallenge challenge
    ) {
        return challenge.getLastCodeIssuedAt()
                + "|" + challenge.getCodeHash();
    }

    private void cacheFixture(OtpChallenge challenge) {
        redisStringStore.set(
                key(challenge.getChallengeReference()),
                cacheValue(challenge),
                Duration.between(
                        NOW,
                        challenge.getExpiresAt()
                )
        );
    }

    private void assertOutsideTransaction() {
        assertThat(TransactionSynchronizationManager
                .isActualTransactionActive())
                .isFalse();

        assertThat(TransactionSynchronizationManager
                .isSynchronizationActive())
                .isFalse();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RedisTestConfig {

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
        Clock otpTestClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}
