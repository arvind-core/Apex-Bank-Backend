package com.apexbank.modules.adminaudit.api;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.adminaudit.application.AuditExportWorker;
import com.apexbank.modules.adminaudit.infrastructure.persistence.AuditExportStore;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.customer.application.photo.ProfilePhotoStorage;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"apexbank.auth.jwt.enabled=true", "apexbank.organization.http-enabled=true"})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, AuditExportHttpIntegrationTest.TestClock.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AuditExportHttpIntegrationTest {
    private static final String ROOT = "/api/v1/admin/audit-logs";
    @Autowired private MockMvc http;
    @Autowired private JdbcClient jdbc;
    @Autowired private JsonMapper json;
    @Autowired private EntityManager entities;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private TokenOperations tokens;
    @Autowired private MutableClock clock;
    @Autowired private AuditExportWorker worker;
    @Autowired private AuditExportStore store;
    @MockitoBean private ProfilePhotoStorage storage;

    @DynamicPropertySource
    static void jwt(DynamicPropertyRegistry registry) {
        String access = testKey();
        String refresh = testKey();
        registry.add("apexbank.auth.jwt.access-signing-key", () -> access);
        registry.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
    }

    @BeforeEach
    void isolatedQueue() {
        clock.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
        jdbc.sql("DELETE FROM audit_export").update();
    }

    @Test
    void excludesConcurrentUncommittedEventsAndReplaysWithoutReselection() throws Exception {
        var admin = actor(UserRole.ADMIN);
        var other = actor(UserRole.ADMIN);
        String kind = kind();
        Instant eventAt = clock.instant().minusSeconds(60);
        String entity = " \u0001\u200b=संदर्भ,\"雪\"\r\n";
        UUID first = insert(kind, entity, eventAt);
        UUID second = insert(kind, "newer", eventAt.plusSeconds(1));
        String before = sourceRow(first);
        var staged = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        String path;
        try (var pool = Executors.newSingleThreadExecutor()) {
            var concurrent = pool.submit(() -> new TransactionTemplate(transactions).execute(transaction -> {
                UUID later = insert(kind, "concurrent", eventAt);
                staged.countDown();
                await(release);
                return later;
            }));
            try {
                await(staged);
                path = accept(admin, "sealed", payload(kind)).path("statusPath").asText();
            } finally {
                release.countDown();
            }
            assertThat(concurrent.get(8, TimeUnit.SECONDS)).isNotEqualTo(first);
        }
        UUID id = exportId(path);
        assertThat(selection(id)).containsExactly(second, first);
        assertThat(accept(admin, "sealed", payload(kind).replace("Z\"", "+00:00\""))
                .path("exportId").asText()).isEqualTo(id.toString());
        assertThat(selection(id)).containsExactly(second, first);
        send(admin, submit("sealed", payload(kind())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        send(other, get(path)).andExpect(status().isNotFound());
        send(other, get(path + "/download")).andExpect(status().isNotFound());
        send(admin, get(path + "/download")).andExpect(status().isConflict());

        worker.runBatch();
        send(admin, get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"));
        String csv = download(admin, path);
        assertThat(csv).contains(first.toString(), "' \u0001\u200b=संदर्भ,\"\"雪\"\"\r\n").doesNotContain("concurrent");
        assertThat(csv.indexOf(second.toString())).isLessThan(csv.indexOf(first.toString()));
        assertThat(download(admin, path)).isEqualTo(csv);
        assertThat(auditCount(id, "AUDIT_EXPORT_REQUESTED")).isEqualTo(1);
        assertThat(auditCount(id, "AUDIT_EXPORT_DOWNLOAD_AUTHORIZED")).isEqualTo(2);
        assertThat(sourceRow(first)).isEqualTo(before);
        verifyNoInteractions(storage);
    }

    @Test
    void validatesOriginInputSecurityAndCurrentEligibility() throws Exception {
        var admin = actor(UserRole.ADMIN);
        var manager = actor(UserRole.MANAGER);
        UUID event = insert(kind(), "safe-ref", clock.instant().minusSeconds(60));
        http.perform(get(ROOT)).andExpect(status().isUnauthorized());
        send(manager, get(ROOT)).andExpect(status().isForbidden());
        send(admin, delete(ROOT + "/" + event)).andExpect(status().isForbidden());
        send(admin, get(ROOT + "/" + event)).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.event.entityId").value("safe-ref"));
        send(admin, get(ROOT + "/" + UUID.randomUUID())).andExpect(status().isNotFound());
        send(admin, get(ROOT).param("page", "1", "2")).andExpect(status().isBadRequest());
        send(admin, get(ROOT).param("unexpected", "true")).andExpect(status().isBadRequest());
        send(admin, get(ROOT).param("from", "2026-11-24T00:00:00")).andExpect(status().isBadRequest());
        send(admin, get(ROOT).header(HttpHeaders.ORIGIN, "https://other.example.test")).andExpect(status().isForbidden());
        send(admin, submit("cross-origin", payload(kind())).header("Sec-Fetch-Site", "cross-site"))
                .andExpect(status().isForbidden());
        send(admin, post(ROOT + "/export").contentType(MediaType.APPLICATION_JSON).content(payload(kind())))
                .andExpect(status().isBadRequest());
        send(admin, submit("duplicate", payload(kind()).replace("\"format\":\"CSV\"", "\"format\":\"CSV\",\"format\":\"CSV\"")))
                .andExpect(status().isBadRequest());
        send(admin, submit("wide", """
                {"format":"CSV","from":"2026-01-01T00:00:00Z","to":"2026-02-02T00:00:00Z"}
                """)).andExpect(status().isUnprocessableContent());

        String path = accept(admin, "revoked", payload(kind())).path("statusPath").asText();
        worker.runBatch();
        jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE user_account_id = :id").param("id", admin.id()).update();
        send(admin, get(path)).andExpect(status().isUnauthorized());
        send(admin, get(path + "/download")).andExpect(status().isUnauthorized());
        assertThat(auditCount(exportId(path), "AUDIT_EXPORT_DOWNLOAD_AUTHORIZED")).isZero();
    }

    @Test
    void emptyAndExpiredSelectionsRetainReceiptsWithoutRestoringAccess() throws Exception {
        var admin = actor(UserRole.ADMIN);
        Instant accepted = clock.instant();
        String original = payload(kind());
        String path = accept(admin, "empty", original).path("statusPath").asText();
        UUID id = exportId(path);
        assertThat(selection(id)).isEmpty();
        worker.runBatch();
        assertThat(download(admin, path))
                .isEqualTo("auditLogId,actorId,role,branchId,entityType,entityId,action,createdAt\r\n");

        clock.set(accepted.plusSeconds(900));
        var refreshed = new Actor(admin.id(), bearer(admin.id(), UserRole.ADMIN));
        send(refreshed, get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("EXPIRED"));
        send(refreshed, get(path + "/download")).andExpect(status().isGone());
        worker.runBatch();
        assertThat(jobCount(admin.id())).isZero();
        send(refreshed, get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("EXPIRED"));
        send(refreshed, get(path + "/download")).andExpect(status().isGone());
        assertThat(accept(refreshed, "empty", original).path("status").asText()).isEqualTo("EXPIRED");
        assertThat(auditCount(id, "AUDIT_EXPORT_REQUESTED")).isEqualTo(1);
        assertThat(jobCount(admin.id())).isZero();
    }

    @Test
    void snapshotExcludesItsOwnReceiptEvenWhenTheReceiptMatchesTheFilters() throws Exception {
        var admin = actor(UserRole.ADMIN);
        String payload = """
                {"format":"CSV","from":"%s","to":"%s","actorId":"%s","action":"AUDIT_EXPORT_REQUESTED"}
                """.formatted(clock.instant().minusSeconds(60), clock.instant().plusSeconds(60), admin.id());
        UUID id = exportId(accept(admin, "own-receipt", payload).path("statusPath").asText());
        assertThat(selection(id)).isEmpty();
        assertThat(auditCount(id, "AUDIT_EXPORT_REQUESTED")).isEqualTo(1);
    }

    @Test
    void rowLimitRejectsBeforeAcceptanceAndByteLimitFailsPreflight() throws Exception {
        var admin = actor(UserRole.ADMIN);
        String kind = kind();
        bulk(kind, 5001, false);
        send(admin, submit("limit", payload(kind))).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("AUDIT_EXPORT_ROW_LIMIT"));
        assertThat(jobCount(admin.id())).isZero();
        assertThat(requestCount(admin.id())).isZero();

        String wide = "𐐀".repeat(100);
        bulk(wide, 5000, true);
        String path = accept(admin, "bytes", payload(wide)).path("statusPath").asText();
        assertThat(selection(exportId(path))).hasSize(5000);
        worker.runBatch();
        send(admin, get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureCode").value("CSV_LIMIT_EXCEEDED"));
        send(admin, get(path + "/download")).andExpect(status().isConflict());
    }

    @Test
    void staleWorkersCannotFinishNewLeasesAndAttemptsAreCapped() throws Exception {
        var admin = actor(UserRole.ADMIN);
        String path = accept(admin, "restart", payload(kind())).path("statusPath").asText();
        Instant start = clock.instant();
        var first = store.claim(start, start.plusSeconds(30)).orElseThrow();
        worker.runBatch();
        send(admin, get(path)).andExpect(jsonPath("$.status").value("PENDING"));
        clock.set(start.plusSeconds(30));
        var second = store.claim(clock.instant(), clock.instant().plusSeconds(30)).orElseThrow();
        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.attempt()).isEqualTo(2);
        store.finish(first, clock.instant(), null);
        send(admin, get(path)).andExpect(jsonPath("$.status").value("PENDING"));
        clock.set(start.plusSeconds(60));
        worker.runBatch();
        send(admin, get(path)).andExpect(jsonPath("$.status").value("READY"));

        String exhausted = accept(admin, "exhausted", payload(kind())).path("statusPath").asText();
        for (int attempt = 1; attempt <= 3; attempt++) {
            var lease = store.claim(clock.instant(), clock.instant().plusSeconds(30)).orElseThrow();
            assertThat(lease.attempt()).isEqualTo(attempt);
            clock.set(clock.instant().plusSeconds(30));
        }
        worker.runBatch();
        send(admin, get(exhausted)).andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureCode").value("RETRIES_EXHAUSTED"));
    }

    @Test
    void rollsBackAcceptanceAndRefusesToIssueBytesWhenAuditPersistenceFails() throws Exception {
        var admin = actor(UserRole.ADMIN);
        var other = actor(UserRole.ADMIN);
        String body = payload(kind());
        String path = accept(admin, "issue", body).path("statusPath").asText();
        worker.runBatch();
        jdbc.sql("""
                ALTER TABLE audit_log ADD CONSTRAINT fail_export_audit_fixture
                CHECK (action NOT IN ('AUDIT_EXPORT_REQUESTED', 'AUDIT_EXPORT_DOWNLOAD_AUTHORIZED')) NOT VALID
                """).update();
        try {
            send(admin, get(path + "/download")).andExpect(status().isInternalServerError())
                    .andExpect(request().asyncNotStarted()).andExpect(header().doesNotExist(HttpHeaders.CONTENT_DISPOSITION));
            send(other, submit("fail", body)).andExpect(status().isInternalServerError());
            assertThat(jobCount(other.id())).isZero();
            assertThat(requestCount(other.id())).isZero();
            assertThat(jdbc.sql("SELECT count(*) FROM idempotency_record WHERE user_account_id = :id")
                    .param("id", other.id()).query(Long.class).single()).isZero();
        } finally {
            jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT fail_export_audit_fixture").update();
        }
        assertThat(auditCount(exportId(path), "AUDIT_EXPORT_DOWNLOAD_AUTHORIZED")).isZero();
        accept(other, "fail", body);
    }

    private JsonNode accept(Actor admin, String key, String body) throws Exception {
        MvcResult result = send(admin, submit(key, body)).andExpect(status().isAccepted())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store")).andReturn();
        JsonNode receipt = json.readTree(result.getResponse().getContentAsByteArray());
        assertThat(result.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo(receipt.path("statusPath").asText());
        return receipt;
    }

    private String download(Actor actor, String path) throws Exception {
        MvcResult result = send(actor, get(path + "/download")).andExpect(request().asyncStarted()).andReturn();
        return http.perform(asyncDispatch(result)).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"audit-logs.csv\""))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private ResultActions send(Actor actor, MockHttpServletRequestBuilder request) throws Exception {
        return http.perform(request.header(HttpHeaders.AUTHORIZATION, actor.bearer()));
    }

    private MockHttpServletRequestBuilder submit(String key, String body) {
        return post(ROOT + "/export").contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", key).content(body);
    }

    private String payload(String kind) {
        return """
                {"format":"CSV","from":"%s","to":"%s","entityType":"%s"}
                """.formatted(clock.instant().minusSeconds(3600), clock.instant().plusSeconds(3600), kind);
    }

    private UUID insert(String kind, String reference, Instant at) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO audit_log (id, action, entity_type, entity_id, created_at)
                VALUES (:id, 'FIXTURE', :kind, :reference, :at)
                """).param("id", id).param("kind", kind).param("reference", reference)
                .param("at", at.atOffset(ZoneOffset.UTC)).update();
        return id;
    }

    private void bulk(String kind, int count, boolean wide) {
        jdbc.sql("""
                INSERT INTO audit_log (id, action, entity_type, entity_id, created_at)
                SELECT gen_random_uuid(), :action, :kind, :reference, :at
                FROM generate_series(1, :count)
                """).param("kind", kind).param("count", count).param("action", wide ? "𐐀".repeat(100) : "FIXTURE")
                .param("reference", wide ? "𐐀".repeat(128) : "fixture")
                .param("at", clock.instant().minusSeconds(60).atOffset(ZoneOffset.UTC)).update();
    }

    private List<UUID> selection(UUID id) {
        return jdbc.sql("SELECT audit_log_id FROM audit_export_selection WHERE export_id = :id ORDER BY ordinal")
                .param("id", id).query(UUID.class).list();
    }

    private long auditCount(UUID export, String action) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :id AND action = :action")
                .param("id", export.toString()).param("action", action).query(Long.class).single();
    }

    private long requestCount(UUID actor) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE user_account_id = :id AND action = 'AUDIT_EXPORT_REQUESTED'")
                .param("id", actor).query(Long.class).single();
    }

    private long jobCount(UUID actor) {
        return jdbc.sql("SELECT count(*) FROM audit_export WHERE requester_id = :id")
                .param("id", actor).query(Long.class).single();
    }

    private String sourceRow(UUID id) {
        return jdbc.sql("SELECT to_jsonb(a)::text FROM audit_log a WHERE id = :id").param("id", id).query(String.class).single();
    }

    private Actor actor(UserRole role) {
        UUID id = new TransactionTemplate(transactions).execute(tx -> {
            Instant now = clock.instant();
            String label = UUID.randomUUID().toString().substring(0, 24);
            var account = UserAccount.create("test-" + label, "fixture-hash", role, now);
            entities.persist(account);
            entities.persist(Employee.create(account, label, "Test Employee", label + "@example.test", now));
            return account.getId();
        });
        return new Actor(id, bearer(id, role));
    }

    private String bearer(UUID id, UserRole role) {
        return "Bearer " + tokens.issueAccessToken(id, role).tokenValue();
    }

    private static UUID exportId(String path) {
        return UUID.fromString(path.substring(path.lastIndexOf('/') + 1));
    }

    private static String kind() {
        return "FIXTURE_" + UUID.randomUUID();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(8, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Audit export test barrier timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Audit export test barrier interrupted", interrupted);
        }
    }

    private static String testKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private record Actor(UUID id, String bearer) {}

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClock {
        @Bean
        @Primary
        MutableClock auditTestClock() {
            return new MutableClock();
        }
    }

    static class MutableClock extends Clock {
        private final AtomicReference<Instant> time = new AtomicReference<>(Instant.now());

        void set(Instant instant) {
            time.set(instant);
        }

        @Override public Instant instant() {
            return time.get();
        }

        @Override public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }
    }
}
