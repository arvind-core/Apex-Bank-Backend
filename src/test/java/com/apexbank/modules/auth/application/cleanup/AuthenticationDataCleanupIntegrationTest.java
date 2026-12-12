package com.apexbank.modules.auth.application.cleanup;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.recovery.RecoveredLoginIdDeliveryRepository;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Import({TestcontainersConfiguration.class, AuthenticationDataCleanupIntegrationTest.FixedTime.class})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuthenticationDataCleanupIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-12-01T10:15:30.123456Z");
    private static final String KEY = "disposable-test-key";
    private static final String ACTION = "TEST_OPERATION";
    private static final RequestFingerprint FINGERPRINT = RequestFingerprint.builder("CLEANUP_TEST:v1")
            .text("operation", ACTION).build();

    @Autowired AuthenticationDataCleanup cleanup;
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

    @Test
    void skipsLockedRowsAndParentsOfLockedIntents() throws Exception {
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
                var background = executor.submit(() -> cleanup.runBatch(5));
                assertThat(background.get(5, TimeUnit.SECONDS)).isEqualTo(new AuthenticationDataCleanup.Result(1, 1, 1, 0));
                assertThat(challenges.existsById(lockedChallenge)).isTrue();
                assertThat(challenges.existsById(lockedIntent)).isTrue();
                assertThat(recordExists(lockedRecord)).isTrue();
            } finally {
                release.countDown();
            }
            foreground.get(5, TimeUnit.SECONDS);
        }

        assertThat(cleanup.runBatch(5)).isEqualTo(new AuthenticationDataCleanup.Result(2, 1, 1, 0));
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
