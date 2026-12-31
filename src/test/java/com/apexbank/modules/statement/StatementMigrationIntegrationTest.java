package com.apexbank.modules.statement;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.statement.application.StatementStorage;
import com.apexbank.modules.statement.domain.StatementChecksum;
import com.apexbank.modules.statement.domain.StatementObject;
import com.apexbank.modules.statement.domain.StatementRequest.Format;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore;
import com.apexbank.modules.statement.infrastructure.storage.StatementS3Fixture;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class StatementMigrationIntegrationTest {
    @Autowired private DataSource dataSource;
    @Autowired private PostgreSQLContainer postgres;

    @Test
    void upgradesPopulatedV88WithoutChangingPolicyHistoryOrExistingValues() {
        String schema = "statement_upgrade";
        Flyway.configure().dataSource(dataSource).schemas(schema).target("88").load().migrate();
        var jdbc = JdbcClient.create(schemaSource(schema));
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, notification_retention_days, created_at, updated_at)
                VALUES (1, 7, 300, 5, 120, 30, 29, now(), now())
                ON CONFLICT (id) DO UPDATE SET otp_length = 7, notification_retention_days = 29
                """).update();
        String before = jdbc.sql("SELECT to_jsonb(c)::text FROM bank_configuration c").query(String.class).single();
        String historySql = "SELECT jsonb_agg(to_jsonb(h) ORDER BY version)::text FROM configuration_history h";
        String history = jdbc.sql(historySql).query(String.class).single();

        var latest = Flyway.configure().dataSource(dataSource).schemas(schema).load();
        int pending = latest.info().pending().length;
        assertThat(latest.migrate().migrationsExecuted).isEqualTo(pending);
        latest.validate();
        assertThat(jdbc.sql("""
                SELECT (to_jsonb(c) - 'statement_generation_hour_ist' - 'statement_request_retention_days'
                    - 'authentication_cleanup_hour_ist' - 'authentication_cleanup_interval_days'
                    - 'request_cleanup_hour_ist' - 'request_cleanup_interval_days')::text
                FROM bank_configuration c
                """).query(String.class).single()).isEqualTo(before);
        assertThat(jdbc.sql(historySql).query(String.class).single()).isEqualTo(history);
        assertThat(jdbc.sql("SELECT statement_generation_hour_ist FROM bank_configuration").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT statement_request_retention_days FROM bank_configuration").query(Integer.class).single()).isEqualTo(7);
        assertThat(jdbc.sql("SELECT count(*) FROM statement_request").query(Long.class).single()).isZero();
    }

    @Test
    void migratesAnEmptySchemaThroughV101() {
        var fresh = Flyway.configure().dataSource(dataSource).schemas("statement_empty").load();
        fresh.migrate();
        fresh.validate();
        assertThat(fresh.info().current().getVersion().getVersion()).isEqualTo("101");
    }

    @Test
    void preservesV90AndV97ArtifactsAndResendsWithoutTrustingLegacyContent() throws Exception {
        String schema = "statement_integrity_upgrade";
        var config = Flyway.configure().dataSource(dataSource).schemas(schema);
        config.target("90").load().migrate();
        var source = schemaSource(schema);
        var jdbc = JdbcClient.create(source);
        var tx = new TransactionTemplate(new JdbcTransactionManager(source));
        UUID customer = tx.execute(_ -> seedCustomer(jdbc));
        var old = tx.execute(_ -> seedReady(jdbc, customer, false));
        UUID oldInProgress = seedResend(jdbc, old, "SENDING");
        seedResend(jdbc, old, "ACCEPTED");
        config.target("91").load().migrate();
        assertThat(jdbc.sql("SELECT submission_started FROM statement_resend WHERE id = :id")
                .param("id", oldInProgress).query(Boolean.class).single()).isTrue();
        config.target("97").load().migrate();
        var bound = tx.execute(_ -> seedReady(jdbc, customer, true));
        UUID queued = seedResend(jdbc, bound, "QUEUED");
        seedResend(jdbc, bound, "ACCEPTED");
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, statement_generation_hour_ist,
                    statement_request_retention_days, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 4, 9, now(), now())
                ON CONFLICT (id) DO UPDATE SET statement_generation_hour_ist = 4, statement_request_retention_days = 9
                """).update();
        String requests = snapshot(jdbc, "statement_request", "");
        String resends = snapshot(jdbc, "statement_resend", "");
        String objects = snapshot(jdbc, "statement_object", "");
        assertThat(config.target("98").load().migrate().migrationsExecuted).isOne();
        var dispatch = config.target("99").load();
        assertThat(dispatch.migrate().migrationsExecuted).isOne();
        dispatch.validate();
        assertThat(jdbc.sql("SELECT count(*) FROM worker_wake").query(Long.class).single()).isZero();
        UUID existingWake = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO worker_wake(id, job, due_at, continuation)
                VALUES (:id, 'STATEMENT_MAINTENANCE', statement_timestamp(), 0)
                """).param("id", existingWake).update();
        var followUp = config.target("100").load();
        assertThat(followUp.migrate().migrationsExecuted).isOne();
        followUp.validate();
        assertThat(jdbc.sql("SELECT immediate, exhausted, contended FROM worker_wake WHERE id=:id")
                .param("id", existingWake).query().singleRow())
                .containsEntry("immediate", false).containsEntry("exhausted", false).containsEntry("contended", false);
        assertThat(snapshot(jdbc, "statement_request", "")).isEqualTo(requests);
        assertThat(snapshot(jdbc, "statement_resend", "")).isEqualTo(resends);
        assertThat(snapshot(jdbc, "statement_object", " - 'content_sha256'")).isEqualTo(objects);
        assertThat(jdbc.sql("SELECT count(*) FROM statement_object WHERE content_sha256 IS NULL").query(Long.class).single())
                .isEqualTo(2);
        assertThat(jdbc.sql("SELECT statement_generation_hour_ist, statement_request_retention_days FROM bank_configuration")
                .query().singleRow()).containsEntry("statement_generation_hour_ist", 4)
                .containsEntry("statement_request_retention_days", 9);

        String insert = """
                INSERT INTO statement_object (id, request_id, format, upload_token, created_at, state, delete_after,
                    storage_account, storage_bucket, expected_size, content_sha256)
                VALUES (gen_random_uuid(), :request, 'CSV', gen_random_uuid(), :ready, 'INTENT', :expires,
                    :account, :bucket, :size, :digest)
                RETURNING id
                """;
        String update = "UPDATE statement_object SET content_sha256 = :digest WHERE id = :id";
        byte[] bytes = legacyBytes();
        byte[] digest = StatementChecksum.compute(bytes).bytes();
        assertThatThrownBy(() -> insertProtected(jdbc, insert, bound, bytes.length, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertProtected(jdbc, insert, bound, bytes.length, new byte[31]))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertProtected(jdbc, insert, bound, bytes.length, new byte[33]))
                .isInstanceOf(DataIntegrityViolationException.class);
        UUID protectedId = insertProtected(jdbc, insert, bound, bytes.length, digest);
        assertThatThrownBy(() -> jdbc.sql(update).param("digest", new byte[32]).param("id", protectedId).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql(update).param("digest", null).param("id", protectedId).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql(update).param("digest", digest).param("id", bound.object()).update())
                .isInstanceOf(DataIntegrityViolationException.class);

        var reads = new StatementWorkStore(jdbc, Clock.fixed(READY, ZoneOffset.UTC), null);
        var unboundArtifact = reads.availableArtifact(customer, old.request(), READY).orElseThrow();
        var boundArtifact = reads.availableArtifact(customer, bound.request(), READY).orElseThrow();
        try (var storage = new StatementS3Fixture()) {
            var seed = new StatementObject(boundArtifact.id(), bound.request(), Format.CSV, boundArtifact.key(),
                    bytes.length, StatementS3Fixture.DESTINATION, StatementChecksum.compute(bytes));
            storage.put(seed, bytes);
            assertThatThrownBy(() -> storage.get(boundArtifact)).isExactlyInstanceOf(StatementStorage.IntegrityFailure.class);
            assertThatThrownBy(() -> storage.get(unboundArtifact)).isExactlyInstanceOf(StatementStorage.IntegrityFailure.class);
            assertThatThrownBy(() -> storage.delete(unboundArtifact)).isExactlyInstanceOf(StatementStorage.Unavailable.class);
            assertThat(storage.get(seed)).hasValueSatisfying(returned -> assertThat(returned).isEqualTo(bytes));

            var maintenance = new StatementWorkStore(jdbc, Clock.fixed(EXPIRES, ZoneOffset.UTC), null);
            assertThat(maintenance.expireResends()).isEqualTo(2);
            assertThat(jdbc.sql("SELECT status FROM statement_resend WHERE id = :id")
                    .param("id", oldInProgress).query(String.class).single()).isEqualTo("AMBIGUOUS");
            assertThat(jdbc.sql("SELECT status FROM statement_resend WHERE id = :id")
                    .param("id", queued).query(String.class).single()).isEqualTo("FAILED");
            var cleanups = java.util.List.of(maintenance.claimObjectCleanup().orElseThrow(),
                    maintenance.claimObjectCleanup().orElseThrow());
            var target = cleanups.stream().filter(cleanup -> cleanup.id().equals(bound.object())).findFirst().orElseThrow();
            storage.delete(target.artifact());
            assertThat(maintenance.confirmObjectDeleted(target)).isTrue();
            assertThat(storage.get(seed)).isEmpty();
        }
    }

    private static final Instant READY = Instant.parse("2026-07-14T18:30:00Z");
    private static final Instant EXPIRES = READY.plusSeconds(86_400);

    private static byte[] legacyBytes() {
        return "\"Apex Bank Account Statement\",legacy\r\n".getBytes(StandardCharsets.US_ASCII);
    }

    private PGSimpleDataSource schemaSource(String schema) {
        var source = new PGSimpleDataSource();
        source.setUrl(postgres.getJdbcUrl());
        source.setUser(postgres.getUsername());
        source.setPassword(postgres.getPassword());
        source.setCurrentSchema(schema);
        return source;
    }

    private static UUID seedCustomer(JdbcClient jdbc) {
        UUID owner = jdbc.sql("""
                INSERT INTO user_account (id, login_id, password_hash, role, status, created_at, updated_at)
                VALUES (gen_random_uuid(), 'statement-upgrade', 'synthetic', 'CUSTOMER', 'ACTIVE', now(), now())
                RETURNING id
                """).query(UUID.class).single();
        UUID customer = jdbc.sql("""
                INSERT INTO customer (id, user_account_id, full_name, date_of_birth, email,
                    phone_number, address_line1, city, state, postal_code, country, created_at, updated_at)
                VALUES (gen_random_uuid(), :owner, 'Synthetic Customer', DATE '1998-01-01', 'upgrade@example.test',
                    '8300000001', 'Test address', 'Pune', 'Maharashtra', '411001', 'IN', now(), now())
                RETURNING id
                """).param("owner", owner).query(UUID.class).single();
        UUID branch = jdbc.sql("""
                INSERT INTO branch (id, branch_code, name, address, status, created_at, updated_at)
                VALUES (gen_random_uuid(), 'UPGRADE', 'Statement Upgrade', 'Test address', 'INACTIVE', now(), now())
                RETURNING id
                """).query(UUID.class).single();
        UUID funds = jdbc.sql("""
                INSERT INTO ledger_account (id, account_code, account_name, account_type, status, balance,
                    branch_id, created_at, updated_at)
                VALUES (gen_random_uuid(), 'BRANCH_FUNDS:' || CAST(:branch AS text), 'Test branch funds', 'ASSET',
                    'ACTIVE', 0, :branch, now(), now())
                RETURNING id
                """).param("branch", branch).query(UUID.class).single();
        jdbc.sql("""
                INSERT INTO branch_financial_position (branch_id, funding_account_id, customer_deposit_position,
                    created_at, updated_at)
                VALUES (:branch, :funds, 0, now(), now())
                """).param("branch", branch).param("funds", funds).update();
        jdbc.sql("""
                INSERT INTO account (id, customer_id, branch_id, account_type, balance, status, created_at, updated_at)
                VALUES (gen_random_uuid(), :customer, :branch, 'SAVINGS', 0, 'ACTIVE', now(), now())
                """).param("customer", customer).param("branch", branch).update();
        return customer;
    }

    private static LegacyArtifact seedReady(JdbcClient jdbc, UUID customer, boolean bound) {
        var ready = READY.atOffset(ZoneOffset.UTC);
        var expires = EXPIRES.atOffset(ZoneOffset.UTC);
        UUID request = jdbc.sql("""
                INSERT INTO statement_request (id, customer_id, format, from_date, until_date, direction, requested_at,
                    cutoff_at, scheduled_at, execution_deadline, generation_hour_ist, retention_days,
                    configuration_version, destination_revision, status, attempts, due_at)
                SELECT gen_random_uuid(), id, 'CSV', DATE '2026-07-14', DATE '2026-07-15', 'ALL', :ready,
                    :ready, :ready, :expires, 0, 7, 0, notification_email_revision, 'PROCESSING', 1, :ready
                FROM customer WHERE id = :customer
                RETURNING id
                """).param("customer", customer).param("ready", ready).param("expires", expires).query(UUID.class).single();
        jdbc.sql("""
                INSERT INTO statement_request_account (statement_request_id, account_id, customer_id)
                SELECT :request, id, customer_id FROM account WHERE customer_id = :customer
                """).param("request", request).param("customer", customer).update();
        UUID object = jdbc.sql("""
                INSERT INTO statement_object (id, request_id, format, upload_token, created_at, state, byte_count, delete_after)
                VALUES (gen_random_uuid(), :request, 'CSV', gen_random_uuid(), :ready, 'STORED', :size, :expires)
                RETURNING id
                """).param("request", request).param("ready", ready).param("expires", expires)
                .param("size", legacyBytes().length).query(UUID.class).single();
        if (bound) {
            jdbc.sql("""
                    UPDATE statement_object SET storage_account = :account, storage_bucket = :bucket, expected_size = byte_count
                    WHERE id = :id
                    """).param("account", StatementS3Fixture.DESTINATION.account())
                    .param("bucket", StatementS3Fixture.DESTINATION.bucket()).param("id", object).update();
        }
        jdbc.sql("""
                UPDATE statement_request SET status = 'READY', artifact_id = :object, email_state = 'ACCEPTED',
                    ready_at = :ready, terminal_at = :ready, expires_at = :expires, purge_after = :ready + interval '168 hours'
                WHERE id = :id
                """).param("id", request).param("object", object).param("ready", ready).param("expires", expires).update();
        return new LegacyArtifact(request, object);
    }

    private static UUID seedResend(JdbcClient jdbc, LegacyArtifact artifact, String status) {
        return jdbc.sql("""
                INSERT INTO statement_resend (id, request_id, artifact_id, destination_revision, created_at,
                    send_before, due_at, status, lease_token, lease_until)
                SELECT gen_random_uuid(), id, artifact_id, destination_revision, ready_at, expires_at, ready_at,
                    :status, CASE WHEN :status = 'SENDING' THEN gen_random_uuid() END,
                    CASE WHEN :status = 'SENDING' THEN ready_at + interval '1 minute' END
                FROM statement_request WHERE id = :request
                RETURNING id
                """).param("request", artifact.request()).param("status", status).query(UUID.class).single();
    }

    private static UUID insertProtected(JdbcClient jdbc, String sql, LegacyArtifact artifact, int size, byte[] digest) {
        return jdbc.sql(sql).param("request", artifact.request()).param("ready", READY.atOffset(ZoneOffset.UTC))
                .param("expires", EXPIRES.atOffset(ZoneOffset.UTC)).param("account", StatementS3Fixture.DESTINATION.account())
                .param("bucket", StatementS3Fixture.DESTINATION.bucket()).param("size", size)
                .param("digest", digest, java.sql.Types.BINARY).query(UUID.class).single();
    }

    private static String snapshot(JdbcClient jdbc, String table, String projection) {
        return jdbc.sql("SELECT jsonb_agg(to_jsonb(entry)" + projection + " ORDER BY id)::text FROM " + table + " entry")
                .query(String.class).single();
    }

    private record LegacyArtifact(UUID request, UUID object) {}
}
