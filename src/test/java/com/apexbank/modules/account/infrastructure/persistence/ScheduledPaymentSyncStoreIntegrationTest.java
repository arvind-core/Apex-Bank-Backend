package com.apexbank.modules.account.infrastructure.persistence;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.apexbank.TestcontainersConfiguration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore.DesiredState.ABSENT;
import static com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore.DesiredState.PRESENT;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class ScheduledPaymentSyncStoreIntegrationTest {
    @Autowired private ScheduledPaymentSyncStore store;
    @Autowired private JdbcClient jdbc;
    @Autowired private PlatformTransactionManager transactions;

    @AfterEach
    void clearFixtures() {
        jdbc.sql("DELETE FROM scheduled_payment_sync").update();
    }

    @Test
    void demandRecoveryRetainsFinalAbsenceCheckAndDoesNotReclaimDuplicate() {
        var observed = jdbc.sql("SELECT clock_timestamp()").query(java.time.OffsetDateTime.class).single();
        var clock = java.time.Clock.fixed(observed.toInstant().plusSeconds(30), java.time.ZoneOffset.UTC);
        try (var queue = new WakeFixture(transactions, jdbc, clock, () -> {}, job -> {
            assertThat(job).isEqualTo("SCHEDULED_PAYMENT_RECOVERY");
            assertThat(store.markSynchronized(store.claimNext(ABSENT).orElseThrow())).isTrue();
        }, "SCHEDULED_PAYMENT_RECOVERY")) {
            var id = new TransactionTemplate(transactions).execute(tx -> insert("ABSENT", 3600));
            assertThat(queue.messages).hasSize(1);
            var first = queue.messages.getFirst();
            queue.deliver(first, 150_000);
            queue.deliver(first, 150_000);
            assertThat(queue.messages).hasSize(1);
            var deadline = jdbc.sql("SELECT execution_deadline FROM scheduled_payment_sync WHERE scheduled_payment_id=:id")
                    .param("id", id).query(java.time.OffsetDateTime.class).single().toInstant();
            assertThat(queue.messages.getFirst().due()).isEqualTo(deadline.plusSeconds(900));
        }
    }

    @Test
    void concurrentWorkersClaimDistinctRowsAndSkipAnUncommittedLock() throws Exception {
        UUID locked = insert("PRESENT", 3600);
        UUID first = insert("PRESENT", 3600);
        UUID second = insert("PRESENT", 3600);
        try (var executor = Executors.newFixedThreadPool(2)) {
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("SELECT scheduled_payment_id FROM scheduled_payment_sync WHERE scheduled_payment_id = :id FOR UPDATE")
                        .param("id", locked).query(UUID.class).single();
                assertThat(store.claimPayment(locked)).isEmpty();
            });
            var a = executor.submit(() -> store.claimNext(PRESENT).orElseThrow().paymentId());
            var b = executor.submit(() -> store.claimNext(PRESENT).orElseThrow().paymentId());
            assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                    .doesNotHaveDuplicates().isSubsetOf(locked, first, second);
        }
    }

    @Test
    void expiredLeaseCanBeReclaimedAndBothStaleOutcomesAreFenced() {
        UUID id = insert("PRESENT", 3600);
        var original = store.claimPayment(id).orElseThrow();
        assertThat(store.claimPayment(id)).isEmpty();
        assertThat(store.canSynchronize(original)).isTrue();
        jdbc.sql("UPDATE scheduled_payment_sync SET lease_until = now() WHERE scheduled_payment_id = :id")
                .param("id", id).update();
        assertThat(store.canSynchronize(original)).isFalse();

        var replacement = store.claimPayment(id).orElseThrow();
        assertThat(replacement.revision()).isEqualTo(original.revision());
        assertThat(replacement.leaseToken()).isNotEqualTo(original.leaseToken());
        assertThat(replacement.attemptCount()).isEqualTo(2);
        assertThat(store.markSynchronized(original)).isFalse();
        assertThat(store.markFailed(original, "AWS_SCHEDULER_REQUEST_FAILED", 5)).isFalse();
        store.release(original);
        assertThat(store.markSynchronized(replacement)).isTrue();
    }

    @Test
    void specificClaimsRespectEligibilityAndRetryBackoffPersists() {
        UUID due = insert("PRESENT", 0);
        UUID future = insert("PRESENT", 3600);
        UUID deletion = insert("ABSENT", -3600);
        assertThat(store.claimPayment(due)).isEmpty();
        assertThat(store.claimNext(ABSENT).orElseThrow().paymentId()).isEqualTo(deletion);
        var attempt = store.claimPayment(future).orElseThrow();
        assertThat(store.markFailed(attempt, "AWS_SCHEDULER_REQUEST_FAILED", 5)).isTrue();
        assertThat(store.claimNext(PRESENT)).isEmpty();
        assertThat(store.claimPayment(future)).isEmpty();
        assertThat(jdbc.sql("""
                SELECT last_error_code || ':' || extract(epoch FROM next_attempt_at - updated_at)::int
                FROM scheduled_payment_sync WHERE scheduled_payment_id = :id
                """).param("id", future).query(String.class).single()).startsWith("AWS_SCHEDULER_REQUEST_FAILED:");
        jdbc.sql("UPDATE scheduled_payment_sync SET next_attempt_at = now() WHERE scheduled_payment_id = :id")
                .param("id", future).update();
        assertThat(store.claimPayment(future).orElseThrow().attemptCount()).isEqualTo(2);
    }

    @Test
    void confirmsAbsenceAfterDeadlineAndRetainsItForSevenDays() {
        UUID recent = insert("ABSENT", -600);
        UUID recheck = insert("ABSENT", -1510);
        jdbc.sql("""
                UPDATE scheduled_payment_sync SET synchronized_at = execution_deadline + interval '14 minutes'
                WHERE scheduled_payment_id = :recheck
                """).param("recheck", recheck).update();
        jdbc.sql("""
                UPDATE scheduled_payment_sync SET synchronized_at = now()
                WHERE scheduled_payment_id = :recent
                """).param("recent", recent).update();
        assertThat(store.claimPayment(recent)).isEmpty();
        assertThat(store.removeSynchronizedBatch()).isZero();

        var claim = store.claimNext(ABSENT).orElseThrow();
        assertThat(claim.paymentId()).isEqualTo(recheck);
        assertThat(store.markSynchronized(claim)).isTrue();
        assertThat(store.claimPayment(recheck)).isEmpty();
        assertThat(store.removeSynchronizedBatch()).isZero();

        UUID retained = insert("ABSENT", -900_000);
        UUID removable = insert("ABSENT", -900_000);
        UUID awaitingFinalCheck = insert("ABSENT", -900_000);
        jdbc.sql("""
                UPDATE scheduled_payment_sync SET synchronized_at = CASE
                    WHEN scheduled_payment_id = :removable THEN now() - interval '7 days 1 minute'
                    WHEN scheduled_payment_id = :retained THEN now() - interval '6 days 23 hours 59 minutes'
                    ELSE execution_deadline + interval '14 minutes' END
                WHERE scheduled_payment_id IN (:retained, :removable, :awaiting)
                """).param("retained", retained).param("removable", removable).param("awaiting", awaitingFinalCheck).update();
        assertThat(store.removeSynchronizedBatch()).isEqualTo(1);
        assertThat(store.claimPayment(awaitingFinalCheck)).isPresent();
        assertThat(jdbc.sql("SELECT scheduled_payment_id FROM scheduled_payment_sync").query(UUID.class).list())
                .contains(retained, awaitingFinalCheck).doesNotContain(removable);
    }

    @Test
    void anEarlyDeleteWhoseResponseCrossesTheRecheckTimeStillRequiresAFinalDelete() {
        UUID id = insert("ABSENT", -1510);
        var first = store.claimPayment(id).orElseThrow();
        jdbc.sql("""
                UPDATE scheduled_payment_sync SET lease_until = clock_timestamp() + interval '30 seconds'
                WHERE scheduled_payment_id = :id
                """).param("id", id).update();

        assertThat(store.markSynchronized(first)).isTrue();
        var recheck = store.claimPayment(id).orElseThrow();
        assertThat(store.markSynchronized(recheck)).isTrue();
        assertThat(store.claimPayment(id)).isEmpty();
    }

    private UUID insert(String state, int secondsUntilScheduled) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO scheduled_payment_sync (scheduled_payment_id, scheduled_at, execution_deadline,
                    desired_state, next_attempt_at, created_at, updated_at)
                SELECT :id, scheduled, scheduled + interval '10 minutes', :state, now(), now(), now()
                FROM (SELECT statement_timestamp() + :lead * interval '1 second' AS scheduled) t
                """).param("id", id).param("state", state).param("lead", secondsUntilScheduled).update();
        return id;
    }
}
