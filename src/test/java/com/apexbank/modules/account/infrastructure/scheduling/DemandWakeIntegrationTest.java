package com.apexbank.modules.account.infrastructure.scheduling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.apexbank.TestcontainersConfiguration;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class DemandWakeIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-12-30T19:30:00Z");
    private final MockEnvironment environment = new MockEnvironment();
    @Autowired private JdbcClient jdbc;
    @Autowired private PlatformTransactionManager manager;

    @Test
    void forwardMigrationPreservesLegacyRevisionsAndFencesPossiblySubmittedNotifications() {
        var source = java.util.Objects.requireNonNull(((org.springframework.orm.jpa.JpaTransactionManager) manager)
                .getDataSource());
        String schema = "wake_push_upgrade";
        var flyway = org.flywaydb.core.Flyway.configure().dataSource(source).schemas(schema);
        flyway.target("98").load().migrate();
        var migration = new TransactionTemplate(new org.springframework.jdbc.support.JdbcTransactionManager(source));
        UUID notification = migration.execute(_ -> {
            jdbc.sql("SET LOCAL search_path = wake_push_upgrade").update();
            return jdbc.sql("""
                    WITH owner AS (
                        INSERT INTO user_account (id,login_id,password_hash,role,status,created_at,updated_at)
                        VALUES (gen_random_uuid(),'push-upgrade','synthetic','CUSTOMER','ACTIVE',now(),now())
                        RETURNING id
                    )
                    INSERT INTO notification (id,event_id,recipient_id,category,type,priority,title,message,created_at,valid_until)
                    SELECT gen_random_uuid(),gen_random_uuid(),id,'GENERAL','TEST_NOTICE','NORMAL',
                        'Synthetic notice','Synthetic notice',now(),now() + interval '1 day'
                    FROM owner RETURNING id
                    """).query(UUID.class).single();
        });
        flyway.target("99").load().migrate();
        UUID wake = jdbc.sql("""
                INSERT INTO wake_push_upgrade.worker_wake (id,job,due_at,continuation)
                VALUES (gen_random_uuid(),'NOTIFICATION_PUBLICATION',:due,0) RETURNING id
                """).param("due", NOW.atOffset(ZoneOffset.UTC)).query(UUID.class).single();
        flyway.target("100").load().migrate();
        jdbc.sql("""
                INSERT INTO wake_push_upgrade.notification_delivery
                    (id,notification_id,channel,destination_revision,status,attempt_count,lease_owner,due_at,last_attempt_at,acceptance_uncertain)
                VALUES
                    (gen_random_uuid(),:notice,'EMAIL',gen_random_uuid(),'SENDING',1,gen_random_uuid(),now(),now(),false),
                    (gen_random_uuid(),:notice,'TELEGRAM',gen_random_uuid(),'READY',1,NULL,now(),now(),true)
                """).param("notice", notification).update();

        var upgraded = flyway.target("101").load();
        assertThat(upgraded.migrate().migrationsExecuted).isOne();
        upgraded.validate();
        assertThat(jdbc.sql("SELECT due_at FROM wake_push_upgrade.worker_wake WHERE id=:id")
                .param("id", wake).query(java.time.OffsetDateTime.class).single().toInstant()).isEqualTo(NOW);
        record DeliveryState(String channel, String status, boolean submissionStarted, boolean acceptanceUncertain) {}
        assertThat(jdbc.sql("""
                SELECT channel, status, submission_started, acceptance_uncertain
                FROM wake_push_upgrade.notification_delivery ORDER BY channel
                """).query((row, index) -> new DeliveryState(row.getString("channel"), row.getString("status"),
                        row.getBoolean("submission_started"), row.getBoolean("acceptance_uncertain"))).list())
                .containsExactly(new DeliveryState("EMAIL", "SENDING", true, false),
                        new DeliveryState("TELEGRAM", "FAILED", false, true));
    }

    @Test
    void emptyRolloutFindsNoBusinessDeadlineOrPreparationAcrossEveryFamily() {
        for (var job : WakeJob.values()) {
            assertThat(job.next(jdbc, NOW, environment)).as(job.name()).isEmpty();
        }
        assertThat(jdbc.sql("SELECT count(*) FROM worker_wake").query(Long.class).single()).isZero();
    }

    @Test
    void everyDeclaredSourceTableHasBothManagedTransactionTriggers() {
        var registered = jdbc.sql("""
                SELECT tab.relname FROM pg_trigger t JOIN pg_class tab ON tab.oid=t.tgrelid
                JOIN pg_namespace ns ON ns.oid=tab.relnamespace
                WHERE ns.nspname=current_schema() AND t.tgenabled <> 'D'
                    AND t.tgname IN ('mark_worker_change','require_worker_change_covered')
                GROUP BY tab.relname HAVING count(*)=2
                """).query(String.class).list();
        for (var job : WakeJob.values()) {
            assertThat(registered).as(job.name()).containsAll(job.sourceTables());
        }
    }

    @Test
    void cleanupDeadlinesRespectIndiaHoursCompletedIntervalsAndFrozenPasses() {
        new TransactionTemplate(manager).executeWithoutResult(tx -> {
            jdbc.sql("""
                    INSERT INTO bank_configuration(id,otp_length,otp_validity_seconds,otp_max_attempts,
                        otp_consumption_seconds,otp_resend_cooldown_seconds,created_at,updated_at,
                        authentication_cleanup_hour_ist,request_cleanup_hour_ist,
                        authentication_cleanup_interval_days,request_cleanup_interval_days)
                    VALUES (1,6,300,5,120,30,:now,:now,4,5,3,3)
                    ON CONFLICT (id) DO UPDATE SET
                        authentication_cleanup_hour_ist=4, request_cleanup_hour_ist=5,
                        authentication_cleanup_interval_days=3, request_cleanup_interval_days=3
                    """).param("now", NOW.atOffset(ZoneOffset.UTC)).update();
            var auth = WakeJob.AUTHENTICATION_CLEANUP;
            var requests = WakeJob.REQUEST_CLEANUP;
            assertThat(auth.next(jdbc, NOW, environment)).isEmpty();
            assertThat(requests.next(jdbc, NOW, environment)).isEmpty();
            jdbc.sql("""
                    INSERT INTO idempotency_record(id, registration_challenge_reference, operation_type,
                        idempotency_key_digest, request_fingerprint, status, created_at, updated_at, expires_at)
                    VALUES (gen_random_uuid(), gen_random_uuid(), 'REGISTRATION_COMPLETION', repeat('a',64),
                        repeat('b',64), 'PROCESSING', :now - interval '1 hour', :now - interval '1 hour', :now)
                    """).param("now", NOW.atOffset(ZoneOffset.UTC)).update();
            jdbc.sql("""
                    WITH owner AS (
                        INSERT INTO user_account(id, login_id, password_hash, role, status, created_at, updated_at)
                        VALUES (gen_random_uuid(),'wake-calendar-test','fixture-hash','CUSTOMER','ACTIVE',:now,:now)
                        RETURNING id
                    )
                    INSERT INTO payment_quote(id,user_account_id,instruction_digest,expires_at,used)
                    SELECT gen_random_uuid(),id,repeat('c',64),:now,true FROM owner
                    """).param("now", NOW.atOffset(ZoneOffset.UTC)).update();
            assertThat(auth.next(jdbc, NOW, environment)).contains(new WakeJob.Deadline(NOW.plusSeconds(10_800), null));
            assertThat(requests.next(jdbc, NOW, environment)).contains(new WakeJob.Deadline(NOW.plusSeconds(14_400), null));

            jdbc.sql("UPDATE authentication_cleanup_schedule SET last_completed_slot=DATE '2026-12-28'").update();
            jdbc.sql("UPDATE request_cleanup_schedule SET last_completed_slot=DATE '2026-12-28'").update();
            Instant afterSlots = NOW.plusSeconds(18_000);
            assertThat(auth.next(jdbc, afterSlots, environment)).contains(new WakeJob.Deadline(afterSlots, null));
            assertThat(requests.next(jdbc, afterSlots, environment)).contains(new WakeJob.Deadline(afterSlots, null));

            jdbc.sql("""
                    UPDATE bank_configuration SET authentication_cleanup_interval_days=4, request_cleanup_interval_days=4
                    """).update();
            assertThat(auth.next(jdbc, afterSlots, environment))
                    .contains(new WakeJob.Deadline(Instant.parse("2026-12-31T22:30:00Z"), null));
            assertThat(requests.next(jdbc, afterSlots, environment))
                    .contains(new WakeJob.Deadline(Instant.parse("2026-12-31T23:30:00Z"), null));
            jdbc.sql("""
                    UPDATE authentication_cleanup_schedule SET active_slot=DATE '2026-12-31', active_cutoff=:now
                    """).param("now", afterSlots.atOffset(ZoneOffset.UTC)).update();
            jdbc.sql("""
                    UPDATE request_cleanup_schedule SET active_slot=DATE '2026-12-31', active_application_cutoff=:now,
                        active_database_cutoff=:now
                    """).param("now", afterSlots.atOffset(ZoneOffset.UTC)).update();
            assertThat(auth.next(jdbc, afterSlots, environment)).contains(new WakeJob.Deadline(afterSlots, null));
            assertThat(requests.next(jdbc, afterSlots, environment)).contains(new WakeJob.Deadline(afterSlots, null));
            tx.setRollbackOnly();
        });
    }

    @Test
    void noStartupOrIdleTimerAndShortInvocationDoesNotConnect() {
        var database = mock(JdbcClient.class);
        var transport = mock(DemandWakes.Transport.class);
        for (var time : new Instant[]{NOW, NOW.plusSeconds(86_400)}) {
            var worker = new DemandWakes(database, new TransactionTemplate(manager), Clock.fixed(time, ZoneOffset.UTC),
                    new MockEnvironment(), transport, () -> {}, EnumSet.allOf(WakeJob.class));
            assertThatThrownBy(() -> worker.receive(UUID.randomUUID(), () -> 0, event -> {
                throw new AssertionError();
            })).isInstanceOf(IllegalStateException.class);
        }
        verifyNoInteractions(database, transport);
    }

    @Test
    void coldConsumerRejectsUnlistedJobThenIgnoresCancelledAndDuplicateRevision() {
        var env = new MockEnvironment().withProperty("apexbank.production.enabled", "true");
        env.setActiveProfiles("prod");
        var transport = mock(DemandWakes.Transport.class);
        var id = UUID.randomUUID();
        jdbc.sql("INSERT INTO worker_wake(id,job,due_at,continuation) VALUES (:id,'STATEMENT_GENERATION',:due,0)")
                .param("id", id).param("due", NOW.atOffset(ZoneOffset.UTC)).update();
        try {
            for (int attempt = 0; attempt < 3; attempt++) {
                var worker = new DemandWakes(jdbc, new TransactionTemplate(manager), Clock.fixed(NOW, ZoneOffset.UTC),
                        env, transport, () -> {}, EnumSet.allOf(WakeJob.class));
                Runnable receive = () -> worker.receive(id, () -> 120_000, event -> {
                    throw new AssertionError("No statement is pending");
                });
                if (attempt == 0) {
                    assertThatThrownBy(receive::run).isInstanceOf(IllegalStateException.class);
                    env.setProperty("apexbank.production.jobs", "STATEMENT_GENERATION");
                } else {
                    receive.run();
                }
            }
            verifyNoInteractions(transport);
        } finally {
            jdbc.sql("DELETE FROM worker_wake WHERE id=:id").param("id", id).update();
        }
    }
}
