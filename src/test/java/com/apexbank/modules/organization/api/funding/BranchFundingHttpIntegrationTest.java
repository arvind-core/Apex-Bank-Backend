package com.apexbank.modules.organization.api.funding;

import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationCleanup;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.idempotency.application.cleanup.IdempotencyRetentionCleanup;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none",
        "apexbank.notification.http-enabled=true",
        "apexbank.organization.http-enabled=true", "apexbank.finance.central-ledger.http-enabled=true",
        "apexbank.organization.branch-creation-retention=PT3H",
        "apexbank.finance.central-ledger.injection-retention=PT3H"
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, BranchFundingHttpIntegrationTest.FixedTime.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class BranchFundingHttpIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-07-02T22:00:00Z");
    private static final String ADMIN = "/api/v1/admin/funding-requests";
    private static final String CENTRAL = "/api/v1/admin/ledger/central";
    private static final String POLICY = "/api/v1/admin/configuration/settings/branchFundingPolicy";
    private static final String REQUEST = """
            {"requestedAmount":30.00,"reason":" Additional branch capacity "}
            """;

    @Autowired private MockMvc http;
    @Autowired private JdbcClient jdbc;
    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired private NotificationCleanup notificationCleanup;
    @Autowired private DataSource dataSource;
    @Autowired private EntityManager entities;
    @Autowired private TokenOperations tokens;
    @Autowired private IdempotencyRetentionCleanup cleanup;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JsonMapper json;

    @DynamicPropertySource
    static void configureJwt(DynamicPropertyRegistry registry) {
        String access = testKey();
        String refresh = testKey();
        registry.add("apexbank.auth.jwt.access-signing-key", () -> access);
        registry.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
    }

    @BeforeEach
    void seedConfiguration() {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                        otp_consumption_seconds, otp_resend_cooldown_seconds, initial_branch_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 25.01, now(), now()) ON CONFLICT (id) DO NOTHING
                """).update();
    }

    @Test
    void scopesEveryReadAndReplayToTheCurrentBranchAssignment() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        var replacement = identity(UserRole.MANAGER);
        var customer = identity(UserRole.CUSTOMER);
        UUID branch = branch(admin, manager);
        UUID otherBranch = branch(admin, manager);
        String key = key();
        UUID request = created(manager, branch, key, REQUEST);
        created(manager, otherBranch, key(), REQUEST);

        http.perform(get(managerPath(branch)).header(HttpHeaders.AUTHORIZATION, bearer(manager))
                .param("from", "2026-07-03").param("to", "2026-07-03"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        http.perform(get(managerPath(branch)).header(HttpHeaders.AUTHORIZATION, bearer(manager)).param("to", "2026-07-02"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        http.perform(get(managerPath(otherBranch) + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(manager)))
                .andExpect(status().isNotFound());
        http.perform(get(ADMIN).header(HttpHeaders.AUTHORIZATION, bearer(admin)).param("branchId", branch.toString())
                .param("status", "PENDING").param("sort", "createdAt,asc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].requestingManagerId").value(manager.employeeId().toString()));

        http.perform(get(ADMIN + "/" + request)).andExpect(status().isUnauthorized());
        http.perform(get(ADMIN + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(manager)))
                .andExpect(status().isForbidden());
        http.perform(get(ADMIN).header(HttpHeaders.AUTHORIZATION, bearer(customer))).andExpect(status().isForbidden());
        create(customer, branch, key(), REQUEST).andExpect(status().isForbidden());
        create(admin, branch, key(), REQUEST).andExpect(status().isForbidden());
        create(replacement, branch, key(), REQUEST).andExpect(status().isForbidden());
        create(manager, UUID.randomUUID(), key(), REQUEST).andExpect(status().isForbidden());
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        String inbox = "/api/v1/notifications/";
        UUID managerPending = notice(manager, request, NotificationType.FUNDING_REQUEST_PENDING);
        http.perform(get(inbox + managerPending).header(HttpHeaders.AUTHORIZATION, bearer(manager)))
                .andExpect(status().isOk());
        http.perform(post("/api/v1/admin/branches/" + branch + "/manager")
                .header(HttpHeaders.AUTHORIZATION, bearer(admin)).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"managerId":"%s","reason":"Manager replacement"}
                        """.formatted(replacement.employeeId()))).andExpect(status().isOk());

        http.perform(get(inbox + managerPending).header(HttpHeaders.AUTHORIZATION, bearer(manager)))
                .andExpect(status().isNotFound());
        UUID pendingNotice = notice(admin, request, NotificationType.FUNDING_REQUEST_PENDING);
        jdbc.sql("""
                UPDATE notification SET created_at = now() - interval '12 days', valid_until = now() - interval '2 days'
                WHERE id = :id
                """).param("id", pendingNotice).update();
        jdbc.sql("UPDATE notification_cleanup_schedule SET last_completed_at = NULL").update();
        notificationCleanup.runDueBatch();
        http.perform(get(inbox + pendingNotice).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.type").value("FUNDING_REQUEST_PENDING"));
        http.perform(get(inbox + pendingNotice).header(HttpHeaders.AUTHORIZATION, bearer(manager)))
                .andExpect(status().isNotFound());

        create(manager, branch, key, REQUEST).andExpect(status().isForbidden());
        http.perform(get(managerPath(branch) + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(manager)))
                .andExpect(status().isForbidden());
        http.perform(get(managerPath(branch) + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(replacement)))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.requestingManagerId").doesNotExist());
        create(replacement, branch, key(), REQUEST).andExpect(status().isConflict());
        http.perform(get(ADMIN + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.requestingManagerId").value(manager.employeeId().toString()));
        decide(admin, request, key(), """
                {"decision":"REJECT","reason":"Fixture decision"}
                """).andExpect(status().isOk());
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        http.perform(get(inbox + pendingNotice).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isNotFound());
        UUID resolvedNotice = notice(replacement, request, NotificationType.FUNDING_REQUEST_RESOLVED);
        http.perform(get(inbox + resolvedNotice).header(HttpHeaders.AUTHORIZATION, bearer(replacement)))
                .andExpect(status().isOk());
        assertThat(NotificationAssertions.recipients(jdbc, NotificationType.FUNDING_REQUEST_RESOLVED, request))
                .contains(admin.accountId(), replacement.accountId()).doesNotContain(manager.accountId());
        branch(admin, replacement);
        http.perform(post("/api/v1/admin/branches/" + branch + "/manager")
                .header(HttpHeaders.AUTHORIZATION, bearer(admin)).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"managerId":"%s","reason":"Resume previous assignment"}
                        """.formatted(manager.employeeId()))).andExpect(status().isOk());
        http.perform(get(inbox + resolvedNotice).header(HttpHeaders.AUTHORIZATION, bearer(replacement)))
                .andExpect(status().isNotFound());
        jdbc.sql("UPDATE notification_cleanup_schedule SET last_completed_at = NULL").update();
        notificationCleanup.runDueBatch();
        assertThat(jdbc.sql("SELECT count(*) FROM notification WHERE id = :id")
                .param("id", pendingNotice).query(Long.class).single()).isZero();
        assertThat(auditCount(request, "BRANCH_FUNDING_REQUEST_REJECTED")).isOne();

    }

    @Test
    void replaysCanonicalInputsAndKeepsPendingHistoryAfterCleanup() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID branch = branch(admin, manager);
        String key = key();
        UUID request = created(manager, branch, key, REQUEST);
        assertThat(created(manager, branch, key, """
                {"requestedAmount":30,"reason":"Additional branch capacity"}
                """)).isEqualTo(request);
        create(manager, branch, key, "{\"requestedAmount\":31}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        create(manager, branch, key(), REQUEST).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BRANCH_FUNDING_PENDING"));

        new TransactionTemplate(transactions).executeWithoutResult(tx -> cleanup.deleteExpiredBatch(NOW.plus(150, ChronoUnit.DAYS), 100));
        assertThat(jdbc.sql("SELECT id FROM idempotency_record WHERE result_reference = :id")
                .param("id", request).query(UUID.class).optional()).isEmpty();
        http.perform(get(ADMIN + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.reason").value("Additional branch capacity"));
        create(manager, branch, key, REQUEST).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM branch_funding_request WHERE id = :id").param("id", request).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE branch_funding_request SET requested_amount = requested_amount + 1 WHERE id = :id
                """).param("id", request).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void usesVersionedFundingLimitsWithoutChangingOutstandingAmount() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID waiting = branch(admin, manager);
        UUID another = branch(admin, manager);
        UUID request = created(manager, waiting, key(), REQUEST);
        long before = jdbc.sql("SELECT request_policy_version FROM branch_funding_request WHERE id = :id")
                .param("id", request).query(Long.class).single();
        try {
            changePolicy(admin, "0.25", "9.99").andExpect(status().isOk());
            create(manager, another, key(), "{\"requestedAmount\":0.24}").andExpect(status().isUnprocessableContent());
            create(manager, another, key(), "{\"requestedAmount\":10}").andExpect(status().isUnprocessableContent());
            create(manager, another, key(), "{\"requestedAmount\":9.99}").andExpect(status().isCreated());
            changePolicy(admin, "1.00", "0.99").andExpect(status().isUnprocessableContent());
            http.perform(get(ADMIN + "/" + request).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.requestedAmount").value(30))
                    .andExpect(jsonPath("$.requestPolicyVersion").value(before));
        } finally {
            changePolicy(admin, "0.01", "10000000.00").andExpect(status().isOk());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "0.001", "100000000000000000.00", "\"1\""})
    void rejectsInvalidRupees(String amount) throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        create(manager, branch(admin, manager), key(), "{\"requestedAmount\":" + amount + "}")
                .andExpect(status().isBadRequest());
    }

    @Test
    void simultaneousSubmissionsAndDirectSqlAllowOnlyOnePendingRequest() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID branch = branch(admin, manager);
        var results = concurrently(() -> httpStatus(create(manager, branch, key(), REQUEST)),
                () -> httpStatus(create(manager, branch, key(), REQUEST)));
        assertThat(results).containsExactlyInAnyOrder(201, 409);
        assertThat(jdbc.sql("SELECT count(*) FROM branch_funding_request WHERE branch_id = :branch")
                .param("branch", branch).query(Long.class).single()).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO branch_funding_request
                    (id, branch_id, manager_id, assignment_id, create_key_digest, request_policy_version,
                     requested_amount, status, created_at)
                SELECT gen_random_uuid(), branch_id, manager_id, assignment_id, repeat('a', 64), request_policy_version,
                       requested_amount, 'PENDING', created_at
                FROM branch_funding_request WHERE branch_id = :branch
                """).param("branch", branch).update()).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uk_branch_funding_pending");
    }

    @Test
    void upgradesPopulatedConfigurationAndPreservesEarlierPolicyHistory() {
        String schema = "funding_" + UUID.randomUUID().toString().replace("-", "");
        var migrations = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            migrations.target("69").load().migrate();
            jdbc.sql("INSERT INTO " + schema + ".bank_configuration " + """
                    (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                     otp_resend_cooldown_seconds, initial_branch_funding, created_at, updated_at)
                    VALUES (1, 6, 300, 5, 120, 30, 123.45, now(), now())
                    """).update();
            String history = "SELECT to_jsonb(h)::text FROM " + schema + ".configuration_history h"
                    + " WHERE setting_key IN ('branchTransferValidityPolicy','loanValidityPolicy','trustScorePolicy') ORDER BY version";
            List<String> prior = jdbc.sql(history).query(String.class).list();
            var upgraded = migrations.target("70").load();
            assertThat(upgraded.migrate().migrationsExecuted).isOne();
            upgraded.validate();
            assertThat(jdbc.sql(history).query(String.class).list()).isEqualTo(prior);
            assertThat(jdbc.sql("SELECT initial_branch_funding = 123.45 AND "
                    + "(branch_funding_policy->>'minimum')::numeric = 0.01 AND "
                    + "(branch_funding_policy->>'maximum')::numeric = 10000000 FROM " + schema + ".bank_configuration")
                    .query(Boolean.class).single()).isTrue();
            seedHistoricalFundingRequest(schema);
            String snapshot = "SELECT to_jsonb(r)::text FROM " + schema + ".branch_funding_request r";
            String request = jdbc.sql(snapshot).query(String.class).single();

            var settled = migrations.target("71").load();
            assertThat(settled.migrate().migrationsExecuted).isOne();
            settled.validate();
            assertThat(jdbc.sql(snapshot).query(String.class).single()).isEqualTo(request);
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".branch_funding_attempt").query(Long.class).single()).isZero();
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".branch_initial_funding").query(Long.class).single()).isOne();

            var reserved = migrations.target("72").load();
            assertThat(reserved.migrate().migrationsExecuted).isOne();
            reserved.validate();
            assertThat(jdbc.sql(snapshot).query(String.class).single()).isEqualTo(request);
            assertThat(jdbc.sql(history).query(String.class).list()).isEqualTo(prior);
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".branch_decommission_reservation")
                    .query(Long.class).single()).isZero();

            var settlement = migrations.target("73").load();
            assertThat(settlement.migrate().migrationsExecuted).isOne();
            settlement.validate();
            assertThat(jdbc.sql(snapshot).query(String.class).single()).isEqualTo(request);
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".branch_decommission_settlement")
                    .query(Long.class).single()).isZero();

            var completed = migrations.target("74").load();
            assertThat(completed.migrate().migrationsExecuted).isOne();
            completed.validate();
            assertThat(jdbc.sql(snapshot).query(String.class).single()).isEqualTo(request);
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".branch_initial_funding").query(Long.class).single()).isOne();
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private void seedHistoricalFundingRequest(String schema) {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.sql("SET LOCAL search_path TO " + schema).update();
            jdbc.sql("""
                    INSERT INTO user_account (id, login_id, password_hash, role, status, created_at, updated_at)
                    VALUES ('be61da1b-bcb1-48a7-9fd9-45331a377a58', 'legacy-manager', 'fixture-hash',
                            'MANAGER', 'ACTIVE', now(), now());
                    INSERT INTO employee (id, user_account_id, user_account_role, employee_number, full_name, email,
                                          status, created_at, updated_at)
                    VALUES ('be8e27b8-41aa-498e-a4c0-e4b7be3f7813', 'be61da1b-bcb1-48a7-9fd9-45331a377a58',
                            'MANAGER', 'FIXTURE', 'Historical Manager', 'legacy-manager@example.test', 'ACTIVE', now(), now());
                    INSERT INTO branch (id, branch_code, name, address, current_manager_id, status, created_at, updated_at)
                    VALUES ('ca2bf214-68bf-4ece-954f-de973321cd28', 'HISTORICAL', 'Historical Branch', 'Fixture Road',
                            'be8e27b8-41aa-498e-a4c0-e4b7be3f7813', 'ACTIVE', now(), now());
                    INSERT INTO branch_manager_assignment (id, branch_id, manager_id, assigned_at, status)
                    VALUES ('f16151fe-40ab-4027-8f58-3ebeb8e08706', 'ca2bf214-68bf-4ece-954f-de973321cd28',
                            'be8e27b8-41aa-498e-a4c0-e4b7be3f7813', now(), 'ACTIVE');
                    INSERT INTO ledger_account (id, branch_id, account_code, account_name, account_type, status,
                                                balance, created_at, updated_at)
                    VALUES ('3ece2d3a-8bde-4d2f-ba80-cbe603a08f4b', 'ca2bf214-68bf-4ece-954f-de973321cd28',
                            'BRANCH_FUNDS:ca2bf214-68bf-4ece-954f-de973321cd28', 'Branch Funds', 'ASSET', 'ACTIVE', 0, now(), now());
                    INSERT INTO branch_financial_position (branch_id, funding_account_id, customer_deposit_position, created_at, updated_at)
                    VALUES ('ca2bf214-68bf-4ece-954f-de973321cd28', '3ece2d3a-8bde-4d2f-ba80-cbe603a08f4b', 0, now(), now());
                    INSERT INTO financial_transaction
                        (id, transaction_reference, transaction_type, status, amount, transaction_at, created_at, remark)
                    VALUES ('6152417b-ed97-46f3-864c-8ad4bc09c788', 'FT-HISTORICAL-INJECTION', 'CENTRAL_FUND_INJECTION',
                            'SUCCESS', 50.00, now(), now(), 'Historical simulated capital'),
                           ('2e02cf1f-7b1d-4133-92c6-ec5a82671bc5', 'FT-HISTORICAL-OPENING', 'BRANCH_INITIAL_FUNDING',
                            'SUCCESS', 25.01, now(), now(), 'Initial branch funding');
                    INSERT INTO transaction_party (id, financial_transaction_id, party_type, party_reference, display_snapshot)
                    VALUES (gen_random_uuid(), '6152417b-ed97-46f3-864c-8ad4bc09c788', 'CENTRAL_LEDGER', 'CENTRAL_FUNDING', 'Central Ledger'),
                           (gen_random_uuid(), '2e02cf1f-7b1d-4133-92c6-ec5a82671bc5', 'CENTRAL_LEDGER', 'CENTRAL_FUNDING', 'Central Ledger'),
                           (gen_random_uuid(), '2e02cf1f-7b1d-4133-92c6-ec5a82671bc5', 'BRANCH',
                            'ca2bf214-68bf-4ece-954f-de973321cd28', 'Historical Branch');
                    INSERT INTO ledger_entry (id, financial_transaction_id, ledger_account_id, entry_type, amount, entry_at)
                    VALUES (gen_random_uuid(), '6152417b-ed97-46f3-864c-8ad4bc09c788', '00000000-0000-4000-8000-000000000001', 'DEBIT', 50.00, now()),
                           (gen_random_uuid(), '6152417b-ed97-46f3-864c-8ad4bc09c788', '00000000-0000-4000-8000-000000000002', 'CREDIT', 50.00, now()),
                           (gen_random_uuid(), '2e02cf1f-7b1d-4133-92c6-ec5a82671bc5', '00000000-0000-4000-8000-000000000001', 'CREDIT', 25.01, now()),
                           (gen_random_uuid(), '2e02cf1f-7b1d-4133-92c6-ec5a82671bc5', '3ece2d3a-8bde-4d2f-ba80-cbe603a08f4b', 'DEBIT', 25.01, now());
                    UPDATE ledger_account SET balance = CASE account_code
                        WHEN 'CENTRAL_FUNDING' THEN 24.99 WHEN 'SYSTEM_CAPITAL' THEN 50.00 ELSE 25.01 END
                    WHERE account_code IN ('CENTRAL_FUNDING', 'SYSTEM_CAPITAL', 'BRANCH_FUNDS:ca2bf214-68bf-4ece-954f-de973321cd28');
                    INSERT INTO central_ledger_movement (financial_transaction_id, previous_balance, resulting_balance)
                    VALUES ('6152417b-ed97-46f3-864c-8ad4bc09c788', 0, 50.00), ('2e02cf1f-7b1d-4133-92c6-ec5a82671bc5', 50.00, 24.99);
                    INSERT INTO branch_financial_movement (id, financial_transaction_id, branch_id, position_type, direction,
                                                           amount, previous_position, resulting_position)
                    VALUES (gen_random_uuid(), '2e02cf1f-7b1d-4133-92c6-ec5a82671bc5', 'ca2bf214-68bf-4ece-954f-de973321cd28',
                            'BRANCH_FUNDS', 'INCREASE', 25.01, 0, 25.01);
                    INSERT INTO branch_initial_funding (branch_id, financial_transaction_id, assignment_id, branch_name, branch_address)
                    VALUES ('ca2bf214-68bf-4ece-954f-de973321cd28', '2e02cf1f-7b1d-4133-92c6-ec5a82671bc5',
                            'f16151fe-40ab-4027-8f58-3ebeb8e08706', 'Historical Branch', 'Fixture Road');
                    INSERT INTO branch_funding_request (id, branch_id, manager_id, assignment_id, create_key_digest,
                                                        request_policy_version, requested_amount, status, created_at)
                    SELECT gen_random_uuid(), 'ca2bf214-68bf-4ece-954f-de973321cd28', 'be8e27b8-41aa-498e-a4c0-e4b7be3f7813',
                           'f16151fe-40ab-4027-8f58-3ebeb8e08706', repeat('a', 64), version, 40.00, 'PENDING', now()
                    FROM configuration_history WHERE setting_key = 'branchFundingPolicy';
                    """).update();
        });
    }

    @Test
    void postsExactBalancesAndReadsBothSidesWhilePreservingDeposits() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID branch = branch(admin, manager);
        inject(admin, "48.37").andExpect(status().isCreated());
        BigDecimal funds = balance("BRANCH_FUNDS:" + branch);
        BigDecimal central = balance("CENTRAL_FUNDING");
        BigDecimal capital = balance("SYSTEM_CAPITAL");
        BigDecimal deposits = deposits(branch);
        UUID id = created(manager, branch, key(), REQUEST);
        String branchPath = "/api/v1/manager/branches/" + branch;
        http.perform(get(branchPath + "/work-queue").header(HttpHeaders.AUTHORIZATION, bearer(manager)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalPending").value(0));
        http.perform(get(branchPath + "/financial-position").header(HttpHeaders.AUTHORIZATION, bearer(manager)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.branchFunds").value(funds.doubleValue()))
                .andExpect(jsonPath("$.customerDepositPosition").value(deposits.doubleValue()));
        String receiptKey = key();
        var approved = decide(admin, id, receiptKey, approve("18.32")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED")).andExpect(jsonPath("$.requestedAmount").value(30))
                .andExpect(jsonPath("$.approvedAmount").value(18.32))
                .andExpect(jsonPath("$.decidedBy").value(admin.accountId().toString()))
                .andReturn().getResponse().getContentAsString();
        String reference = json.readTree(approved).path("transactionReference").stringValue();
        assertThat(decide(admin, id, receiptKey, approve("18.320")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).isEqualTo(approved);
        decide(admin, id, receiptKey, approve("18.33")).andExpect(status().isConflict());
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(central.subtract(new BigDecimal("18.32")));
        assertThat(balance("BRANCH_FUNDS:" + branch)).isEqualByComparingTo(funds.add(new BigDecimal("18.32")));
        assertThat(balance("SYSTEM_CAPITAL")).isEqualByComparingTo(capital);
        assertThat(deposits(branch)).isEqualByComparingTo(deposits);
        http.perform(get(branchPath + "/financial-position").header(HttpHeaders.AUTHORIZATION, bearer(manager)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.branchFunds").value(funds.add(new BigDecimal("18.32")).doubleValue()))
                .andExpect(jsonPath("$.customerDepositPosition").value(deposits.doubleValue()));
        assertThat(attemptCount(id, "SUCCESS")).isOne();
        assertThat(auditCount(id, "BRANCH_FUNDING_REQUEST_APPROVED")).isOne();

        http.perform(get(CENTRAL + "/movements").param("type", "BRANCH_FUNDING_APPROVAL")
                .header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[?(@.transactionReference == '%s')].direction", reference)
                        .value(org.hamcrest.Matchers.contains("DECREASE")));
        http.perform(get("/api/v1/manager/branches/" + branch + "/financial-movements")
                .param("movementType", "BRANCH_FUNDING_APPROVAL").header(HttpHeaders.AUTHORIZATION, bearer(manager)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].transactionReference").value(reference))
                .andExpect(jsonPath("$.items[0].direction").value("INCREASE"));
        http.perform(get(ADMIN + "/" + id).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.transactionReference").value(reference));
        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE branch_financial_movement SET amount = amount + 1
                WHERE financial_transaction_id = (SELECT event_id FROM branch_funding_request WHERE id = :id)
                """).param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE branch_funding_request SET status = 'PENDING' WHERE id = :id
                """).param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);

        expireReceipts();
        decide(admin, id, receiptKey, approve("18.32")).andExpect(status().isConflict());
        decide(admin, id, key(), approve("18.32")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BRANCH_FUNDING_REQUEST_RESOLVED"));
        assertThat(attemptCount(id, "SUCCESS")).isOne();
        created(manager, branch, key(), REQUEST);
    }

    @Test
    void retainsShortfallAndAllowsNewKeyToSpendExactlyAvailableCapacity() throws Exception {
        var manager = identity(UserRole.MANAGER);
        var admin = identity(UserRole.ADMIN);
        UUID branch = branch(admin, manager);
        var otherAdmin = identity(UserRole.ADMIN);
        inject(admin, "41.11").andExpect(status().isCreated());
        BigDecimal available = balance("CENTRAL_FUNDING");
        BigDecimal originalFunds = balance("BRANCH_FUNDS:" + branch);
        BigDecimal attempted = available.add(new BigDecimal("0.01"));
        UUID id = created(manager, branch, key(), REQUEST);
        String failedKey = key();
        decide(admin, id, failedKey, approve(attempted.toPlainString())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_CENTRAL_LEDGER_FUNDS"));
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(available);
        assertThat(balance("BRANCH_FUNDS:" + branch)).isEqualByComparingTo(originalFunds);
        assertThat(attemptCount(id, "FAILED")).isOne();
        assertThat(attemptCount(id, "SUCCESS")).isZero();
        // Posting time honors the seeded ledger timestamp even when the test clock is earlier.
        var postingDay = LocalDate.ofInstant(jdbc.sql("SELECT updated_at FROM ledger_account WHERE account_code = 'CENTRAL_FUNDING'")
                .query(OffsetDateTime.class).single().toInstant(), ZoneId.of("Asia/Kolkata"));
        String dashboard = "/api/v1/admin/dashboard/branches/" + branch + "/financial?from=" + postingDay + "&until=" + postingDay;
        http.perform(get(dashboard).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activity.approvedAdditionalFunding.count").value(0))
                .andExpect(jsonPath("$.activity.approvedAdditionalFunding.amount").value(0));
        http.perform(get(ADMIN + "/" + id).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));

        inject(otherAdmin, "0.01").andExpect(status().isCreated());
        decide(admin, id, failedKey, approve(attempted.toPlainString())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_CENTRAL_LEDGER_FUNDS"));
        expireReceipts();
        decide(admin, id, failedKey, approve(attempted.toPlainString())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        decide(admin, id, key(), approve(attempted.toPlainString())).andExpect(status().isOk())
                .andExpect(jsonPath("$.approvedAmount").value(attempted.doubleValue()));
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo("0.00");
        assertThat(balance("BRANCH_FUNDS:" + branch)).isEqualByComparingTo(originalFunds.add(attempted));
        assertThat(attemptCount(id, "FAILED")).isOne();
        assertThat(attemptCount(id, "SUCCESS")).isOne();
        http.perform(get(dashboard).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activity.approvedAdditionalFunding.count").value(1))
                .andExpect(jsonPath("$.activity.approvedAdditionalFunding.amount").value(attempted.doubleValue()))
                .andExpect(jsonPath("$.positions.branchFunds").value(originalFunds.add(attempted).doubleValue()));
        String activity = "/api/v1/admin/dashboard/financial-activity?from=" + postingDay + "&until=" + postingDay
                + "&branchId=" + branch + "&transactionType=BRANCH_FUNDING_APPROVAL";
        for (String result : List.of("SUCCESS", "FAILED")) {
            http.perform(get(activity + "&status=" + result).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                    .andExpect(jsonPath("$.items[0].amount").value(attempted.doubleValue()))
                    .andExpect(jsonPath("$.items[0].status").value(result))
                    .andExpect(jsonPath("$.items[0].branchIds[0]").value(branch.toString()))
                    .andExpect(jsonPath("$.items[0].fundingRequestId").value(id.toString()));
        }
        String window = "?from=" + postingDay + "&until=" + postingDay;
        var bank = json.readTree(http.perform(get("/api/v1/admin/dashboard/financial-summary" + window)
                .header(HttpHeaders.AUTHORIZATION, bearer(admin))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("activity").path("approvedAdditionalFunding");
        var approvals = json.readTree(http.perform(get("/api/v1/admin/dashboard/financial-activity" + window
                + "&transactionType=BRANCH_FUNDING_APPROVAL&pageSize=100").header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(approvals.path("totalElements").asLong()).isEqualTo(bank.path("count").asLong());
        assertThat(approvals.path("items").valueStream().map(item -> item.path("amount").decimalValue())
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(bank.path("amount").decimalValue());
    }

    @Test
    void rejectionIsRoleRestrictedStrictAndAllowsSubsequentRequest() throws Exception {
        var manager = identity(UserRole.MANAGER);
        var admin = identity(UserRole.ADMIN);
        UUID branch = branch(admin, manager);
        UUID id = created(manager, branch, key(), REQUEST);
        String reject = """
                {"decision":"REJECT","reason":" Revisit the lending forecast "}
                """;
        decide(manager, id, key(), reject).andExpect(status().isForbidden());
        decide(identity(UserRole.CUSTOMER), id, key(), reject).andExpect(status().isForbidden());
        decide(admin, id, key(), "{\"decision\":\"REJECT\",\"approvedAmount\":null,\"reason\":\"No\"}")
                .andExpect(status().isBadRequest());
        decide(admin, id, key(), "{\"decision\":\"REJECT\",\"reason\":\" \"}")
                .andExpect(status().isBadRequest());
        decide(admin, id, key(), "{\"decision\":\"APPROVE\"}").andExpect(status().isBadRequest());
        String receipt = key();
        decide(admin, id, receipt, reject).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.decisionReason").value("Revisit the lending forecast"))
                .andExpect(jsonPath("$.transactionReference").doesNotExist());
        decide(admin, id, receipt, reject).andExpect(status().isOk());
        var stale = bearer(admin);
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", admin.accountId()).update();
        http.perform(post(ADMIN + "/" + id + "/decision").header(HttpHeaders.AUTHORIZATION, stale)
                .header("Idempotency-Key", receipt).contentType(MediaType.APPLICATION_JSON).content(reject))
                .andExpect(status().isUnauthorized());
        assertThat(attemptCount(id, "SUCCESS")).isZero();
        assertThat(attemptCount(id, "FAILED")).isZero();
        assertThat(auditCount(id, "BRANCH_FUNDING_REQUEST_REJECTED")).isOne();
        created(manager, branch, key(), REQUEST);
    }

    @Test
    void differentAdminDecisionsOnTheSameRequestCommitAtMostOneTransition() throws Exception {
        var first = identity(UserRole.ADMIN);
        var second = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID branch = branch(first, manager);
        UUID id = created(manager, branch, key(), REQUEST);
        inject(first, "30.00").andExpect(status().isCreated());
        var results = concurrently(() -> httpStatus(decide(first, id, key(), approve("30.00"))),
                () -> httpStatus(decide(second, id, key(), "{\"decision\":\"REJECT\",\"reason\":\"Review forecast\"}")));
        assertThat(results).containsExactlyInAnyOrder(200, 409);
        assertThat(auditCount(id, "BRANCH_FUNDING_REQUEST_APPROVED")
                + auditCount(id, "BRANCH_FUNDING_REQUEST_REJECTED")).isOne();
    }

    @Test
    void concurrentBranchesCannotOversubscribeCentralFunds() throws Exception {
        var first = identity(UserRole.ADMIN);
        var second = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID branch = branch(first, manager);
        UUID other = branch(second, manager);
        UUID a = created(manager, branch, key(), REQUEST);
        UUID b = created(manager, other, key(), REQUEST);
        inject(first, "32.11").andExpect(status().isCreated());
        BigDecimal central = balance("CENTRAL_FUNDING");
        BigDecimal before = balance("BRANCH_FUNDS:" + branch).add(balance("BRANCH_FUNDS:" + other));
        String body = approve(central.toPlainString());
        var results = concurrently(() -> httpStatus(decide(first, a, key(), body)),
                () -> httpStatus(decide(second, b, key(), body)));
        assertThat(results).containsExactlyInAnyOrder(200, 409);
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo("0.00");
        assertThat(balance("BRANCH_FUNDS:" + branch).add(balance("BRANCH_FUNDS:" + other)))
                .isEqualByComparingTo(before.add(central));
        assertThat(attemptCount(a, "FAILED") + attemptCount(b, "FAILED")).isOne();
        assertThat(attemptCount(a, "SUCCESS") + attemptCount(b, "SUCCESS")).isOne();
    }

    @Test
    void openingAllocationAndFundingDecisionCompeteForExistingCentralCapacity() throws Exception {
        var approver = identity(UserRole.ADMIN);
        var opener = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID target = branch(approver, manager);
        UUID request = created(manager, target, key(), REQUEST);
        inject(approver, "25.01").andExpect(status().isCreated());
        BigDecimal central = balance("CENTRAL_FUNDING");
        BigDecimal funds = balance("BRANCH_FUNDS:" + target);
        var results = concurrently(() -> httpStatus(decide(approver, request, key(), approve(central.toPlainString()))),
                () -> httpStatus(openBranch(opener, manager)));
        if (results.getFirst() == 200) {
            assertThat(results.getLast()).isEqualTo(409);
            assertThat(balance("BRANCH_FUNDS:" + target)).isEqualByComparingTo(funds.add(central));
            assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo("0");
        } else {
            assertThat(results).containsExactly(409, 201);
            assertThat(balance("BRANCH_FUNDS:" + target)).isEqualByComparingTo(funds);
            assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(central.subtract(new BigDecimal("25.01")));
        }
    }

    @Test
    void newerPolicyAndBranchStateProtectThePendingRequest() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID branch = branch(admin, manager);
        UUID id = created(manager, branch, key(), REQUEST);
        inject(admin, "30.00").andExpect(status().isCreated());
        try {
            changePolicy(admin, "0.01", "29.99").andExpect(status().isOk());
            decide(admin, id, key(), approve("30.00")).andExpect(status().isUnprocessableContent());
            jdbc.sql("UPDATE ledger_account SET status = 'INACTIVE' WHERE account_code = :code")
                    .param("code", "BRANCH_FUNDS:" + branch).update();
            decide(admin, id, key(), approve("29.99")).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("FINANCIAL_OPERATION_FAILED"));
            jdbc.sql("UPDATE ledger_account SET status = 'ACTIVE' WHERE account_code = :code")
                    .param("code", "BRANCH_FUNDS:" + branch).update();
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("""
                        UPDATE branch_manager_assignment SET status = 'ENDED', ended_at = assigned_at
                        WHERE branch_id = :id AND status = 'ACTIVE'
                        """).param("id", branch).update();
                jdbc.sql("UPDATE branch SET status = 'CLOSED' WHERE id = :id").param("id", branch).update();
            });
            decide(admin, id, key(), approve("1.00")).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("BRANCH_FUNDING_BRANCH_UNAVAILABLE"));
            create(manager, branch, key(), REQUEST).andExpect(status().isForbidden());
            assertThat(attemptCount(id, "SUCCESS")).isZero();
            assertThat(attemptCount(id, "FAILED")).isZero();
        } finally {
            changePolicy(admin, "0.01", "10000000.00").andExpect(status().isOk());
        }
    }

    @Test
    void rejectsForeignApprovalLinkAndRollsBackAfterAnAuditFailure() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID branch = branch(admin, manager);
        UUID id = created(manager, branch, key(), REQUEST);
        inject(admin, "30.00").andExpect(status().isCreated());
        BigDecimal initial = balance("BRANCH_FUNDS:" + branch);
        BigDecimal central = balance("CENTRAL_FUNDING");

        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE branch_funding_request r SET status = 'APPROVED', decided_by = :admin,
                    approved_amount = requested_amount, decided_at = created_at, decision_policy_version = request_policy_version,
                    event_id = i.financial_transaction_id
                FROM branch_initial_funding i WHERE r.id = :request AND i.branch_id = r.branch_id
                """).param("admin", admin.accountId()).param("request", id).update())
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("same-transaction funding attempt");

        jdbc.sql("""
                CREATE FUNCTION fail_funding_audit_fixture() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'Funding audit fixture' USING ERRCODE = '23514';
                END;
                $$
                """).update();
        String receipt = key();
        try {
            jdbc.sql("""
                    CREATE TRIGGER fail_funding_audit_fixture BEFORE INSERT ON audit_log
                    FOR EACH ROW WHEN (NEW.action = 'BRANCH_FUNDING_REQUEST_APPROVED')
                    EXECUTE FUNCTION fail_funding_audit_fixture()
                    """).update();
            decide(admin, id, receipt, approve("30.00")).andExpect(status().isInternalServerError());
        } finally {
            jdbc.sql("DROP TRIGGER fail_funding_audit_fixture ON audit_log").update();
            jdbc.sql("DROP FUNCTION fail_funding_audit_fixture()").update();
        }
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(central);
        assertThat(balance("BRANCH_FUNDS:" + branch)).isEqualByComparingTo(initial);
        assertThat(attemptCount(id, "SUCCESS")).isZero();
        assertThat(auditCount(id, "BRANCH_FUNDING_REQUEST_APPROVED")).isZero();
        decide(admin, id, receipt, approve("30.00")).andExpect(status().isOk());
    }

    private ResultActions decide(Identity admin, UUID id, String key, String body) throws Exception {
        return http.perform(post(ADMIN + "/" + id + "/decision").header(HttpHeaders.AUTHORIZATION, bearer(admin))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String approve(String amount) {
        return "{\"decision\":\"APPROVE\",\"approvedAmount\":" + amount + "}";
    }

    private BigDecimal balance(String code) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = :code")
                .param("code", code).query(BigDecimal.class).single();
    }

    private UUID notice(Identity recipient, UUID reference, NotificationType type) {
        return jdbc.sql("SELECT id FROM notification WHERE recipient_id = :user AND reference_id = :ref AND type = :type")
                .param("user", recipient.accountId()).param("ref", reference).param("type", type.name()).query(UUID.class).single();
    }

    private BigDecimal deposits(UUID branch) {
        return jdbc.sql("SELECT customer_deposit_position FROM branch_financial_position WHERE branch_id = :id")
                .param("id", branch).query(BigDecimal.class).single();
    }

    private long attemptCount(UUID request, String status) {
        return jdbc.sql("""
                SELECT count(*) FROM branch_funding_attempt a JOIN financial_transaction f ON f.id = a.financial_transaction_id
                WHERE a.request_id = :id AND f.status = :status
                """).param("id", request).param("status", status).query(Long.class).single();
    }

    private long auditCount(UUID request, String action) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :id AND action = :action")
                .param("id", request.toString()).param("action", action).query(Long.class).single();
    }

    private void expireReceipts() {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            while (cleanup.deleteExpiredBatch(NOW.plus(150, ChronoUnit.DAYS), 100) == 100) {
                // The production cleanup API uses bounded batches.
            }
        });
    }

    private ResultActions changePolicy(Identity admin, String minimum, String maximum) throws Exception {
        long version = json.readTree(http.perform(get(POLICY).header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("version").asLong();
        return http.perform(patch(POLICY).header(HttpHeaders.AUTHORIZATION, bearer(admin)).header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"value":{"minimum":%s,"maximum":%s},"expectedVersion":%d,"reason":"Test funding limits"}
                        """.formatted(minimum, maximum, version)));
    }

    private UUID branch(Identity admin, Identity manager) throws Exception {
        inject(admin, "25.01").andExpect(status().isCreated());
        var response = openBranch(admin, manager).andExpect(status().isCreated()).andReturn().getResponse();
        return UUID.fromString(json.readTree(response.getContentAsString()).path("branchId").stringValue());
    }

    private ResultActions openBranch(Identity admin, Identity manager) throws Exception {
        return http.perform(post("/api/v1/admin/branches").header(HttpHeaders.AUTHORIZATION, bearer(admin))
                .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON).content("""
                        {"branchCode":"BR-%s","name":"Test Branch","location":{"address":"10 Test Road"},"managerId":"%s"}
                        """.formatted(key().substring(0, 12).toUpperCase(java.util.Locale.ROOT), manager.employeeId())));
    }

    private ResultActions inject(Identity admin, String amount) throws Exception {
        return http.perform(post(CENTRAL + "/injections").header(HttpHeaders.AUTHORIZATION, bearer(admin))
                .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":" + amount + ",\"reason\":\"Test central capacity\"}"));
    }

    private UUID created(Identity manager, UUID branch, String key, String body) throws Exception {
        var response = create(manager, branch, key, body).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING")).andReturn().getResponse();
        return UUID.fromString(json.readTree(response.getContentAsString()).path("requestId").stringValue());
    }

    private ResultActions create(Identity actor, UUID branch, String key, String body) throws Exception {
        return http.perform(post(managerPath(branch)).header(HttpHeaders.AUTHORIZATION, bearer(actor))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private Identity identity(UserRole role) {
        return new TransactionTemplate(transactions).execute(tx -> {
            String label = UUID.randomUUID().toString().substring(0, 24);
            var account = UserAccount.create("test-" + label, "test-only-hash", role, NOW);
            entities.persist(account);
            if (role == UserRole.CUSTOMER) {
                return new Identity(account.getId(), null, role);
            }
            var employee = Employee.create(account, label, "Test Employee", label + "@example.test", NOW);
            entities.persist(employee);
            return new Identity(account.getId(), employee.getId(), role);
        });
    }

    private String bearer(Identity identity) {
        return "Bearer " + tokens.issueAccessToken(identity.accountId(), identity.role()).tokenValue();
    }

    private static String managerPath(UUID branch) {
        return "/api/v1/manager/branches/" + branch + "/funding-requests";
    }

    private static int httpStatus(ResultActions response) {
        return response.andReturn().getResponse().getStatus();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String testKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static <T> List<T> concurrently(Callable<T> first, Callable<T> second) throws Exception {
        var barrier = new CyclicBarrier(3);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return first.call(); });
            var b = executor.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return second.call(); });
            barrier.await(10, TimeUnit.SECONDS);
            return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        }
    }

    private record Identity(UUID accountId, UUID employeeId, UserRole role) {}

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedTime {
        @Bean @Primary Clock fundingTestClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}
