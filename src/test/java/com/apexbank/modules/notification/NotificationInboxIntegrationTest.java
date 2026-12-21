package com.apexbank.modules.notification;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"apexbank.auth.jwt.enabled=true", "apexbank.notification.http-enabled=true"})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class NotificationInboxIntegrationTest {
    private static final String ROOT = "/api/v1/notifications";
    private static final AtomicInteger PHONE_SUFFIX = new AtomicInteger(0);
    @Autowired private MockMvc mvc;
    @Autowired private JdbcClient jdbc;
    @Autowired private JsonMapper json;
    @Autowired private EntityManager entities;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private TokenOperations tokens;

    @DynamicPropertySource
    static void jwt(DynamicPropertyRegistry registry) {
        String access = key();
        String refresh = key();
        registry.add("apexbank.auth.jwt.access-signing-key", () -> access);
        registry.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void ownsAllFiveRoutesAndUsesCurrentIdentity(UserRole role) throws Exception {
        var recipient = actor(role);
        var other = actor(role);
        var when = now().minusSeconds(5);
        UUID event = UUID.randomUUID();
        UUID own = insert(recipient, event, when, when.plusDays(1));
        UUID foreign = insert(other, event, when, when.plusDays(1));
        UUID expired = insert(recipient, UUID.randomUUID(), when.minusDays(2), when.minusDays(1));
        assertThatThrownBy(() -> insert(recipient, event, when, when.plusDays(1)))
                .isInstanceOf(DataIntegrityViolationException.class);

        mvc.perform(get(ROOT)).andExpect(status().isUnauthorized());
        mvc.perform(get(ROOT).header(HttpHeaders.AUTHORIZATION, recipient.bearer()))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.page").value(0)).andExpect(jsonPath("$.pageSize").value(20))
                .andExpect(jsonPath("$.totalPages").value(1)).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].id").value(own.toString()))
                .andExpect(jsonPath("$.items[0].read").value(false));
        var item = mvc.perform(get(ROOT + "/" + own).header(HttpHeaders.AUTHORIZATION, recipient.bearer()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(item).propertyNames()).containsExactlyInAnyOrder(
                "id", "priority", "read", "type", "title", "message", "createdAt", "validUntil", "deepLink");
        for (UUID hidden : new UUID[]{foreign, expired, UUID.randomUUID()}) {
            mvc.perform(get(ROOT + "/" + hidden).header(HttpHeaders.AUTHORIZATION, recipient.bearer()))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOTIFICATION_NOT_FOUND"))
                    .andExpect(jsonPath("$.traceId").isNotEmpty());
            mvc.perform(post(ROOT + "/" + hidden + "/read").header(HttpHeaders.AUTHORIZATION, recipient.bearer()))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOTIFICATION_NOT_FOUND"));
        }
        for (int repeat = 0; repeat < 2; repeat++) {
            mvc.perform(post(ROOT + "/" + own + "/read").header(HttpHeaders.AUTHORIZATION, recipient.bearer()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.read").value(true));
        }
        insert(recipient, UUID.randomUUID(), when, when.plusDays(1));
        mvc.perform(get(ROOT + "/unread-count").header(HttpHeaders.AUTHORIZATION, recipient.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.count").value(1));
        for (int expected : new int[]{1, 0}) {
            mvc.perform(post(ROOT + "/read-all").header(HttpHeaders.AUTHORIZATION, recipient.bearer()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.updatedCount").value(expected));
        }
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", recipient.id()).update();
        mvc.perform(get(ROOT + "/unread-count").header(HttpHeaders.AUTHORIZATION, recipient.bearer()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void validatesFiltersAndPagesEqualTimestampsDeterministically() throws Exception {
        var actor = actor(UserRole.CUSTOMER);
        var when = now().minusSeconds(5);
        UUID first = insert(actor, UUID.randomUUID(), when, when.plusDays(1));
        UUID second = insert(actor, UUID.randomUUID(), when, when.plusDays(1));
        insert(actor, UUID.randomUUID(), when.plusSeconds(1), when.plusDays(1));
        String larger = first.toString().compareTo(second.toString()) > 0 ? first.toString() : second.toString();
        mvc.perform(get(ROOT).header(HttpHeaders.AUTHORIZATION, actor.bearer())
                        .param("read", "false").param("priority", "HIGH").param("notificationType", "TRANSACTION_SUCCESS")
                        .param("from", when.toInstant().toString()).param("until", when.plusSeconds(1).toInstant().toString())
                        .param("pageSize", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.totalPages").value(2)).andExpect(jsonPath("$.items[0].id").value(larger));
        for (String[] input : new String[][]{{"unknown", "x"}, {"read", "FALSE"}, {"priority", "URGENT"},
                {"notificationType", "NO_SUCH_TYPE"}, {"from", "2026-11-01"}, {"until", "2026-11-01T12:00:00+01:00"},
                {"page", "1001"}, {"pageSize", "0"}, {"pageSize", "101"}}) {
            mvc.perform(get(ROOT).header(HttpHeaders.AUTHORIZATION, actor.bearer()).param(input[0], input[1]))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_NOTIFICATION_FILTER"));
        }
        mvc.perform(get(ROOT).header(HttpHeaders.AUTHORIZATION, actor.bearer()).param("read", "true", "false"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(ROOT).header(HttpHeaders.AUTHORIZATION, actor.bearer()).header(HttpHeaders.ORIGIN, "https://elsewhere.example.test"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("NOTIFICATION_ACCESS_DENIED"));
    }

    @Test
    void wrapsAnInboxStorageFailureInTheDocumentedProblemWithoutSqlDetails() throws Exception {
        var actor = actor(UserRole.CUSTOMER);
        jdbc.sql("ALTER TABLE notification RENAME TO notification_inbox_error_fixture").update();
        try {
            var response = mvc.perform(get(ROOT).header(HttpHeaders.AUTHORIZATION, actor.bearer()))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value("NOTIFICATION_OPERATION_FAILED"))
                    .andExpect(jsonPath("$.traceId").isNotEmpty()).andReturn().getResponse();
            assertThat(response.getContentAsString()).doesNotContain("notification_inbox_error_fixture", "SQL");
        } finally {
            jdbc.sql("ALTER TABLE notification_inbox_error_fixture RENAME TO notification").update();
        }
    }

    @Test
    void concurrentReadAllCountsEachItemOnce() throws Exception {
        var actor = actor(UserRole.ADMIN);
        var when = now().minusSeconds(5);
        for (int i = 0; i < 8; i++) {
            insert(actor, UUID.randomUUID(), when, when.plusDays(1));
        }
        var ready = new CountDownLatch(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Integer> mark = () -> {
                ready.countDown();
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                var response = mvc.perform(post(ROOT + "/read-all").header(HttpHeaders.AUTHORIZATION, actor.bearer()))
                        .andExpect(status().isOk()).andReturn().getResponse();
                return json.readTree(response.getContentAsString()).get("updatedCount").asInt();
            };
            var first = pool.submit(mark);
            var second = pool.submit(mark);
            assertThat(new int[]{first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)})
                    .containsExactlyInAnyOrder(0, 8);
        }
    }

    private UUID insert(Actor to, UUID event, OffsetDateTime created, OffsetDateTime until) {
        return jdbc.sql("""
                INSERT INTO notification (id, event_id, recipient_id, type, category, priority, title, message,
                    deep_link, created_at, valid_until)
                VALUES (gen_random_uuid(), :event, :recipient, 'TRANSACTION_SUCCESS', 'FINANCIAL', 'HIGH',
                    'Transfer complete', 'A transfer was completed.', '/accounts', :created, :until)
                RETURNING id
                """).param("event", event).param("recipient", to.id()).param("created", created).param("until", until)
                .query(UUID.class).single();
    }

    private Actor actor(UserRole role) {
        UUID id = new TransactionTemplate(transactions).execute(tx -> {
            String label = UUID.randomUUID().toString().substring(0, 24);
            var account = UserAccount.create("test-" + label, "fixture-hash", role, Instant.now());
            entities.persist(account);
            if (role == UserRole.CUSTOMER) {
                entities.flush();
                jdbc.sql("""
                        INSERT INTO customer (id, user_account_id, full_name, date_of_birth, email, phone_number,
                            address_line1, city, state, postal_code, country, created_at, updated_at)
                        VALUES (gen_random_uuid(), :id, 'Synthetic Customer', DATE '1990-01-01', :email, :phone,
                            'Test Address', 'Pune', 'Maharashtra', '411001', 'IN', now(), now())
                        """).param("id", account.getId()).param("email", label + "@example.test")
                        .param("phone", Long.toString(6000000000L + PHONE_SUFFIX.incrementAndGet())).update();
            } else {
                entities.persist(Employee.create(account, label, "Synthetic Employee", label + "@example.test", Instant.now()));
            }
            return account.getId();
        });
        return new Actor(id, "Bearer " + tokens.issueAccessToken(id, role).tokenValue());
    }

    private static OffsetDateTime now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    private static String key() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private record Actor(UUID id, String bearer) {}
}
