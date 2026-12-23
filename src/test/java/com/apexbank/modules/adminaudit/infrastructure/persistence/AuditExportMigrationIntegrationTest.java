package com.apexbank.modules.adminaudit.infrastructure.persistence;

import com.apexbank.TestcontainersConfiguration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class AuditExportMigrationIntegrationTest {
    @Autowired private DataSource dataSource;
    @Autowired private PostgreSQLContainer postgres;
    @Autowired private JdbcClient jdbc;

    @Test
    void pristinePostgresHasTheLatestValidatedMigration() {
        var flyway = Flyway.configure().dataSource(dataSource).load();
        flyway.validate();
        var migrations = flyway.info();
        var latest = Arrays.stream(migrations.all()).map(MigrationInfo::getVersion)
                .filter(Objects::nonNull).max(Comparator.naturalOrder()).orElseThrow();
        assertThat(migrations.pending()).isEmpty();
        assertThat(migrations.current().getVersion()).isEqualTo(latest);
        assertThat(flyway.info().applied()).anyMatch(migration -> "82".equals(migration.getVersion().getVersion())
                && migration.getState().isApplied());
        assertThat(jdbc.sql("SELECT count(*) FROM audit_export").query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM bank_configuration").query(Long.class).single()).isZero();
        assertThat(jdbc.sql("""
                SELECT id FROM request_cleanup_schedule WHERE last_completed_slot IS NULL AND active_slot IS NULL
                    AND active_database_cutoff IS NULL AND active_application_cutoff IS NULL
                """).query(Integer.class).list()).containsExactly(1);
    }

    @Test
    void preservesPopulatedV81HistoryAndEnforcesTemporaryReferences() {
        String schema = "audit_export_upgrade";
        var config = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        config.target("81").load().migrate();
        var schemaData = new PGSimpleDataSource();
        schemaData.setUrl(postgres.getJdbcUrl());
        schemaData.setUser(postgres.getUsername());
        schemaData.setPassword(postgres.getPassword());
        schemaData.setCurrentSchema(schema);
        JdbcClient rows = JdbcClient.create(schemaData);
        UUID event = UUID.randomUUID();
        rows.sql("""
                INSERT INTO audit_log (id, action, entity_type, entity_id, created_at, reason, new_state)
                VALUES (:id, 'ACTION', 'ENTITY', 'opaque:49', now(), 'legacy fixture', '{"unknown":"old"}')
                """).param("id", event).update();
        String before = record(rows, event);

        var upgraded = config.target("82").load();
        assertThat(upgraded.migrate().migrationsExecuted).isOne();
        upgraded.validate();
        assertThat(record(rows, event)).isEqualTo(before);
        assertThatThrownBy(() -> rows.sql("""
                INSERT INTO audit_log (id, actor_role, action, entity_type, entity_id, created_at)
                VALUES (gen_random_uuid(), 'ADMIN', 'ACTION', 'ENTITY', 'ref', now())
                """).update()).isInstanceOf(DataIntegrityViolationException.class);
        UUID export = UUID.randomUUID();
        rows.sql("""
                INSERT INTO audit_export (id, requester_id, expires_at, row_count)
                VALUES (:id, gen_random_uuid(), now() + interval '15 minutes', 1)
                """).param("id", export).update();
        assertThatThrownBy(() -> rows.sql("""
                INSERT INTO audit_export_selection (export_id, ordinal, audit_log_id)
                VALUES (:id, 1, gen_random_uuid())
                """).param("id", export).update()).isInstanceOf(DataIntegrityViolationException.class);
        rows.sql("""
                INSERT INTO audit_export_selection (export_id, ordinal, audit_log_id)
                VALUES (:export, 1, :event)
                """).param("export", export).param("event", event).update();
        assertThatThrownBy(() -> rows.sql("DELETE FROM audit_log WHERE id = :id").param("id", event).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        rows.sql("DELETE FROM audit_export WHERE id = :id").param("id", export).update();
        assertThat(rows.sql("SELECT count(*) FROM audit_export_selection").query(Long.class).single()).isZero();
        assertThat(record(rows, event)).isEqualTo(before);
    }

    @Test
    void upgradesPopulatedV82WithoutRewritingConfigurationOrCreatingHistoricalNotices() {
        String schema = "notification_inbox_upgrade";
        var config = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        config.target("82").load().migrate();
        var schemaData = new PGSimpleDataSource();
        schemaData.setUrl(postgres.getJdbcUrl());
        schemaData.setUser(postgres.getUsername());
        schemaData.setPassword(postgres.getPassword());
        schemaData.setCurrentSchema(schema);
        var rows = JdbcClient.create(schemaData);
        rows.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, created_at, updated_at)
                VALUES (1, 7, 300, 5, 120, 30, now(), now()) ON CONFLICT (id) DO UPDATE SET otp_length = 7
                """).update();
        String history = rows.sql("SELECT jsonb_agg(to_jsonb(h) ORDER BY version)::text FROM configuration_history h")
                .query(String.class).single();
        String policy = rows.sql("SELECT to_jsonb(c)::text FROM bank_configuration c").query(String.class).single();

        UUID audit = rows.sql("""
                INSERT INTO audit_log (id, action, entity_type, entity_id, created_at)
                VALUES (gen_random_uuid(), 'LEGACY_ACTION', 'ENTITY', 'legacy-ref', now()) RETURNING id
                """).query(UUID.class).single();
        String legacy = record(rows, audit);
        var upgraded = config.target("85").load();
        assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(3);
        upgraded.validate();
        assertThat(rows.sql("SELECT jsonb_agg(to_jsonb(h) ORDER BY version)::text FROM configuration_history h")
                .query(String.class).single()).isEqualTo(history);
        assertThat(rows.sql("""
                SELECT (to_jsonb(c) - 'notification_retention_days' - 'notification_cleanup_interval_hours')::text
                FROM bank_configuration c
                """).query(String.class).single()).isEqualTo(policy);
        assertThat(rows.sql("SELECT notification_retention_days FROM bank_configuration").query(Integer.class).single())
                .isEqualTo(10);
        assertThat(rows.sql("SELECT notification_cleanup_interval_hours FROM bank_configuration").query(Integer.class).single())
                .isEqualTo(24);
        assertThat(rows.sql("""
                SELECT (to_jsonb(a) - ARRAY['communication_type', 'communication_audience', 'communication_subject',
                    'communication_reference', 'communication_transaction_id'])::text FROM audit_log a WHERE a.id = :id
                """).param("id", audit).query(String.class).single()).isEqualTo(legacy);
        assertThat(rows.sql("SELECT count(*) FROM notification").query(Long.class).single()).isZero();
        assertThat(rows.sql("SELECT count(*) FROM notification_delivery").query(Long.class).single()).isZero();
        assertThat(rows.sql("SELECT indexname FROM pg_indexes WHERE schemaname = :schema AND tablename = 'notification'")
                .param("schema", schema).query(String.class).list()).containsExactlyInAnyOrder(
                "notification_pkey", "notification_event_recipient_type", "ix_notification_recipient_recent",
                "ix_notification_recipient_unread", "ix_notification_expiry");
    }

    private static String record(JdbcClient rows, UUID id) {
        return rows.sql("SELECT to_jsonb(a)::text FROM audit_log a WHERE id = :id").param("id", id)
                .query(String.class).single();
    }
}
