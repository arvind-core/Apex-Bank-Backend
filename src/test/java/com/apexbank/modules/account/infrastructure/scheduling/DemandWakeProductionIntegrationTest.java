package com.apexbank.modules.account.infrastructure.scheduling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verifyNoInteractions;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.adminaudit.application.AuditExportWorker;
import com.apexbank.modules.adminaudit.infrastructure.persistence.AuditExportStore;
import com.apexbank.modules.audit.domain.AuditLog;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationCleanup;
import jakarta.persistence.EntityManager;
import com.apexbank.shared.scheduling.WakeRegistrationUnavailable;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "APEXBANK_PRODUCTION_ENABLED=true",
        "APEXBANK_PRODUCTION_JOBS=AUDIT_EXPORT,NOTIFICATION_CLEANUP",
        "APEXBANK_WAKE_ENABLED=true",
        "APEXBANK_WAKE_CONSUMER_ENABLED=true",
        "APEXBANK_WAKE_JOBS=AUDIT_EXPORT,NOTIFICATION_CLEANUP",
        "APEXBANK_WAKE_PRODUCERS=AUDIT_EXPORT,NOTIFICATION_CLEANUP",
        "APEXBANK_WAKE_QUEUE_ARN=arn:aws:sqs:ap-south-1:123456789012:wake-test",
        "APEXBANK_WAKE_REDRIVE_DLQ_ARN=arn:aws:sqs:ap-south-1:123456789012:wake-redrive-test",
        "APEXBANK_WAKE_SCHEDULER_DLQ_ARN=arn:aws:sqs:ap-south-1:123456789012:wake-scheduler-test",
        "APEXBANK_WAKE_ROLE_ARN=arn:aws:iam::123456789012:role/wake-test",
        "APEXBANK_WAKE_GROUP=wake-test",
        "AUDIT_EXPORT_WORKER_ENABLED=true",
        "NOTIFICATION_CLEANUP_ENABLED=true",
        "SMTP_HOST=smtp.example.invalid"
})
@ActiveProfiles("prod")
@TestPropertySource("/production-http-fixture.properties")
@Import({TestcontainersConfiguration.class, DemandWakeProductionIntegrationTest.ControlledTime.class})
class DemandWakeProductionIntegrationTest {
    private static final Instant START = Instant.parse("2026-12-30T19:30:00Z");
    @Autowired private JdbcClient jdbc;
    @Autowired private PostgreSQLContainer postgres;
    @Autowired private JpaTransactionManager manager;
    @Autowired private EntityManager entities;
    @Autowired private DemandWakes wakes;
    @Autowired private AuditExportStore exports;
    @Autowired private AuditExportWorker worker;
    @Autowired private NotificationCleanup notificationCleanup;
    @Autowired private AtomicReference<Instant> time;
    @MockitoBean(name = "wakeTransport", enforceOverride = true)
    private DemandWakes.Transport transport;

    private final List<Message> queue = new CopyOnWriteArrayList<>();

    @BeforeEach
    void captureQueue() {
        time.set(START);
        queue.clear();
        doAnswer(call -> {
            queue.add(new Message(call.getArgument(0), call.getArgument(1)));
            return null;
        }).when(transport).register(any(), any(), any());
    }

    @AfterEach
    void clearFixtureRows() {
        jdbc.sql("DELETE FROM audit_export").update();
        jdbc.sql("DELETE FROM notification").update();
        jdbc.sql("DELETE FROM user_account WHERE login_id LIKE 'wake-test-%'").update();
        jdbc.sql("UPDATE notification_cleanup_schedule SET last_completed_at=NULL").update();
        jdbc.sql("DELETE FROM worker_wake").update();
    }

    @Test
    void enabledInitializationLeavesNoProviderCallsOrDatabaseAccessAfterIdleTail() throws Exception {
        assertThat(manager.getTransactionExecutionListeners()).contains(wakes.listener);
        assertThat(jdbc.sql("SELECT count(*) FROM worker_wake").query(Long.class).single()).isZero();
        String statsUrl = postgres.getJdbcUrl().replace("/" + postgres.getDatabaseName(), "/postgres");
        try (var observer = DriverManager.getConnection(statsUrl, postgres.getUsername(), postgres.getPassword())) {
            // Observe from the administrative database so the check cannot refresh the application's pool.
            CompletableFuture.runAsync(() -> {}, CompletableFuture.delayedExecutor(65, TimeUnit.SECONDS)).get();
            var idle = activity(observer);
            assertThat(idle.connections()).isZero();
            CompletableFuture.runAsync(() -> {}, CompletableFuture.delayedExecutor(5, TimeUnit.SECONDS)).get();
            assertThat(activity(observer)).isEqualTo(idle);
        }
        verifyNoInteractions(transport);
    }

    private DatabaseActivity activity(Connection observer) throws SQLException {
        try (var query = observer.prepareStatement("""
                SELECT numbackends, xact_commit + xact_rollback FROM pg_stat_database WHERE datname=?
                """)) {
            query.setString(1, postgres.getDatabaseName());
            try (var result = query.executeQuery()) {
                assertThat(result.next()).isTrue();
                return new DatabaseActivity(result.getInt(1), result.getLong(2));
            }
        }
    }


    @Test
    void differentMicrosecondsCoalesceWhileInFlightDeliveryCannotPassTheVisibilityFence() throws Exception {
        var enteredTransport = new CountDownLatch(1);
        var letProducerCommit = new CountDownLatch(1);
        var secondWrite = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            doAnswer(call -> {
                queue.add(new Message(call.getArgument(0), call.getArgument(1)));
                enteredTransport.countDown();
                assertThat(letProducerCommit.await(5, TimeUnit.SECONDS)).isTrue();
                return null;
            }).when(transport).register(any(), any(), any());

            var first = threads.submit(() -> tx().executeWithoutResult(_ -> insertExport()));
            try {
                assertThat(enteredTransport.await(5, TimeUnit.SECONDS)).isTrue();
                var revision = queue.getFirst();
                assertThatThrownBy(() -> receive(revision)).hasMessage("Wake registration in progress");
                time.set(START.plusNanos(1_000));
                var second = threads.submit(() -> tx().executeWithoutResult(_ -> {
                    insertExport();
                    secondWrite.countDown();
                }));
                assertThat(secondWrite.await(5, TimeUnit.SECONDS)).isTrue();
                letProducerCommit.countDown();
                first.get(5, TimeUnit.SECONDS);
                second.get(5, TimeUnit.SECONDS);
                assertThat(queue).hasSize(1);
                receive(revision);
                receive(revision);
                assertThat(jdbc.sql("SELECT count(*) FROM audit_export WHERE status='READY'")
                        .query(Long.class).single()).isEqualTo(2);
                assertThat(queue).hasSize(2);
                assertThat(queue.getLast().due()).isAfter(time.get());
            } finally {
                letProducerCommit.countDown();
            }
        }
    }

    @Test
    void flushAfterSynchronizationAndRequiresNewAreCoveredWhileSavepointRollbackDoesNotArm() {
        var outer = tx();
        var inner = tx();
        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var template = new JdbcTemplate(manager.getDataSource());
        outer.executeWithoutResult(_ -> template.execute((ConnectionCallback<Void>) connection -> {
            var savepoint = connection.setSavepoint();
            insertExport();
            assertThat(jdbc.sql("SELECT current_setting('apex.changes')").query(String.class).single())
                    .contains("audit_export");
            connection.rollback(savepoint);
            connection.releaseSavepoint(savepoint);
            assertThat(jdbc.sql("SELECT coalesce(current_setting('apex.changes', true),'')")
                    .query(String.class).single()).isEmpty();
            return null;
        }));
        assertThat(queue).isEmpty();
        outer.executeWithoutResult(status -> {
            insertExport();
            inner.executeWithoutResult(_ -> insertExport());
            status.setRollbackOnly();
        });
        assertThat(queue).hasSize(1);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_export").query(Long.class).single()).isOne();
        receive(queue.getFirst());
        tx().executeWithoutResult(_ -> TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                        insertExport();
                    }
                }));
        assertThat(queue).hasSize(3);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_export").query(Long.class).single()).isEqualTo(2);
    }

    @Test
    void flushesOrmWritesAfterSpringSynchronizationsBeforeValidatingCoverage() {
        String entity = UUID.randomUUID().toString();
        tx().executeWithoutResult(_ -> TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                        entities.persist(AuditLog.createSystemEvent("SYNTHETIC_WAKE_TEST", "WORKER_TEST", entity, START));
                    }
                }));
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id=:entity")
                .param("entity", entity).query(Long.class).single()).isOne();
        assertThat(queue).isEmpty();
    }

    @Test
    void acceptedButUnconfirmedRevisionIsAnOrphanAndRepairPreviewLeavesTheDatabaseAlone() {
        doAnswer(call -> {
            queue.add(new Message(call.getArgument(0), call.getArgument(1)));
            throw new IllegalStateException("Synthetic confirmation loss");
        }).when(transport).register(any(), any(), any());

        assertThatThrownBy(() -> tx().executeWithoutResult(_ -> insertExport()))
                .isInstanceOf(WakeRegistrationUnavailable.class).hasNoCause();
        assertThat(jdbc.sql("SELECT count(*) FROM audit_export").query(Long.class).single()).isZero();
        receive(queue.getFirst());
        bypassInsert();
        assertThat(wakes.reconcile(WakeJob.AUDIT_EXPORT, false))
                .isEqualTo(new DemandWakes.RepairResult(true, false, 0, false));
        assertThat(jdbc.sql("SELECT count(*) FROM worker_wake").query(Long.class).single()).isZero();
        assertThatThrownBy(() -> wakes.reconcile(WakeJob.AUDIT_EXPORT, true))
                .isInstanceOf(WakeRegistrationUnavailable.class);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_export").query(Long.class).single()).isOne();
        assertThat(jdbc.sql("SELECT count(*) FROM worker_wake").query(Long.class).single()).isZero();
        captureQueue();
        assertThat(wakes.reconcile(WakeJob.AUDIT_EXPORT, true).registered()).isTrue();
        var lost = queue.getFirst();
        assertThat(wakes.reconcile(WakeJob.AUDIT_EXPORT, true).retired()).isOne();
        receive(lost);
        receive(queue.getLast());
        assertThat(jdbc.sql("SELECT status FROM audit_export").query(String.class).single()).isEqualTo("READY");
    }

    @Test
    void partialProviderAcceptanceCannotCommitEitherFamilyAndBothCanBeRegisteredAgain() {
        time.set(jdbc.sql("SELECT clock_timestamp()").query(java.time.OffsetDateTime.class).single().toInstant());
        doAnswer(call -> {
            queue.add(new Message(call.getArgument(0), call.getArgument(1)));
            if (queue.size() == 2) {
                throw new IllegalStateException("Synthetic timeout on second family");
            }
            return null;
        }).when(transport).register(any(), any(), any());

        assertThatThrownBy(() -> tx().executeWithoutResult(_ -> {
            insertExport();
            insertNotice(time.get().minusSeconds(1));
        })).isInstanceOf(WakeRegistrationUnavailable.class);
        assertThat(queue).hasSize(2);
        assertThat(jdbc.sql("SELECT count(*) FROM worker_wake").query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM audit_export").query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM notification").query(Long.class).single()).isZero();
        var orphans = List.copyOf(queue);
        for (var orphan : orphans) {
            wakes.receive(orphan.id(), () -> 150_000, _ -> {
                throw new AssertionError("Rolled-back wake dispatched");
            });
        }

        captureQueue();
        time.set(jdbc.sql("SELECT clock_timestamp()").query(java.time.OffsetDateTime.class).single().toInstant());
        tx().executeWithoutResult(_ -> {
            insertExport();
            insertNotice(time.get().minusSeconds(1));
            insertNotice(time.get().plusSeconds(172_800));
        });
        assertThat(queue).hasSize(2);
        receive(queue.getFirst());
        wakes.receive(queue.get(1).id(), () -> 150_000, event -> {
            assertThat(event.get("type")).isEqualTo("NOTIFICATION_CLEANUP");
            assertThat(notificationCleanup.runDueBatch()).isOne();
        });
        assertThat(jdbc.sql("SELECT status FROM audit_export").query(String.class).single()).isEqualTo("READY");
        assertThat(jdbc.sql("SELECT count(*) FROM notification").query(Long.class).single()).isOne();
        assertThat(queue.getLast().due()).isEqualTo(time.get().plusSeconds(172_800));
    }

    @Test
    void failedRearmRetainsReceiptAfterBusinessCommitAndRepairDoesNotRepeatTheWork() {
        tx().executeWithoutResult(_ -> insertExport());
        var receipt = queue.getFirst();
        doAnswer(call -> {
            queue.add(new Message(call.getArgument(0), call.getArgument(1)));
            throw new IllegalStateException("Synthetic rearm confirmation loss");
        }).when(transport).register(any(), any(), any());

        assertThatThrownBy(() -> receive(receipt)).isInstanceOf(WakeRegistrationUnavailable.class);
        assertThat(jdbc.sql("SELECT status FROM audit_export").query(String.class).single()).isEqualTo("READY");
        assertThat(wakes.reconcile(WakeJob.AUDIT_EXPORT, false).liveClaim()).isTrue();
        var orphan = queue.getLast();
        captureQueue();
        time.set(START.plusSeconds(156));
        assertThat(wakes.reconcile(WakeJob.AUDIT_EXPORT, true))
                .isEqualTo(new DemandWakes.RepairResult(true, false, 1, true));
        for (var obsolete : List.of(receipt, orphan)) {
            wakes.receive(obsolete.id(), () -> 150_000, _ -> {
                throw new AssertionError("Obsolete wake dispatched");
            });
        }
        assertThat(jdbc.sql("SELECT attempts FROM audit_export").query(Integer.class).single()).isOne();
        assertThat(queue.getFirst().due()).isEqualTo(START.plusSeconds(3600));
    }

    @Test
    void concurrentCommitAfterDispatchSurvivesAContendedDeliveryAndRearm() {
        tx().executeWithoutResult(_ -> insertExport());
        var first = queue.getFirst();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            wakes.receive(first.id(), () -> 150_000, _ -> {
                worker.runBatch();
                CompletableFuture.runAsync(() -> tx().executeWithoutResult(ignored -> insertExport()), threads)
                        .orTimeout(5, TimeUnit.SECONDS).join();
                var overlapping = queue.getLast();
                assertThat(overlapping).isNotEqualTo(first);
                assertThatThrownBy(() -> receive(overlapping)).hasMessage("Wake family already running");
            });
        }
        assertThat(queue).hasSize(3);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_export WHERE status='PENDING'")
                .query(Long.class).single()).isOne();
        receive(queue.get(1));
        receive(queue.get(2));
        assertThat(jdbc.sql("SELECT count(*) FROM audit_export WHERE status='READY' AND attempts=1")
                .query(Long.class).single()).isEqualTo(2);
    }

    @Test
    void nextRealDeadlineSharesTheStalledRetryWithoutRegisteringTwice() {
        Instant expiry = START.plusSeconds(5);
        tx().executeWithoutResult(_ -> {
            insertExport();
            jdbc.sql("""
                    INSERT INTO audit_export(id,requester_id,expires_at,row_count,status,attempts)
                    VALUES (gen_random_uuid(),gen_random_uuid(),:expiry,0,'READY',1)
                    """).param("expiry", expiry.atOffset(ZoneOffset.UTC)).update();
        });
        var original = queue.getFirst();
        wakes.receive(original.id(), () -> 150_000, _ -> {});
        assertThat(queue).hasSize(2);
        assertThat(queue.getLast().due()).isEqualTo(expiry);
        time.set(expiry);
        receive(queue.getLast());
        assertThat(jdbc.sql("SELECT status FROM audit_export").query(String.class).single()).isEqualTo("READY");
        assertThat(queue.getLast().due()).isEqualTo(START.plusSeconds(3600));
    }

    @Test
    void bulkBacklogBeyondOldCapDrainsButNoProgressExhaustsAndCanBeRepaired() {
        tx().executeWithoutResult(_ -> jdbc.sql("""
                INSERT INTO audit_export(id,requester_id,expires_at,row_count)
                SELECT gen_random_uuid(),gen_random_uuid(),:expiry,0 FROM generate_series(1, 265)
                """).param("expiry", START.plusSeconds(3600).atOffset(ZoneOffset.UTC)).update());
        int delivered = 0;
        while (delivered < queue.size() && !queue.get(delivered).due().isAfter(time.get()) && delivered < 80) {
            receive(queue.get(delivered++));
        }
        assertThat(delivered).isEqualTo(67);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_export WHERE status='PENDING'").query(Long.class).single()).isZero();

        tx().executeWithoutResult(_ -> insertExport());
        int unchanged = queue.size() - 1;
        for (int attempt = 0; attempt < 5; attempt++) {
            var message = queue.get(unchanged++);
            time.set(message.due());
            wakes.receive(message.id(), () -> 150_000, _ -> {});
        }
        assertThat(jdbc.sql("SELECT count(*) FROM worker_wake WHERE exhausted").query(Long.class).single()).isOne();
        assertThat(wakes.reconcile(WakeJob.AUDIT_EXPORT, true).registered()).isTrue();
        receive(queue.getLast());
        assertThat(jdbc.sql("SELECT count(*) FROM audit_export WHERE status='PENDING'").query(Long.class).single()).isZero();
    }

    @Test
    void anExpiredClaimCannotRetireAReplacementRevision() {
        tx().executeWithoutResult(_ -> insertExport());
        var message = queue.getFirst();
        assertThatThrownBy(() -> wakes.receive(message.id(), () -> 150_000, _ -> {
            assertThat(wakes.reconcile(WakeJob.AUDIT_EXPORT, true).liveClaim()).isTrue();
            time.set(START.plusSeconds(156));
            assertThat(wakes.reconcile(WakeJob.AUDIT_EXPORT, true).registered()).isTrue();
        })).hasMessage("Wake lease superseded");
        receive(queue.getLast());
        assertThat(jdbc.sql("SELECT status FROM audit_export").query(String.class).single()).isEqualTo("READY");
    }

    @Test
    void databaseGuardRejectsUnsupportedWritesWhenEnabledOnAWriterConnection() {
        var unmanaged = new TransactionTemplate(new org.springframework.jdbc.support.JdbcTransactionManager(manager.getDataSource()));
        assertThatThrownBy(() -> unmanaged.executeWithoutResult(_ -> {
            jdbc.sql("SET LOCAL apex.require_wake_hook = 'on'").update();
            bypassInsert();
        })).rootCause().hasMessageContaining("Worker change requires the managed transaction hook");
        assertThat(queue).isEmpty();
    }

    private void receive(Message message) {
        wakes.receive(message.id(), () -> 150_000, _ -> worker.runBatch());
    }

    private void insertExport() {
        exports.insert(UUID.randomUUID(), UUID.randomUUID(), time.get().plusSeconds(3600), List.of());
    }

    private void insertNotice(Instant expiry) {
        jdbc.sql("""
                WITH owner AS (
                    INSERT INTO user_account(id,login_id,password_hash,role,status,created_at,updated_at)
                    VALUES (gen_random_uuid(),'wake-test-' || gen_random_uuid(),'fixture-hash',
                        'CUSTOMER','ACTIVE',statement_timestamp(),statement_timestamp()) RETURNING id
                )
                INSERT INTO notification(id,event_id,recipient_id,category,type,priority,title,message,created_at,valid_until)
                SELECT gen_random_uuid(),gen_random_uuid(),id,'GENERAL','TEST_NOTICE','NORMAL',
                    'Synthetic notice','Synthetic notice',:expiry - interval '1 day',:expiry FROM owner
                """).param("expiry", expiry.atOffset(ZoneOffset.UTC)).update();
    }

    private void bypassInsert() {
        jdbc.sql("INSERT INTO audit_export(id,requester_id,expires_at,row_count) VALUES (gen_random_uuid(), gen_random_uuid(), :expiry, 0)")
                .param("expiry", START.plusSeconds(3600).atOffset(ZoneOffset.UTC)).update();
    }

    private TransactionTemplate tx() {
        return new TransactionTemplate(manager);
    }

    private record Message(UUID id, Instant due) {}
    private record DatabaseActivity(int connections, long transactions) {}

    @TestConfiguration(proxyBeanMethods = false)
    static class ControlledTime {
        @Bean
        AtomicReference<Instant> wakeTime() {
            return new AtomicReference<>(START);
        }

        @Bean
        @Primary
        Clock wakeClock(AtomicReference<Instant> time) {
            java.time.InstantSource source = time::get;
            return source.withZone(ZoneOffset.UTC);
        }
    }
}
