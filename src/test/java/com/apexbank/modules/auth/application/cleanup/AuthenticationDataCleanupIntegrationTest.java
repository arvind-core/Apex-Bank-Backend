package com.apexbank.modules.auth.application.cleanup;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.amazonaws.services.lambda.runtime.Context;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.infrastructure.scheduling.ScheduledJobsHandler;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.cleanup.AuthenticationCleanupScheduleStore;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.recovery.RecoveredLoginIdDeliveryRepository;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "apexbank.auth.cleanup-enabled=true")
@Import({TestcontainersConfiguration.class, AuthenticationDataCleanupIntegrationTest.FixedTime.class})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuthenticationDataCleanupIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-12-01T10:15:30.123456Z");
    private static final Instant FIRST_SLOT = Instant.parse("2026-11-30T22:30:00Z");
    private static final LocalDate FIRST_DATE = LocalDate.of(2026, 12, 1);
    private static final String KEY = "disposable-test-key";
    private static final String ACTION = "TEST_OPERATION";
    private static final RequestFingerprint FINGERPRINT = RequestFingerprint.builder("CLEANUP_TEST:v1")
            .text("operation", ACTION).build();

    @Autowired AuthenticationDataCleanup cleanup;
    @Autowired ConfigurableApplicationContext application;
    @Autowired AuthenticationCleanupScheduleStore schedule;
    @Autowired BankConfigurationService configuration;
    @Autowired IdempotencyService idempotency;
    @Autowired AuditRecorder audit;
    @Autowired OtpChallengeRepository challenges;
    @Autowired RecoveredLoginIdDeliveryRepository deliveries;
    @Autowired UserAccountRepository accounts;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcClient jdbc;

    @AfterEach
    void clearDisposableFixtures() {
        jdbc.sql("DELETE FROM recovered_login_id_delivery").update();
        jdbc.sql("DELETE FROM otp_challenge").update();
        jdbc.sql("DELETE FROM idempotency_record").update();
        jdbc.sql("DELETE FROM bank_configuration WHERE id = 1").update();
        jdbc.sql("""
                UPDATE authentication_cleanup_schedule
                SET last_completed_slot = NULL, active_slot = NULL, active_cutoff = NULL WHERE id = 1
                """).update();
    }

    @Test
    void expiresAtTheStoredDeadlineAndPreservesAuditAndLiveData() {
        Instant earlier = NOW.minus(1, ChronoUnit.MICROS);
        Instant later = NOW.plus(1, ChronoUnit.MICROS);
        var owner = customer();
        var abandoned = challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.PENDING, earlier);
        var exact = challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.VERIFIED, NOW);
        var synthetic = challenge(OtpPurpose.FORGOT_PASSWORD, null, OtpChallengeStatus.PENDING, NOW);
        var live = challenge(OtpPurpose.CHANGE_PASSWORD, owner, OtpChallengeStatus.VERIFIED, later);
        var expiredDelivery = intent(owner, earlier, NOW);
        var liveDelivery = intent(owner, NOW, later);
        UUID expiredRecord = idempotencyRecord(owner, NOW, true);
        UUID liveRecord = idempotencyRecord(customer(), later, true);
        UUID abandonedRecord = idempotencyRecord(customer(), earlier, false);
        inTransaction(() -> audit.recordSystemEvent("OTP_CHALLENGE_ISSUED", "OTP_CHALLENGE",
                abandoned.getId().toString()));

        assertThat(cleanup.runBatch(100)).isEqualTo(new AuthenticationDataCleanup.Result(4, 2, 1, 0));
        for (var removed : java.util.List.of(abandoned, exact, synthetic, expiredDelivery)) {
            assertThat(challenges.existsById(removed.getId())).isFalse();
        }
        assertThat(challenges.existsById(live.getId())).isTrue();
        assertThat(challenges.existsById(liveDelivery.getId())).isTrue();
        assertThat(deliveryCount()).isOne();
        assertThat(recordExists(expiredRecord)).isFalse();
        assertThat(recordExists(abandonedRecord)).isFalse();
        assertThat(recordExists(liveRecord)).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :id")
                .param("id", abandoned.getId().toString()).query(Long.class).single()).isOne();
        assertThat(cleanup.runBatch(100)).isEqualTo(new AuthenticationDataCleanup.Result(0, 0, 0, 0));
    }

    @Test
    void limitsEachStoreAndFinishesOnSubsequentInvocations() {
        for (int index = 0; index < 5; index++) {
            var owner = customer();
            Instant expiry = NOW.minusSeconds(10L - index);
            intent(owner, expiry, expiry);
            idempotencyRecord(owner, expiry, true);
        }

        assertThat(cleanup.runBatch(2)).isEqualTo(new AuthenticationDataCleanup.Result(2, 2, 2, 0));
        assertThat(cleanup.runBatch(2)).isEqualTo(new AuthenticationDataCleanup.Result(2, 2, 2, 0));
        assertThat(cleanup.runBatch(2)).isEqualTo(new AuthenticationDataCleanup.Result(1, 1, 1, 0));
        assertThat(cleanup.runBatch(2)).isEqualTo(new AuthenticationDataCleanup.Result(0, 0, 0, 0));
        assertThatThrownBy(() -> cleanup.runBatch(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cleanup.runBatch(101)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inTransaction(() -> cleanup.runBatch(1)))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void skipsLockedRowsAndParentsOfLockedIntents(boolean useSchedule) throws Exception {
        if (useSchedule) {
            configureSchedule(4, 1);
        }
        var owner = customer();
        UUID lockedChallenge = challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.PENDING, NOW).getId();
        UUID lockedIntent = intent(owner, NOW, NOW).getId();
        UUID lockedRecord = idempotencyRecord(owner, NOW, true);
        var unlockedOwner = customer();
        intent(unlockedOwner, NOW, NOW);
        idempotencyRecord(unlockedOwner, NOW, true);
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(2)) {
            var foreground = executor.submit(() -> inTransaction(() -> {
                jdbc.sql("SELECT id FROM idempotency_record WHERE id = :id FOR UPDATE")
                        .param("id", lockedRecord).query(UUID.class).single();
                jdbc.sql("SELECT challenge_id FROM recovered_login_id_delivery WHERE challenge_id = :id FOR UPDATE")
                        .param("id", lockedIntent).query(UUID.class).single();
                jdbc.sql("SELECT id FROM otp_challenge WHERE id = :id FOR UPDATE")
                        .param("id", lockedChallenge).query(UUID.class).single();
                locked.countDown();
                await(release);
            }));
            try {
                await(locked);
                var background = executor.submit(() -> useSchedule
                        ? runner(NOW).runDueBatch().orElseThrow() : cleanup.runBatch(5));
                assertThat(background.get(5, TimeUnit.SECONDS)).isEqualTo(new AuthenticationDataCleanup.Result(1, 1, 1, 0));
                assertThat(challenges.existsById(lockedChallenge)).isTrue();
                assertThat(challenges.existsById(lockedIntent)).isTrue();
                assertThat(recordExists(lockedRecord)).isTrue();
            } finally {
                release.countDown();
            }
            foreground.get(5, TimeUnit.SECONDS);
        }

        if (useSchedule) {
            assertThat(runner(NOW).runDueBatch()).isEmpty();
            assertThat(runner(NOW.plus(Duration.ofDays(1))).runDueBatch())
                    .contains(new AuthenticationDataCleanup.Result(2, 1, 1, 0));
        } else {
            assertThat(cleanup.runBatch(5)).isEqualTo(new AuthenticationDataCleanup.Result(2, 1, 1, 0));
        }
    }

    @Test
    void scheduledFirstUseWaitsForTheExactIndiaSlotAndNeverReopensIt() {
        configureSchedule(4, 1);
        var expired = challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.PENDING, FIRST_SLOT);
        var live = challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.PENDING, FIRST_SLOT.plusNanos(1_000));
        assertThat(runner(FIRST_SLOT.minusNanos(1)).runDueBatch()).isEmpty();
        assertThat(completedSlot()).isNull();
        WakeFixture.dispatchDue(transactions, jdbc, Clock.fixed(FIRST_SLOT, ZoneOffset.UTC),
                "AUTHENTICATION_CLEANUP",
                () -> assertThat(runner(FIRST_SLOT).runDueBatch()).contains(new AuthenticationDataCleanup.Result(1, 0, 0, 0)));
        assertThat(completedSlot()).isEqualTo(FIRST_DATE);
        assertThat(challenges.existsById(expired.getId())).isFalse();
        assertThat(challenges.existsById(live.getId())).isTrue();
        assertThat(runner(FIRST_SLOT.plusSeconds(10)).runDueBatch()).isEmpty();
        configureSchedule(0, 1);
        assertThat(runner(FIRST_SLOT.minusSeconds(60)).runDueBatch()).isEmpty();
        assertThat(completedSlot()).isEqualTo(FIRST_DATE);
    }

    @Test
    void scheduledCatchUpClaimsOnlyTheLatestPeriodicSlotAndUsesTheActualCutoff() {
        configureSchedule(4, 3);
        assertThat(runner(NOW).runDueBatch()).isPresent();
        assertThat(completedSlot()).isEqualTo(FIRST_DATE);
        assertThat(runner(FIRST_SLOT.plus(Duration.ofDays(3)).minusNanos(1)).runDueBatch()).isEmpty();
        Instant late = NOW.plus(Duration.ofDays(10));
        var pending = challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.PENDING, late);
        assertThat(runner(late).runDueBatch()).contains(new AuthenticationDataCleanup.Result(1, 0, 0, 0));
        assertThat(completedSlot()).isEqualTo(FIRST_DATE.plusDays(9));
        assertThat(challenges.existsById(pending.getId())).isFalse();
        assertThat(runner(late).runDueBatch()).isEmpty();
        assertThat(runner(NOW.plus(Duration.ofDays(7))).runDueBatch()).isEmpty();
        assertThat(runner(FIRST_SLOT.plus(Duration.ofDays(12))).runDueBatch()).isPresent();
        assertThat(completedSlot()).isEqualTo(FIRST_DATE.plusDays(12));
    }

    @ParameterizedTest
    @ValueSource(ints = {99, 101})
    void scheduledPassResumesAfterRunnerRestartWithFrozenCutoffAndLatestPolicyForNextPass(int challengeCount) {
        configureSchedule(4, 1);
        for (int index = 0; index < challengeCount; index++) {
            challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.PENDING, NOW);
        }
        var expiredIntent = intent(customer(), NOW, NOW);
        var liveIntent = intent(customer(), NOW, NOW.plusSeconds(60));
        UUID expiredReceipt = idempotencyRecord(customer(), NOW, true);
        UUID paymentReceipt = idempotencyRecord(customer(), NOW.plus(Duration.ofDays(30)), true);
        jdbc.sql("UPDATE idempotency_record SET operation_type = 'IMMEDIATE_TRANSFER' WHERE id = :id")
                .param("id", paymentReceipt).update();
        var live = challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.PENDING, NOW.plusNanos(1_000));
        Instant tick = NOW.plusNanos(999);
        assertThat(runner(tick).runDueBatch()).contains(new AuthenticationDataCleanup.Result(100, 1, 1, 0));
        assertThat(completedSlot()).isNull();
        assertThat(jdbc.sql("SELECT active_slot FROM authentication_cleanup_schedule").query(LocalDate.class).single())
                .isEqualTo(FIRST_DATE);
        assertThat(jdbc.sql("SELECT active_cutoff FROM authentication_cleanup_schedule")
                .query(OffsetDateTime.class).single().toInstant()).isEqualTo(NOW);
        assertThat(recordExists(expiredReceipt)).isFalse();
        assertThat(recordExists(paymentReceipt)).isTrue();
        configureSchedule(12, 3);
        Instant later = NOW.plus(Duration.ofDays(1));
        assertThat(runner(later).runDueBatch())
                .contains(new AuthenticationDataCleanup.Result(challengeCount + 1 - 100, 0, 0, 0));
        assertThat(completedSlot()).isEqualTo(FIRST_DATE);
        assertThat(challenges.existsById(expiredIntent.getId())).isFalse();
        assertThat(challenges.existsById(liveIntent.getId())).isTrue();
        assertThat(challenges.existsById(live.getId())).isTrue();
        assertThat(runner(later).runDueBatch()).isEmpty();
        Instant next = Instant.parse("2026-12-04T06:30:00Z");
        assertThat(runner(next.minusNanos(1)).runDueBatch()).isEmpty();
        assertThat(runner(next).runDueBatch()).contains(new AuthenticationDataCleanup.Result(2, 0, 1, 0));
        assertThat(recordExists(paymentReceipt)).isTrue();
    }

    @Test
    void scheduledTicksSkipTheLockedSingletonAndCompleteOnlyOnce() throws Exception {
        configureSchedule(4, 1);
        var runner = runner(NOW);
        var expired = challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.PENDING, NOW);
        try (var executor = Executors.newFixedThreadPool(2)) {
            inTransaction(() -> {
                assertThat(schedule.tryLock()).isPresent();
                var contender = executor.submit(runner::runDueBatch);
                try {
                    assertThat(contender.get(4, TimeUnit.SECONDS)).isEmpty();
                } catch (Exception failure) {
                    throw new AssertionError("Scheduled tick waited on the singleton lock", failure);
                }
            });
            var start = new CountDownLatch(1);
            var first = executor.submit(() -> {
                await(start);
                return runner.runDueBatch();
            });
            var second = executor.submit(() -> {
                await(start);
                return runner.runDueBatch();
            });
            start.countDown();
            assertThat(List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(Optional.of(new AuthenticationDataCleanup.Result(1, 0, 0, 0)), Optional.empty());
        }
        assertThat(completedSlot()).isEqualTo(FIRST_DATE);
        assertThat(challenges.existsById(expired.getId())).isFalse();
        assertThat(runner.runDueBatch()).isEmpty();
        assertThatThrownBy(() -> inTransaction(runner::runDueBatch)).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void scheduledFailureToAdvanceProgressRollsBackTheDeletesAndAllowsRetry() {
        configureSchedule(4, 1);
        var owner = customer();
        var row = intent(owner, NOW, NOW);
        UUID record = idempotencyRecord(owner, NOW, true);
        jdbc.sql("""
                ALTER TABLE authentication_cleanup_schedule ADD CONSTRAINT fixture_reject_completion
                CHECK (last_completed_slot IS NULL)
                """).update();
        try {
            assertThatThrownBy(() -> runner(NOW).runDueBatch()).isInstanceOf(DataAccessException.class);
            assertThat(challenges.existsById(row.getId())).isTrue();
            assertThat(deliveryCount()).isOne();
            assertThat(recordExists(record)).isTrue();
            assertThat(completedSlot()).isNull();
        } finally {
            jdbc.sql("ALTER TABLE authentication_cleanup_schedule DROP CONSTRAINT fixture_reject_completion").update();
        }
        assertThat(runner(NOW).runDueBatch()).contains(new AuthenticationDataCleanup.Result(1, 1, 1, 0));
        assertThat(completedSlot()).isEqualTo(FIRST_DATE);
    }

    @Test
    void scheduledTicksFailClosedUntilConfigurationAndActivationPermitCleanup() {
        var expired = challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.PENDING, NOW);
        assertThat(runner(NOW).runDueBatch()).isEmpty();
        configureSchedule(4, 1);
        assertThat(runner(NOW, "test", "prod").runDueBatch()).isEmpty();
        assertThat(runner(NOW, "dev").runDueBatch()).isEmpty();
        assertThat(completedSlot()).isNull();
        assertThat(challenges.existsById(expired.getId())).isTrue();
        assertThat(runner(NOW, "local").runDueBatch()).contains(new AuthenticationDataCleanup.Result(1, 0, 0, 0));
    }

    @Test
    void wireTickRechecksBudgetAndBatchesAndPropagatesRetryableDatabaseFailure() throws Exception {
        configureSchedule(4, 1);
        for (int index = 0; index < 101; index++) {
            challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.PENDING, NOW);
        }
        var handler = new ScheduledJobsHandler();
        ReflectionTestUtils.setField(handler, "applicationContext", application);
        var context = mock(Context.class);
        when(context.getRemainingTimeInMillis()).thenReturn(18_000, 15_000, 14_999);
        assertThat(wireTick(handler, context)).isEqualTo("null");
        assertThat(challenges.count()).isEqualTo(101);
        assertThat(completedSlot()).isNull();
        assertThat(jdbc.sql("SELECT active_slot IS NULL FROM authentication_cleanup_schedule")
                .query(Boolean.class).single()).isTrue();

        when(context.getRemainingTimeInMillis()).thenReturn(15_000);
        assertThat(wireTick(handler, context)).isEqualTo("null");
        assertThat(challenges.count()).isOne();
        assertThat(completedSlot()).isNull();
        jdbc.sql("""
                ALTER TABLE authentication_cleanup_schedule ADD CONSTRAINT fixture_reject_wire_completion
                CHECK (last_completed_slot IS NULL)
                """).update();
        try {
            assertThatThrownBy(() -> wireTick(handler, context)).isInstanceOf(DataAccessException.class);
            assertThat(challenges.count()).isOne();
            assertThat(jdbc.sql("SELECT active_slot FROM authentication_cleanup_schedule")
                    .query(LocalDate.class).single()).isEqualTo(FIRST_DATE);
            assertThat(completedSlot()).isNull();
        } finally {
            jdbc.sql("ALTER TABLE authentication_cleanup_schedule DROP CONSTRAINT fixture_reject_wire_completion").update();
        }
        assertThat(wireTick(handler, context)).isEqualTo("null");
        assertThat(challenges.count()).isZero();
        assertThat(completedSlot()).isEqualTo(FIRST_DATE);
        challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.PENDING, NOW);
        assertThat(wireTick(handler, context)).isEqualTo("null");
        assertThat(challenges.count()).isOne();
        assertThat(completedSlot()).isEqualTo(FIRST_DATE);
    }

    private static String wireTick(ScheduledJobsHandler handler, Context context) throws IOException {
        var output = new ByteArrayOutputStream();
        handler.handleRequest(new ByteArrayInputStream(
                "{\"type\":\"AUTHENTICATION_CLEANUP\"}".getBytes(StandardCharsets.UTF_8)), output, context);
        return output.toString(StandardCharsets.UTF_8);
    }

    @Test
    void invalidStoredPolicyPausesCleanupUntilCorrected() {
        configureSchedule(4, 1);
        var expired = challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.PENDING, NOW);
        jdbc.sql("ALTER TABLE bank_configuration DROP CONSTRAINT bank_configuration_authentication_cleanup_hour_ist_check")
                .update();
        try {
            configureSchedule(24, 1);
            assertThat(runner(NOW).runDueBatch()).isEmpty();
            assertThat(completedSlot()).isNull();
            assertThat(challenges.existsById(expired.getId())).isTrue();
        } finally {
            configureSchedule(4, 1);
            jdbc.sql("""
                    ALTER TABLE bank_configuration ADD CONSTRAINT bank_configuration_authentication_cleanup_hour_ist_check
                    CHECK (authentication_cleanup_hour_ist BETWEEN 0 AND 23)
                    """).update();
        }
        assertThat(runner(NOW).runDueBatch()).contains(new AuthenticationDataCleanup.Result(1, 0, 0, 0));
    }

    @Test
    void verificationHoldingTheChallengeLockCanExtendItsDeadline() throws Exception {
        var row = challenge(OtpPurpose.REGISTER_CUSTOMER, null, OtpChallengeStatus.PENDING, NOW);
        var verified = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var foreground = executor.submit(() -> inTransaction(() -> {
                var locked = challenges.findByChallengeReferenceForUpdate(row.getChallengeReference()).orElseThrow();
                locked.markVerified(NOW.minus(1, ChronoUnit.MICROS), NOW.plusSeconds(120));
                challenges.saveAndFlush(locked);
                verified.countDown();
                await(release);
            }));
            try {
                await(verified);
                assertThat(executor.submit(() -> cleanup.runBatch(10)).get(5, TimeUnit.SECONDS).otpChallenges())
                        .isZero();
            } finally {
                release.countDown();
            }
            foreground.get(5, TimeUnit.SECONDS);
        }

        assertThat(cleanup.runBatch(10).otpChallenges()).isZero();
        var retained = challenges.findById(row.getId()).orElseThrow();
        assertThat(retained.getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(retained.getExpiresAt()).isEqualTo(NOW.plusSeconds(120));
    }

    @Test
    void concurrentBatchesEachDeleteDisjointRows() throws Exception {
        for (int index = 0; index < 4; index++) {
            var owner = customer();
            intent(owner, NOW, NOW);
            idempotencyRecord(owner, NOW, true);
        }
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<AuthenticationDataCleanup.Result> batch = () -> {
                ready.countDown();
                await(start);
                return cleanup.runBatch(2);
            };
            var first = executor.submit(batch);
            var second = executor.submit(batch);
            await(ready);
            start.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(new AuthenticationDataCleanup.Result(2, 2, 2, 0));
            assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(new AuthenticationDataCleanup.Result(2, 2, 2, 0));
        }
        assertThat(cleanup.runBatch(2)).isEqualTo(new AuthenticationDataCleanup.Result(0, 0, 0, 0));
    }

    @Test
    void databaseFailureInTheLastStoreRollsBackAllDeletes() {
        var owner = customer();
        var row = intent(owner, NOW, NOW);
        UUID record = idempotencyRecord(owner, NOW, true);
        jdbc.sql("""
                CREATE FUNCTION fixture_reject_cleanup() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'fixture rejected cleanup'; END;
                $$
                """).update();
        jdbc.sql("""
                CREATE TRIGGER fixture_reject_cleanup BEFORE DELETE ON otp_challenge
                FOR EACH ROW EXECUTE FUNCTION fixture_reject_cleanup()
                """).update();
        try {
            assertThatThrownBy(() -> cleanup.runBatch(10)).isInstanceOf(DataAccessException.class);
            assertThat(challenges.existsById(row.getId())).isTrue();
            assertThat(deliveryCount()).isOne();
            assertThat(recordExists(record)).isTrue();
        } finally {
            jdbc.sql("DROP TRIGGER fixture_reject_cleanup ON otp_challenge").update();
            jdbc.sql("DROP FUNCTION fixture_reject_cleanup()").update();
        }
        assertThat(cleanup.runBatch(10)).isEqualTo(new AuthenticationDataCleanup.Result(1, 1, 1, 0));
    }

    @Test
    void retainedExpiredKeyFailsClosedUntilCleanupAllowsFreshOwnerScopedExecution() {
        var owner = customer();
        idempotencyRecord(owner, NOW, true);
        var scope = IdempotencyService.Scope.authenticated(owner.getId(), ACTION);
        assertThatThrownBy(() -> inTransaction(() -> idempotency.execute(scope, KEY, FINGERPRINT,
                Duration.ofMinutes(10), () -> { throw new AssertionError("Unexpected execution"); })))
                .isInstanceOfSatisfying(ApexBankException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("IDEMPOTENCY_CONFLICT"));

        assertThat(cleanup.runBatch(10).idempotencyRecords()).isOne();
        var result = new TransactionTemplate(transactions).execute(status -> idempotency.execute(scope, KEY, FINGERPRINT,
                Duration.ofMinutes(10), owner::getId));
        assertThat(result.replayed()).isFalse();
        assertThat(result.resultReference()).isEqualTo(owner.getId());
        assertThat(cleanup.runBatch(10).idempotencyRecords()).isZero();
    }

    private UserAccount customer() {
        return accounts.saveAndFlush(UserAccount.create("cleanup-" + UUID.randomUUID(), "synthetic-test-hash",
                UserRole.CUSTOMER, NOW.minusSeconds(60)));
    }

    private OtpChallenge challenge(OtpPurpose purpose, UserAccount owner, OtpChallengeStatus status, Instant expiry) {
        Instant created = expiry.minusSeconds(30);
        String email = owner == null && purpose != OtpPurpose.REGISTER_CUSTOMER ? null : "fixture@example.com";
        var row = OtpChallenge.create(UUID.randomUUID(), owner, purpose, email, Map.of("fixture", true),
                "synthetic-test-verifier", null, null, expiry, created);
        if (status != OtpChallengeStatus.PENDING) {
            row.markVerified(created.plusSeconds(1), expiry);
        }
        if (status == OtpChallengeStatus.CONSUMED) {
            row.markConsumed(created.plusSeconds(2));
        }
        return challenges.saveAndFlush(row);
    }

    private OtpChallenge intent(UserAccount owner, Instant challengeExpiry, Instant deliveryExpiry) {
        var row = challenge(OtpPurpose.FORGOT_USER_ID, owner, OtpChallengeStatus.CONSUMED, challengeExpiry);
        deliveries.insert(row.getId(), owner.getId(), owner.getAuthRevision(),
                row.getConsumedAt(), deliveryExpiry);
        return row;
    }

    private UUID idempotencyRecord(UserAccount owner, Instant expires, boolean completed) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO idempotency_record (
                    id, user_account_id, operation_type, idempotency_key_digest, request_fingerprint, status,
                    result_reference, created_at, updated_at, expires_at
                ) VALUES (:id, :owner, :operation, :key, :fingerprint, :status, CAST(:result AS uuid), :past, :past, :expires)
                """).param("id", id).param("owner", owner.getId()).param("operation", ACTION)
                .param("key", IdempotencyService.digestKey(KEY)).param("fingerprint", FINGERPRINT.digest())
                .param("status", completed ? "COMPLETED" : "PROCESSING")
                .param("result", completed ? owner.getId() : null)
                .param("past", utc(expires.minusSeconds(30))).param("expires", utc(expires)).update();
        return id;
    }

    private boolean recordExists(UUID record) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM idempotency_record WHERE id = :id)")
                .param("id", record).query(Boolean.class).single();
    }

    private long deliveryCount() {
        return jdbc.sql("SELECT count(*) FROM recovered_login_id_delivery").query(Long.class).single();
    }

    private ScheduledAuthenticationCleanup runner(Instant now, String... profiles) {
        var environment = new MockEnvironment().withProperty("apexbank.auth.cleanup-enabled", "true");
        environment.setActiveProfiles(profiles.length == 0 ? new String[] {"test"} : profiles);
        return new ScheduledAuthenticationCleanup(Clock.fixed(now, ZoneOffset.UTC), environment, configuration,
                cleanup, schedule, jdbc, transactions);
    }

    private void configureSchedule(int hour, int interval) {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, created_at, updated_at,
                    authentication_cleanup_hour_ist, authentication_cleanup_interval_days)
                VALUES (1, 6, 300, 5, 120, 30, now(), now(), :hour, :interval)
                ON CONFLICT (id) DO UPDATE SET authentication_cleanup_hour_ist = :hour,
                    authentication_cleanup_interval_days = :interval
                """).param("hour", hour).param("interval", interval).update();
    }

    private LocalDate completedSlot() {
        return jdbc.sql("SELECT last_completed_slot FROM authentication_cleanup_schedule")
                .query((row, index) -> row.getObject(1, LocalDate.class)).optional().orElse(null);
    }

    private void inTransaction(Runnable work) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> work.run());
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for the database fixture", interrupted);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedTime {
        @Bean
        @Primary
        Clock cleanupClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}
