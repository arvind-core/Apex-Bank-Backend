package com.apexbank.modules.auth.application.otp;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.shared.redis.RedisStringStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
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
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import({
        TestcontainersConfiguration.class,
        OtpChallengeConsumerIntegrationTest.FixedClockConfig.class
})
@ActiveProfiles("test")
@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "spring.datasource.hikari.maximum-pool-size=4"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OtpChallengeConsumerIntegrationTest {

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver loginEmailResolver;

    @org.junit.jupiter.api.BeforeEach
    void configureLoginDestinationFixture() {
        OtpIssuanceTestSupport.customerDestination(loginEmailResolver, java.util.Optional.of(EMAIL));
    }


    private static final Instant NOW =
            Instant.parse("2026-12-02T10:00:00Z");

    private static final String EMAIL =
            "customer@example.com";

    private static final String FINGERPRINT =
            "test-operation-fingerprint";

    private static final String IDEMPOTENCY_KEY =
            "test-idempotency-key";

    @Autowired
    private OtpChallengeConsumer consumer;

    @Autowired
    private OtpChallengeRepository repository;

    @Autowired
    private UserAccountRepository userAccountRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private AdjustableClock testClock;

    @MockitoBean
    private RedisStringStore redisStringStore;

    // Successful consumption

    @Test
    void consumesVerifiedLoginChallenge() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                OtpPurpose.LOGIN,
                null,
                null
        );

        inTransaction(() -> consumer.consumeLogin(
                owner.getId(),
                challenge.getChallengeReference()
        ));

        assertConsumed(challenge);
    }

    @Test
    void rejectsVerifiedLoginAfterDurableRevisionChanges() {
        UserAccount owner = createOwner();
        OtpChallenge challenge = seedVerified(owner, OtpPurpose.LOGIN, null, null);
        jdbcClient.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :id")
                .param("id", owner.getId()).update();
        jdbcClient.sql("UPDATE user_account SET status = 'ACTIVE' WHERE id = :id")
                .param("id", owner.getId()).update();
        assertRejected(OtpChallengeConsumer.Rejection.INVALID_CHALLENGE,
                () -> consumer.consumeLogin(owner.getId(), challenge.getChallengeReference()));
        assertUnchanged(challenge);
    }

    @Test
    void consumesRealPasswordResetChallenge() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                OtpPurpose.FORGOT_PASSWORD,
                null,
                null
        );

        inTransaction(() -> consumer.consumePasswordReset(
                owner.getId(),
                challenge.getChallengeReference()
        ));

        assertConsumed(challenge);
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {
                    "UPI_TRANSFER",
                    "CHANGE_PASSWORD",
                    "TELEGRAM_UNLINK"
            }
    )
    void consumesCorrectlyBoundProtectedOperation(
            OtpPurpose purpose
    ) {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                purpose,
                FINGERPRINT,
                IDEMPOTENCY_KEY
        );

        inTransaction(() -> consumer.consumeBoundOperation(
                owner.getId(),
                challenge.getChallengeReference(),
                purpose,
                FINGERPRINT,
                IDEMPOTENCY_KEY
        ));

        assertConsumed(challenge);
    }

    @Test
    void genericBoundConsumptionCannotConsumeMobileReplacementProofs() {
        UserAccount owner = createOwner();
        OtpChallenge challenge = seedVerified(owner, OtpPurpose.CUSTOMER_PHONE_NUMBER_CHANGE, FINGERPRINT, IDEMPOTENCY_KEY);
        assertRejected(OtpChallengeConsumer.Rejection.INVALID_CHALLENGE, () -> consumer.consumeBoundOperation(
                owner.getId(), challenge.getChallengeReference(), OtpPurpose.CUSTOMER_PHONE_NUMBER_CHANGE,
                FINGERPRINT, IDEMPOTENCY_KEY));
        assertUnchanged(challenge);
    }

    @Test
    void consumesBoundRegistrationAndRemovesContext() {
        OtpChallenge challenge = seedVerified(
                null,
                OtpPurpose.REGISTER_CUSTOMER,
                FINGERPRINT,
                IDEMPOTENCY_KEY
        );

        assertThat(challenge.getContextPayload())
                .isNotEmpty();

        inTransaction(() -> consumer.consumeBoundRegistration(
                challenge.getChallengeReference(),
                FINGERPRINT,
                IDEMPOTENCY_KEY
        ));

        assertConsumed(challenge);

        assertThat(reload(challenge).getContextPayload())
                .isNull();
    }

    // Lifecycle and expiry

    @ParameterizedTest
    @EnumSource(
            value = OtpChallengeStatus.class,
            names = {"PENDING", "CONSUMED"}
    )
    void rejectsNonVerifiedChallenge(
            OtpChallengeStatus status
    ) {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN,
                status,
                NOW.plusSeconds(60),
                null,
                null
        );

        assertRejected(
                status == OtpChallengeStatus.CONSUMED
                        ? OtpChallengeConsumer.Rejection.ALREADY_CONSUMED
                        : OtpChallengeConsumer.Rejection.INVALID_CHALLENGE,
                () -> consumer.consumeLogin(
                        owner.getId(),
                        challenge.getChallengeReference()
                )
        );

        assertUnchanged(challenge);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0})
    void rejectsExpiredConsumptionWindow(
            long seconds
    ) {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN,
                OtpChallengeStatus.VERIFIED,
                NOW.plusSeconds(seconds),
                null,
                null
        );

        assertRejected(
                OtpChallengeConsumer.Rejection.CHALLENGE_EXPIRED,
                () -> consumer.consumeLogin(
                        owner.getId(),
                        challenge.getChallengeReference()
                )
        );

        assertUnchanged(challenge);
    }

    @Test
    void rejectsRepeatedConsumption() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                OtpPurpose.LOGIN,
                null,
                null
        );

        inTransaction(() -> consumer.consumeLogin(
                owner.getId(),
                challenge.getChallengeReference()
        ));

        assertConsumed(challenge);

        assertRejected(
                OtpChallengeConsumer.Rejection.ALREADY_CONSUMED,
                () -> consumer.consumeLogin(
                        owner.getId(),
                        challenge.getChallengeReference()
                )
        );

        assertConsumed(challenge);
    }

    // Ownership and purpose validation

    @Test
    void rejectsIncorrectOwnerAndPurpose() {
        UserAccount owner = createOwner();
        UserAccount otherOwner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                OtpPurpose.LOGIN,
                null,
                null
        );

        assertRejected(
                OtpChallengeConsumer.Rejection.INVALID_CHALLENGE,
                () -> consumer.consumeLogin(
                        otherOwner.getId(),
                        challenge.getChallengeReference()
                )
        );

        assertRejected(
                OtpChallengeConsumer.Rejection.INVALID_CHALLENGE,
                () -> consumer.consumePasswordReset(
                        owner.getId(),
                        challenge.getChallengeReference()
                )
        );

        assertUnchanged(challenge);
    }

    @Test
    void rejectsUnknownReferenceAndMissingOwner() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                OtpPurpose.LOGIN,
                null,
                null
        );

        assertRejected(
                OtpChallengeConsumer.Rejection.INVALID_CHALLENGE,
                () -> consumer.consumeLogin(
                        owner.getId(),
                        UUID.randomUUID()
                )
        );

        assertRejected(
                OtpChallengeConsumer.Rejection.INVALID_CHALLENGE,
                () -> consumer.consumeLogin(
                        owner.getId(),
                        null
                )
        );

        assertRejected(
                OtpChallengeConsumer.Rejection.INVALID_CHALLENGE,
                () -> consumer.consumeLogin(
                        null,
                        challenge.getChallengeReference()
                )
        );

        assertUnchanged(challenge);
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {
                    "LOGIN",
                    "REGISTER_CUSTOMER",
                    "FORGOT_USER_ID",
                    "FORGOT_PASSWORD",
                    "CUSTOMER_EMAIL_CHANGE_CURRENT",
                    "CUSTOMER_EMAIL_CHANGE_NEW"
            }
    )
    void rejectsUnsupportedBoundOperationPurpose(
            OtpPurpose purpose
    ) {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                purpose == OtpPurpose.REGISTER_CUSTOMER
                        ? null
                        : owner,
                purpose,
                FINGERPRINT,
                IDEMPOTENCY_KEY
        );

        assertRejected(
                OtpChallengeConsumer.Rejection.INVALID_CHALLENGE,
                () -> consumer.consumeBoundOperation(
                        owner.getId(),
                        challenge.getChallengeReference(),
                        purpose,
                        FINGERPRINT,
                        IDEMPOTENCY_KEY
                )
        );

        assertUnchanged(challenge);
    }

    // Request binding protection

    @ParameterizedTest
    @CsvSource(
            nullValues = "NULL",
            value = {
                    "fp,key,other,key",
                    "fp,key,fp,other",
                    "fp,key,NULL,key",
                    "fp,key,fp,NULL",
                    "fp,key,NULL,NULL",
                    "NULL,NULL,NULL,NULL",
                    "NULL,key,NULL,key",
                    "fp,NULL,fp,NULL",
                    "fp,key,'',key",
                    "fp,key,fp,''"
            }
    )
    void rejectsMissingOrMismatchedRequestBinding(
            String storedFingerprint,
            String storedKey,
            String submittedFingerprint,
            String submittedKey
    ) {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                OtpPurpose.UPI_TRANSFER,
                storedFingerprint,
                storedKey
        );

        assertRejected(
                OtpChallengeConsumer.Rejection.BINDING_MISMATCH,
                () -> consumer.consumeBoundOperation(
                        owner.getId(),
                        challenge.getChallengeReference(),
                        OtpPurpose.UPI_TRANSFER,
                        submittedFingerprint,
                        submittedKey
                )
        );

        assertUnchanged(challenge);
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {"LOGIN", "FORGOT_PASSWORD"}
    )
    void unboundOperationsCannotBypassExistingBindings(
            OtpPurpose purpose
    ) {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                purpose,
                FINGERPRINT,
                IDEMPOTENCY_KEY
        );

        Runnable operation =
                purpose == OtpPurpose.LOGIN
                        ? () -> consumer.consumeLogin(
                        owner.getId(),
                        challenge.getChallengeReference()
                )
                        : () -> consumer.consumePasswordReset(
                        owner.getId(),
                        challenge.getChallengeReference()
                );

        assertRejected(
                OtpChallengeConsumer.Rejection.BINDING_MISMATCH,
                operation
        );

        assertUnchanged(challenge);
    }

    @Test
    void rejectsRegistrationWithoutRequiredBinding() {
        OtpChallenge challenge = seedVerified(
                null,
                OtpPurpose.REGISTER_CUSTOMER,
                null,
                null
        );

        assertRejected(
                OtpChallengeConsumer.Rejection.BINDING_MISMATCH,
                () -> consumer.consumeBoundRegistration(
                        challenge.getChallengeReference(),
                        null,
                        null
                )
        );

        assertUnchanged(challenge);

        assertThat(reload(challenge).getContextPayload())
                .isNotEmpty();
    }

    // Synthetic challenge protection

    @Test
    void rejectsSyntheticPasswordRecoveryChallenge() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                null,
                OtpPurpose.FORGOT_PASSWORD,
                OtpChallengeStatus.PENDING,
                NOW.plusSeconds(60),
                null,
                null
        );

        assertThat(challenge.isSynthetic()).isTrue();

        assertRejected(
                OtpChallengeConsumer.Rejection.INVALID_CHALLENGE,
                () -> consumer.consumePasswordReset(
                        owner.getId(),
                        challenge.getChallengeReference()
                )
        );

        assertUnchanged(challenge);
    }

    // Transaction requirements

    @Test
    void rejectsConsumptionWithoutExistingTransaction() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                OtpPurpose.LOGIN,
                null,
                null
        );

        assertThatThrownBy(() -> consumer.consumeLogin(
                owner.getId(),
                challenge.getChallengeReference()
        )).isInstanceOf(
                IllegalTransactionStateException.class
        );

        assertUnchanged(challenge);
    }

    @Test
    void rejectsConsumptionInsideReadOnlyTransaction() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                OtpPurpose.LOGIN,
                null,
                null
        );

        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        transaction.setReadOnly(true);

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status ->
                        consumer.consumeLogin(
                                owner.getId(),
                                challenge.getChallengeReference()
                        )
                )
        ).isInstanceOf(
                IllegalTransactionStateException.class
        );

        assertUnchanged(challenge);
    }

    // Concurrent consumption

    @Test
    void onlyOneConcurrentConsumptionCommitsProtectedWrite()
            throws Exception {

        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                OtpPurpose.UPI_TRANSFER,
                FINGERPRINT,
                IDEMPOTENCY_KEY
        );

        String firstLoginId = newProtectedLoginId();
        String secondLoginId = newProtectedLoginId();

        List<Boolean> outcomes = runWithChallengeLocked(
                challenge,
                List.of(
                        () -> attemptBoundConsumption(
                                owner, challenge, firstLoginId
                        ),
                        () -> attemptBoundConsumption(
                                owner, challenge, secondLoginId
                        )
                ),
                () -> {}
        );

        assertThat(outcomes)
                .containsExactlyInAnyOrder(true, false);

        boolean firstWriteExists =
                userAccountRepository.existsByLoginId(
                        firstLoginId
                );

        boolean secondWriteExists =
                userAccountRepository.existsByLoginId(
                        secondLoginId
                );

        assertThat(firstWriteExists ^ secondWriteExists)
                .isTrue();

        assertConsumed(challenge);
    }

    @Test
    void rejectsConsumptionFromStalePersistenceContext()
            throws Exception {

        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                OtpPurpose.LOGIN,
                null,
                null
        );

        ExecutorService executor =
                Executors.newSingleThreadExecutor();

        try {
            assertRejected(
                    OtpChallengeConsumer.Rejection.ALREADY_CONSUMED,
                    () -> {
                        // Load into the caller's persistence context
                        // before the competing transaction commits.
                        OtpChallenge cached = reload(challenge);

                        assertThat(cached.getStatus())
                                .isEqualTo(
                                        OtpChallengeStatus.VERIFIED
                                );

                        Future<?> competing = executor.submit(() ->
                                inTransaction(() ->
                                        consumer.consumeLogin(
                                                owner.getId(),
                                                challenge.getChallengeReference()
                                        )
                                )
                        );

                        awaitFuture(competing);

                        // The managed entity still contains stale state.
                        assertThat(cached.getStatus())
                                .isEqualTo(
                                        OtpChallengeStatus.VERIFIED
                                );

                        consumer.consumeLogin(
                                owner.getId(),
                                challenge.getChallengeReference()
                        );
                    }
            );

            assertConsumed(challenge);

        } finally {
            executor.shutdownNow();

            assertThat(executor.awaitTermination(
                    15, TimeUnit.SECONDS
            )).isTrue();
        }
    }

    @Test
    void rejectsConsumptionThatExpiresWhileWaitingForLock()
            throws Exception {

        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN,
                OtpChallengeStatus.VERIFIED,
                NOW.plusSeconds(1),
                null,
                null
        );

        List<OtpChallengeConsumer.Rejection> outcomes =
                runWithChallengeLocked(
                        challenge,
                        List.of(() -> {
                            try {
                                inTransaction(() ->
                                        consumer.consumeLogin(
                                                owner.getId(),
                                                challenge.getChallengeReference()
                                        )
                                );

                                throw new AssertionError(
                                        "Expired consumption succeeded"
                                );

                            } catch (
                                    OtpChallengeConsumer
                                            .ConsumptionRejectedException exception
                            ) {
                                return exception.reason();
                            }
                        }),
                        () -> testClock.setInstant(
                                NOW.plusSeconds(1)
                        )
                );

        assertThat(outcomes).containsExactly(
                OtpChallengeConsumer.Rejection.CHALLENGE_EXPIRED
        );

        assertUnchanged(challenge);
    }

    // Atomic rollback

    @Test
    void rollsBackConsumptionAndProtectedWriteTogether() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                OtpPurpose.UPI_TRANSFER,
                FINGERPRINT,
                IDEMPOTENCY_KEY
        );

        String protectedLoginId = newProtectedLoginId();

        assertThatThrownBy(() ->
                inTransaction(() -> {
                    consumer.consumeBoundOperation(
                            owner.getId(),
                            challenge.getChallengeReference(),
                            OtpPurpose.UPI_TRANSFER,
                            FINGERPRINT,
                            IDEMPOTENCY_KEY
                    );

                    persistProtectedWrite(protectedLoginId);

                    // Verify that both changes have reached PostgreSQL
                    // inside the still-uncommitted transaction.
                    assertDatabaseStatus(
                            challenge,
                            OtpChallengeStatus.CONSUMED
                    );

                    assertThat(userAccountRepository.existsByLoginId(
                            protectedLoginId
                    )).isTrue();

                    throw new IllegalStateException(
                            "Simulated protected operation failure"
                    );
                })
        )
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Simulated protected operation failure");

        assertUnchanged(challenge);

        assertThat(userAccountRepository.existsByLoginId(
                protectedLoginId
        )).isFalse();

        // The rolled-back challenge remains usable.
        inTransaction(() -> {
            consumer.consumeBoundOperation(
                    owner.getId(),
                    challenge.getChallengeReference(),
                    OtpPurpose.UPI_TRANSFER,
                    FINGERPRINT,
                    IDEMPOTENCY_KEY
            );

            persistProtectedWrite(protectedLoginId);
        });

        assertConsumed(challenge);

        assertThat(userAccountRepository.existsByLoginId(
                protectedLoginId
        )).isTrue();
    }

    @Test
    void restoresRegistrationContextWhenCompletionRollsBack() {
        OtpChallenge challenge = seedVerified(
                null,
                OtpPurpose.REGISTER_CUSTOMER,
                FINGERPRINT,
                IDEMPOTENCY_KEY
        );

        String protectedLoginId = newProtectedLoginId();

        Map<String, Object> originalContext =
                challenge.getContextPayload();

        assertThat(originalContext).isNotEmpty();

        assertThatThrownBy(() ->
                inTransaction(() -> {
                    consumer.consumeBoundRegistration(
                            challenge.getChallengeReference(),
                            FINGERPRINT,
                            IDEMPOTENCY_KEY
                    );

                    assertDatabaseStatus(
                            challenge,
                            OtpChallengeStatus.CONSUMED
                    );

                    assertThat(reload(challenge).getContextPayload())
                            .isNull();

                    persistProtectedWrite(protectedLoginId);

                    throw new IllegalStateException(
                            "Simulated registration failure"
                    );
                })
        )
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Simulated registration failure");

        assertUnchanged(challenge);

        assertThat(reload(challenge).getContextPayload())
                .isEqualTo(originalContext);

        assertThat(userAccountRepository.existsByLoginId(
                protectedLoginId
        )).isFalse();
    }

    @Test
    void caughtConsumptionRejectionStillPreventsCommit() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seedVerified(
                owner,
                OtpPurpose.UPI_TRANSFER,
                FINGERPRINT,
                IDEMPOTENCY_KEY
        );

        String protectedLoginId = newProtectedLoginId();

        assertThatThrownBy(() ->
                inTransaction(() -> {
                    persistProtectedWrite(protectedLoginId);

                    // Simulate a caller catching the rejection and
                    // incorrectly attempting to commit anyway.
                    assertThatThrownBy(() ->
                            consumer.consumeBoundOperation(
                                    owner.getId(),
                                    challenge.getChallengeReference(),
                                    OtpPurpose.UPI_TRANSFER,
                                    "incorrect-fingerprint",
                                    IDEMPOTENCY_KEY
                            )
                    ).isInstanceOfSatisfying(
                            OtpChallengeConsumer
                                    .ConsumptionRejectedException.class,
                            exception -> assertThat(exception.reason())
                                    .isEqualTo(
                                            OtpChallengeConsumer
                                                    .Rejection.BINDING_MISMATCH
                                    )
                    );
                })
        ).isInstanceOf(UnexpectedRollbackException.class);

        assertUnchanged(challenge);

        assertThat(userAccountRepository.existsByLoginId(
                protectedLoginId
        )).isFalse();
    }

    // Test helpers

    private void inTransaction(Runnable operation) {
        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        transaction.executeWithoutResult(
                status -> operation.run()
        );
    }

    private void assertRejected(
            OtpChallengeConsumer.Rejection expected,
            Runnable operation
    ) {
        assertThatThrownBy(() -> inTransaction(operation))
                .isInstanceOfSatisfying(
                        OtpChallengeConsumer.ConsumptionRejectedException.class,
                        exception -> assertThat(exception.reason())
                                .isEqualTo(expected)
                );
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

    private OtpChallenge seedVerified(
            UserAccount owner,
            OtpPurpose purpose,
            String fingerprint,
            String idempotencyKey
    ) {
        return seed(
                owner,
                purpose,
                OtpChallengeStatus.VERIFIED,
                NOW.plusSeconds(60),
                fingerprint,
                idempotencyKey
        );
    }

    private OtpChallenge seed(
            UserAccount owner,
            OtpPurpose purpose,
            OtpChallengeStatus status,
            Instant deadline,
            String fingerprint,
            String idempotencyKey
    ) {
        boolean registration =
                purpose == OtpPurpose.REGISTER_CUSTOMER;

        Map<String, Object> context = registration
                ? Map.of(
                "loginId", "pending-customer",
                "passwordHash", "test-password-hash"
        )
                : purpose == OtpPurpose.LOGIN ? LoginChallengeState.context(owner) : null;

        if (purpose == OtpPurpose.CUSTOMER_PHONE_NUMBER_CHANGE) {
            context = Map.of("userAccountId", owner.getId().toString(), "authRevision", Long.toString(owner.getAuthRevision()),
                    "generation", "a".repeat(64) + ":");
        }

        String targetEmail =
                owner == null && !registration
                        ? null
                        : EMAIL;

        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                owner,
                purpose,
                targetEmail,
                context,
                "a".repeat(64),
                fingerprint,
                idempotencyKey,
                status == OtpChallengeStatus.PENDING
                        ? deadline
                        : NOW.plusSeconds(300),
                NOW.minusSeconds(60)
        );

        if (status != OtpChallengeStatus.PENDING) {
            challenge.markVerified(
                    NOW.minusSeconds(20),
                    deadline
            );
        }

        if (status == OtpChallengeStatus.CONSUMED) {
            challenge.markConsumed(
                    NOW.minusSeconds(10)
            );
        }

        return repository.saveAndFlush(challenge);
    }

    private OtpChallenge reload(OtpChallenge challenge) {
        return repository.findByChallengeReference(
                challenge.getChallengeReference()
        ).orElseThrow();
    }

    private void assertConsumed(OtpChallenge original) {
        OtpChallenge stored = reload(original);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.CONSUMED);

        assertThat(stored.getConsumedAt())
                .isEqualTo(NOW);

        assertThat(stored.getUpdatedAt())
                .isEqualTo(NOW);

        assertThat(stored.getVerifiedAt())
                .isEqualTo(original.getVerifiedAt());

        assertThat(stored.getExpiresAt())
                .isEqualTo(original.getExpiresAt());

        assertThat(stored.getAttemptCount())
                .isEqualTo(original.getAttemptCount());

        assertThat(stored.getCodeHash())
                .isEqualTo(original.getCodeHash());

        assertThat(stored.getRequestFingerprint())
                .isEqualTo(original.getRequestFingerprint());

        assertThat(stored.getIdempotencyKey())
                .isEqualTo(original.getIdempotencyKey());
    }

    private void assertUnchanged(OtpChallenge original) {
        OtpChallenge stored = reload(original);

        assertThat(stored.getStatus())
                .isEqualTo(original.getStatus());

        assertThat(stored.getConsumedAt())
                .isEqualTo(original.getConsumedAt());

        assertThat(stored.getVerifiedAt())
                .isEqualTo(original.getVerifiedAt());

        assertThat(stored.getUpdatedAt())
                .isEqualTo(original.getUpdatedAt());

        assertThat(stored.getExpiresAt())
                .isEqualTo(original.getExpiresAt());

        assertThat(stored.getAttemptCount())
                .isEqualTo(original.getAttemptCount());

        assertThat(stored.getContextPayload())
                .isEqualTo(original.getContextPayload());

        assertThat(stored.getRequestFingerprint())
                .isEqualTo(original.getRequestFingerprint());

        assertThat(stored.getIdempotencyKey())
                .isEqualTo(original.getIdempotencyKey());

        assertThat(stored.getCodeHash())
                .isEqualTo(original.getCodeHash());
    }

    private String newProtectedLoginId() {
        return "otp-protected-" + UUID.randomUUID();
    }

    private void persistProtectedWrite(String loginId) {
        userAccountRepository.saveAndFlush(
                UserAccount.create(
                        loginId,
                        "test-protected-password-hash",
                        UserRole.CUSTOMER,
                        NOW
                )
        );
    }

    private void assertDatabaseStatus(
            OtpChallenge challenge,
            OtpChallengeStatus expectedStatus
    ) {
        String status = jdbcClient.sql("""
            SELECT status
            FROM otp_challenge
            WHERE challenge_reference = :reference
            """)
                .param(
                        "reference",
                        challenge.getChallengeReference()
                )
                .query(String.class)
                .single();

        assertThat(status).isEqualTo(expectedStatus.name());
    }

    private boolean attemptBoundConsumption(
            UserAccount owner,
            OtpChallenge challenge,
            String protectedLoginId
    ) {
        try {
            inTransaction(() -> {
                consumer.consumeBoundOperation(
                        owner.getId(),
                        challenge.getChallengeReference(),
                        OtpPurpose.UPI_TRANSFER,
                        FINGERPRINT,
                        IDEMPOTENCY_KEY
                );

                persistProtectedWrite(protectedLoginId);
            });

            return true;

        } catch (
                OtpChallengeConsumer
                        .ConsumptionRejectedException exception
        ) {
            assertThat(exception.reason())
                    .isEqualTo(
                            OtpChallengeConsumer
                                    .Rejection.ALREADY_CONSUMED
                    );

            return false;
        }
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

        try {
            Future<?> holder = executor.submit(() ->
                    inTransaction(() -> {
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

    private static void awaitFuture(Future<?> future) {
        try {
            future.get(15, TimeUnit.SECONDS);

        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();

            throw new AssertionError(
                    "Concurrent operation interrupted",
                    exception
            );

        } catch (Exception exception) {
            throw new AssertionError(
                    "Concurrent operation failed",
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
                    ZoneOffset.UTC
            );
        }
    }

    static final class AdjustableClock extends Clock {

        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        AdjustableClock(
                AtomicReference<Instant> current,
                ZoneId zone
        ) {
            this.current = current;
            this.zone = zone;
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
            return new AdjustableClock(current, zone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}