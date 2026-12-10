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
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.redis.RedisStringStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import({
        TestcontainersConfiguration.class,
        OtpChallengeVerifierIntegrationTest.FixedClockConfig.class
})
@ActiveProfiles("test")
@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "spring.datasource.hikari.maximum-pool-size=4",
        "spring.datasource.hikari.minimum-idle=4"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OtpChallengeVerifierIntegrationTest {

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

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter
            verificationRateLimiter;

    @org.junit.jupiter.api.BeforeEach
    void configureVerificationDependencies() {
        org.mockito.Mockito.doReturn(POLICY)
                .when(verificationPolicyResolver).resolve();
    }


    private static final Instant NOW =
            Instant.parse("2026-12-01T10:00:00Z");

    private static final String CODE = "004729";
    private static final String WRONG_CODE = "123456";
    private static final String EMAIL = "customer@example.com";

    private static final OtpPolicy POLICY =
            policy(6, 3);

    @Autowired
    private OtpChallengeVerifier verifier;

    @Autowired
    private OtpChallengeRepository repository;

    @Autowired
    private UserAccountRepository userAccountRepository;

    @Autowired
    private HmacOtpCodeHasher hasher;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private OtpChallengeIssuer issuer;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private AdjustableClock testClock;

    @MockitoBean
    private EmailSender emailSender;

    @MockitoBean
    private RedisStringStore redisStringStore;

    // Successful verification

    @Test
    void verifiesCorrectCodeAndPersistsConsumptionDeadline() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN,
                NOW.plusSeconds(30)
        );

        // Active length has changed since issuance.
        OtpPolicy changedPolicy = policy(4, 3);
        org.mockito.Mockito.doReturn(changedPolicy)
                .when(verificationPolicyResolver).resolve();


        assertThat(verifier.verifyOwned(
                owner.getId(),
                challenge.getChallengeReference(),
                OtpPurpose.LOGIN,
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(OtpVerificationOutcome.VERIFIED);

        assertVerified(challenge);

        OtpChallenge stored = reload(challenge);

        assertThat(stored.getAttemptCount()).isZero();

        assertThat(stored.getCodeHash())
                .isEqualTo(challenge.getCodeHash());
    }

    @Test
    void rejectsStaleLoginBindingEvenAfterReactivation() {
        UserAccount owner = createOwner();
        OtpChallenge challenge = seedLogin(owner);
        jdbcClient.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id")
                .param("id", owner.getId()).update();
        jdbcClient.sql("UPDATE user_account SET status = 'ACTIVE' WHERE id = :id")
                .param("id", owner.getId()).update();
        assertThat(verifyLogin(owner, challenge, CODE, POLICY))
                .isEqualTo(OtpVerificationOutcome.INVALID_CHALLENGE);
        assertPending(challenge, 0);
    }

    @Test
    void rejectsLegacyUnboundLoginChallenge() {
        UserAccount owner = createOwner();
        UUID reference = UUID.randomUUID();
        var challenge = repository.saveAndFlush(OtpChallenge.create(reference, owner,
                OtpPurpose.LOGIN, EMAIL, null, hasher.hash(reference, OtpPurpose.LOGIN, CODE),
                null, null, NOW.plusSeconds(300), NOW.minusSeconds(60)));
        assertThat(verifyLogin(owner, challenge, CODE, POLICY))
                .isEqualTo(OtpVerificationOutcome.INVALID_CHALLENGE);
        assertPending(challenge, 0);
    }

    // Durable failed attempts

    @Test
    void persistsFailedAttemptsAndAllowsLaterCorrectCode() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedLogin(owner);

        for (int attempt = 1; attempt <= 2; attempt++) {
            assertThat(verifyLogin(
                    owner,
                    challenge,
                    WRONG_CODE,
                    POLICY
            )).isEqualTo(
                    OtpVerificationOutcome.INVALID_OTP
            );

            assertPending(challenge, attempt);
        }

        assertThat(verifyLogin(
                owner,
                challenge,
                CODE,
                POLICY
        )).isEqualTo(OtpVerificationOutcome.VERIFIED);

        assertVerified(challenge);

        assertThat(reload(challenge).getAttemptCount())
                .isEqualTo(2);
    }

    @Test
    void enforcesCurrentEffectiveAttemptLimit() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedLogin(owner);

        for (int attempt = 1; attempt <= 3; attempt++) {
            assertThat(verifyLogin(
                    owner,
                    challenge,
                    WRONG_CODE,
                    POLICY
            )).isEqualTo(
                    OtpVerificationOutcome.INVALID_OTP
            );

            assertPending(challenge, attempt);
        }

        assertThat(verifyLogin(
                owner,
                challenge,
                CODE,
                POLICY
        )).isEqualTo(
                OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED
        );

        assertPending(challenge, 3);

        OtpPolicy increasedLimit = policy(6, 4);

        assertThat(verifyLogin(
                owner,
                challenge,
                CODE,
                increasedLimit
        )).isEqualTo(OtpVerificationOutcome.VERIFIED);

        assertVerified(challenge);

        assertThat(reload(challenge).getAttemptCount())
                .isEqualTo(3);
    }

    // Expiry and lifecycle state

    @ParameterizedTest
    @ValueSource(longs = {-1, 0})
    void rejectsExpiredChallengeIncludingExactBoundary(
            long seconds
    ) {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN,
                NOW.plusSeconds(seconds)
        );

        assertThat(verifyLogin(
                owner,
                challenge,
                CODE,
                POLICY
        )).isEqualTo(
                OtpVerificationOutcome.CHALLENGE_EXPIRED
        );

        assertPending(challenge, 0);
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpChallengeStatus.class,
            names = {"VERIFIED", "CONSUMED"}
    )
    void rejectsNonPendingChallenge(
            OtpChallengeStatus status
    ) {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedLogin(owner);

        challenge.markVerified(
                NOW.minusSeconds(20),
                NOW.plusSeconds(120)
        );

        if (status == OtpChallengeStatus.CONSUMED) {
            challenge.markConsumed(
                    NOW.minusSeconds(10)
            );
        }

        repository.saveAndFlush(challenge);

        assertThat(verifyLogin(
                owner,
                challenge,
                CODE,
                POLICY
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_CHALLENGE
        );

        OtpChallenge stored = reload(challenge);

        assertThat(stored.getStatus()).isEqualTo(status);
        assertThat(stored.getAttemptCount()).isZero();

        assertThat(stored.getVerifiedAt())
                .isEqualTo(NOW.minusSeconds(20));
    }

    // Ownership and purpose

    @Test
    void rejectsIncorrectOwnerAndPurposeWithoutCountingAttempts() {
        UserAccount owner = createOwner();
        UserAccount otherOwner = createOwner();

        OtpChallenge challenge = seedLogin(owner);

        assertThat(verifyLogin(
                otherOwner,
                challenge,
                CODE,
                POLICY
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_CHALLENGE
        );

        assertThat(verifier.verifyOwned(
                owner.getId(),
                challenge.getChallengeReference(),
                OtpPurpose.CHANGE_PASSWORD,
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_CHALLENGE
        );

        assertPending(challenge, 0);
    }

    @Test
    void rejectsUnknownChallengeReference() {
        UserAccount owner = createOwner();

        assertThat(verifier.verifyOwned(
                owner.getId(),
                UUID.randomUUID(),
                OtpPurpose.LOGIN,
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_CHALLENGE
        );
    }

    // Malformed codes

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "abc",
            "1234567890123"
    })
    void countsMalformedCodeAsFailedEligibleAttempt(
            String code
    ) {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedLogin(owner);

        assertThat(verifyLogin(
                owner,
                challenge,
                code,
                POLICY
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_OTP
        );

        assertPending(challenge, 1);
    }

    // Public recovery

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {"FORGOT_USER_ID", "FORGOT_PASSWORD"}
    )
    void verifiesRealPublicRecoveryChallenge(
            OtpPurpose purpose
    ) {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                purpose,
                NOW.plusSeconds(300)
        );

        assertThat(verifier.verifyPublicRecovery(
                challenge.getChallengeReference(),
                purpose,
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(OtpVerificationOutcome.VERIFIED);

        assertVerified(challenge);
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {"FORGOT_USER_ID", "FORGOT_PASSWORD"}
    )
    void neverVerifiesSyntheticChallengeEvenWithMatchingHash(
            OtpPurpose purpose
    ) {
        // Deliberately seed a synthetic row with a matching
        // HMAC to test the independent synthetic-state guard.
        OtpChallenge challenge = seed(
                null,
                purpose,
                NOW.plusSeconds(300)
        );

        assertThat(hasher.matches(
                challenge.getChallengeReference(),
                purpose,
                CODE,
                challenge.getCodeHash()
        )).isTrue();

        assertThat(verifier.verifyPublicRecovery(
                challenge.getChallengeReference(),
                purpose,
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_OTP
        );

        assertPending(challenge, 1);

        assertThat(reload(challenge).isSynthetic())
                .isTrue();
    }

    @Test
    void rejectsLoginThroughPublicRecoveryOperation() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedLogin(owner);

        assertThat(verifier.verifyPublicRecovery(
                challenge.getChallengeReference(),
                OtpPurpose.LOGIN,
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_CHALLENGE
        );

        assertPending(challenge, 0);
    }

    // Registration

    @Test
    void verifiesRegistrationWithoutRemovingPendingContext() {
        OtpChallenge challenge = seed(
                null,
                OtpPurpose.REGISTER_CUSTOMER,
                NOW.plusSeconds(300)
        );

        assertThat(verifier.verifyRegistration(
                challenge.getChallengeReference(),
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(OtpVerificationOutcome.VERIFIED);

        assertVerified(challenge);

        assertThat(reload(challenge).getContextPayload())
                .isEqualTo(challenge.getContextPayload());
    }

    @Test
    void rejectsPublicChallengesThroughOwnerBoundOperation() {
        UserAccount owner = createOwner();

        OtpChallenge recovery = seed(
                owner,
                OtpPurpose.FORGOT_PASSWORD,
                NOW.plusSeconds(300)
        );

        OtpChallenge registration = seed(
                null,
                OtpPurpose.REGISTER_CUSTOMER,
                NOW.plusSeconds(300)
        );

        assertThat(verifier.verifyOwned(
                owner.getId(),
                recovery.getChallengeReference(),
                OtpPurpose.FORGOT_PASSWORD,
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_CHALLENGE
        );

        assertThat(verifier.verifyOwned(
                null,
                registration.getChallengeReference(),
                OtpPurpose.REGISTER_CUSTOMER,
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_CHALLENGE
        );

        assertPending(recovery, 0);
        assertPending(registration, 0);
    }

    // Transaction and policy boundaries

    @Test
    void rejectsVerificationInsideExistingTransaction() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedLogin(owner);

        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status ->
                        verifyLogin(
                                owner,
                                challenge,
                                CODE,
                                POLICY
                        )
                )
        ).isInstanceOf(
                IllegalTransactionStateException.class
        );

        assertPending(challenge, 0);
    }

    @Test
    void rejectsMissingEffectivePolicy() {
        UserAccount owner = createOwner();
        OtpChallenge challenge = seedLogin(owner);

        org.mockito.Mockito.doThrow(
                new com.apexbank.shared.exception.ApexBankException(
                        "OTP_POLICY_UNAVAILABLE",
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "OTP functionality is temporarily unavailable."
                )
        ).when(verificationPolicyResolver).resolve();

        assertThatThrownBy(() ->
                verifyLogin(owner, challenge, CODE, POLICY)
        ).isInstanceOfSatisfying(
                com.apexbank.shared.exception.ApexBankException.class,
                exception -> {
                    assertThat(exception.getErrorCode())
                            .isEqualTo("OTP_POLICY_UNAVAILABLE");
                    assertThat(exception.getStatus())
                            .isEqualTo(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
                }
        );

        assertPending(challenge, 0);
        org.mockito.Mockito.verify(verificationRateLimiter).enforce(java.util.List.of(
                new com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Counter(
                        com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Scope.VERIFY_IP,
                        REQUEST_CONTEXT.clientIp())));
        org.mockito.Mockito.verifyNoMoreInteractions(verificationRateLimiter);
    }

    // Concurrent verification

    @Test
    void permitsOnlyOneConcurrentSuccessfulVerification()
            throws Exception {

        UserAccount owner = createOwner();
        OtpChallenge challenge = seedLogin(owner);

        List<OtpVerificationOutcome> outcomes =
                runWithChallengeLocked(
                        challenge,
                        List.of(
                                () -> verifyLogin(
                                        owner, challenge, CODE, POLICY
                                ),
                                () -> verifyLogin(
                                        owner, challenge, CODE, POLICY
                                )
                        ),
                        () -> {}
                );

        assertThat(outcomes).containsExactlyInAnyOrder(
                OtpVerificationOutcome.VERIFIED,
                OtpVerificationOutcome.INVALID_CHALLENGE
        );

        assertVerified(challenge);

        assertThat(reload(challenge).getAttemptCount())
                .isZero();
    }

    @Test
    void concurrentFailuresCannotExceedAttemptLimit()
            throws Exception {

        UserAccount owner = createOwner();
        OtpChallenge challenge = seedLogin(owner);

        challenge.recordFailedAttempt(NOW.minusSeconds(30));
        challenge.recordFailedAttempt(NOW.minusSeconds(20));

        repository.saveAndFlush(challenge);

        List<OtpVerificationOutcome> outcomes =
                runWithChallengeLocked(
                        challenge,
                        List.of(
                                () -> verifyLogin(
                                        owner,
                                        challenge,
                                        WRONG_CODE,
                                        POLICY
                                ),
                                () -> verifyLogin(
                                        owner,
                                        challenge,
                                        WRONG_CODE,
                                        POLICY
                                )
                        ),
                        () -> {}
                );

        assertThat(outcomes).containsExactlyInAnyOrder(
                OtpVerificationOutcome.INVALID_OTP,
                OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED
        );

        assertPending(challenge, 3);
    }

    @Test
    void rejectsChallengeThatExpiresWhileWaitingForLock()
            throws Exception {

        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN,
                NOW.plusSeconds(1)
        );

        List<OtpVerificationOutcome> outcomes =
                runWithChallengeLocked(
                        challenge,
                        List.of(
                                () -> verifyLogin(
                                        owner, challenge, CODE, POLICY
                                )
                        ),
                        () -> testClock.setInstant(
                                NOW.plusSeconds(1)
                        )
                );

        assertThat(outcomes).containsExactly(
                OtpVerificationOutcome.CHALLENGE_EXPIRED
        );

        assertPending(challenge, 0);
    }

    @Test
    void issuanceObservesConsumptionDeadlineAfterConcurrentVerification()
            throws Exception {

        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN,
                NOW.plusSeconds(1)
        );

        CountDownLatch clockRead = new CountDownLatch(1);
        CountDownLatch allowVerification = new CountDownLatch(1);

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        try {
            Future<OtpVerificationOutcome> verification =
                    executor.submit(() -> {

                        testClock.afterRead.set(() -> {
                            clockRead.countDown();
                            awaitLatch(allowVerification);
                        });

                        try {
                            return verifyLogin(
                                    owner,
                                    challenge,
                                    CODE,
                                    POLICY
                            );
                        } finally {
                            testClock.afterRead.remove();
                        }
                    });

            awaitLatch(clockRead);

            // The original OTP validity window expires.
            testClock.setInstant(NOW.plusSeconds(2));

            Future<?> issuance = executor.submit(() ->
                    assertThatThrownBy(() -> issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
                    ))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessage(
                                    "An active OTP challenge already exists"
                            )
            );

            awaitBlockedOtpQueries(1);

            // Verification extends the challenge's expiry
            // before issuance can acquire the challenge lock.
            allowVerification.countDown();

            assertThat(verification.get(
                    15, TimeUnit.SECONDS
            )).isEqualTo(OtpVerificationOutcome.VERIFIED);

            issuance.get(15, TimeUnit.SECONDS);

            assertVerified(challenge);

            long count = jdbcClient.sql("""
                SELECT COUNT(*)
                FROM otp_challenge
                WHERE user_account_id = :ownerId
                """)
                    .param("ownerId", owner.getId())
                    .query(Long.class)
                    .single();

            assertThat(count).isEqualTo(1);

        } finally {
            allowVerification.countDown();
            executor.shutdownNow();

            assertThat(executor.awaitTermination(
                    15, TimeUnit.SECONDS
            )).isTrue();
        }
    }

    @Test
    void rejectsRecoveryChallengeWithoutIdentityBinding() {

        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.FORGOT_PASSWORD,
                NOW.plusSeconds(300)
        );

        jdbcClient.sql("""
                UPDATE otp_challenge
                SET context_payload = NULL
                WHERE challenge_reference = :reference
                """)
                .param(
                        "reference",
                        challenge.getChallengeReference()
                )
                .update();

        assertThat(verifier.verifyPublicRecovery(
                challenge.getChallengeReference(),
                OtpPurpose.FORGOT_PASSWORD,
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_CHALLENGE
        );

        assertPending(challenge, 0);
    }

    // Test helpers

    private OtpVerificationOutcome verifyLogin(
            UserAccount owner,
            OtpChallenge challenge,
            String code,
            OtpPolicy policy
    ) {
        if (policy != POLICY) {
            org.mockito.Mockito.doReturn(policy)
                    .when(verificationPolicyResolver).resolve();
        }

        return verifier.verifyOwned(
                owner.getId(),
                challenge.getChallengeReference(),
                OtpPurpose.LOGIN,
                code,
                REQUEST_CONTEXT
        );
    }

    private void assertPending(
            OtpChallenge original,
            int expectedAttempts
    ) {
        OtpChallenge stored = reload(original);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(stored.getAttemptCount())
                .isEqualTo(expectedAttempts);

        assertThat(stored.getExpiresAt())
                .isEqualTo(original.getExpiresAt());

        assertThat(stored.getCodeHash())
                .isEqualTo(original.getCodeHash());

        assertThat(stored.getVerifiedAt()).isNull();
        assertThat(stored.getConsumedAt()).isNull();

        assertThat(stored.getUpdatedAt())
                .isEqualTo(
                        expectedAttempts == 0
                                ? original.getUpdatedAt()
                                : NOW
                );
    }

    private void assertVerified(OtpChallenge original) {
        OtpChallenge stored = reload(original);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(stored.getVerifiedAt())
                .isEqualTo(NOW);

        assertThat(stored.getUpdatedAt())
                .isEqualTo(NOW);

        assertThat(stored.getExpiresAt())
                .isEqualTo(
                        NOW.plus(POLICY.consumptionDuration())
                );

        assertThat(stored.getConsumedAt()).isNull();
    }

    private OtpChallenge reload(OtpChallenge challenge) {
        return repository.findByChallengeReference(
                challenge.getChallengeReference()
        ).orElseThrow();
    }

    private UserAccount createOwner() {
        return userAccountRepository.saveAndFlush(
                UserAccount.create(
                        "otp-test-" + UUID.randomUUID(),
                        "test-password-hash",
                        UserRole.CUSTOMER,
                        NOW.minusSeconds(3600)
                )
        );
    }

    private OtpChallenge seedLogin(UserAccount owner) {
        return seed(
                owner,
                OtpPurpose.LOGIN,
                NOW.plusSeconds(300)
        );
    }

    private OtpChallenge seed(
            UserAccount owner,
            OtpPurpose purpose,
            Instant expiry
    ) {
        UUID reference = UUID.randomUUID();

        boolean registration =
                purpose == OtpPurpose.REGISTER_CUSTOMER;

        Map<String, Object> context = registration
                ? Map.of("loginId", "pending-customer")
                : (purpose == OtpPurpose.FORGOT_USER_ID
                || purpose == OtpPurpose.FORGOT_PASSWORD)
                ? java.util.Map.of("recoveryIdentityDigest", "a".repeat(64),
                        "recoveryRateLimitDigest", "b".repeat(64))
                : purpose == OtpPurpose.LOGIN ? LoginChallengeState.context(owner) : null;

        String targetEmail =
                owner == null && !registration
                        ? null
                        : EMAIL;

        return repository.saveAndFlush(
                OtpChallenge.create(
                        reference,
                        owner,
                        purpose,
                        targetEmail,
                        context,
                        hasher.hash(reference, purpose, CODE),
                        null,
                        null,
                        expiry,
                        NOW.minusSeconds(60)
                )
        );
    }

    private static OtpPolicy policy(
            int length,
            int maxAttempts
    ) {
        return new OtpPolicy(
                length,
                Duration.ofMinutes(5),
                maxAttempts,
                Duration.ofMinutes(2),
                Duration.ofSeconds(60)
        );
    }

    private <T> List<T> runWithChallengeLocked(
            OtpChallenge challenge,
            List<Callable<T>> operations,
            Runnable afterBlocking
    ) throws Exception {

        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        ExecutorService executor =
                Executors.newFixedThreadPool(
                        operations.size() + 1
                );

        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        try {
            Future<?> holder = executor.submit(() ->
                    transaction.executeWithoutResult(status -> {

                        repository.findByChallengeReferenceForUpdate(
                                challenge.getChallengeReference()
                        ).orElseThrow();

                        locked.countDown();

                        awaitLatch(release);
                    })
            );

            awaitLatch(locked);

            List<Future<T>> futures = new ArrayList<>();

            for (Callable<T> operation : operations) {
                futures.add(executor.submit(operation));
            }

            awaitBlockedOtpQueries(operations.size());

            afterBlocking.run();

            release.countDown();

            holder.get(15, TimeUnit.SECONDS);

            List<T> outcomes = new ArrayList<>();

            for (Future<T> future : futures) {
                outcomes.add(
                        future.get(15, TimeUnit.SECONDS)
                );
            }

            return outcomes;

        } finally {
            release.countDown();
            executor.shutdownNow();

            assertThat(executor.awaitTermination(
                    15, TimeUnit.SECONDS
            )).isTrue();
        }
    }

    private void awaitBlockedOtpQueries(int expected)
            throws InterruptedException {

        long started = System.nanoTime();

        long timeout = TimeUnit.SECONDS.toNanos(10);

        while (System.nanoTime() - started < timeout) {

            long blocked = jdbcClient.sql("""
                SELECT COUNT(*)
                FROM pg_stat_activity
                WHERE datname = current_database()
                  AND wait_event_type = 'Lock'
                  AND cardinality(pg_blocking_pids(pid)) > 0
                  AND (lower(query) LIKE '%otp_challenge%'
                       OR lower(query) LIKE '%user_account%')
                """)
                    .query(Long.class)
                    .single();

            if (blocked >= expected) {
                return;
            }

            Thread.sleep(20);
        }

        throw new AssertionError(
                "Expected PostgreSQL OTP lock contention was not observed"
        );
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new AssertionError(
                        "Concurrency coordination timed out"
                );
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();

            throw new AssertionError(
                    "Concurrency coordination interrupted",
                    exception
            );
        }
    }

    @AfterEach
    void resetTestClock() {
        testClock.setInstant(NOW);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedClockConfig {

        @Bean
        @Primary
        AdjustableClock otpTestClock() {
            return new AdjustableClock(
                    new AtomicReference<>(NOW),
                    ZoneOffset.UTC,
                    new ThreadLocal<>()
            );
        }
    }

    static final class AdjustableClock extends Clock {

        private final AtomicReference<Instant> current;
        private final ZoneId zone;
        private final ThreadLocal<Runnable> afterRead;

        AdjustableClock(
                AtomicReference<Instant> current,
                ZoneId zone,
                ThreadLocal<Runnable> afterRead
        ) {
            this.current = current;
            this.zone = zone;
            this.afterRead = afterRead;
        }

        void setInstant(Instant instant) {
            current.set(instant);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new AdjustableClock(
                    current,
                    zone,
                    afterRead
            );
        }

        @Override
        public Instant instant() {
            Instant captured = current.get();

            Runnable action = afterRead.get();

            if (action != null) {
                action.run();
            }

            return captured;
        }
    }
}