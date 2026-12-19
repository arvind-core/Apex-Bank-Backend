package com.apexbank.modules.customer.api.profile;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.customer.application.profile.ProfileChangeExpiry;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H", "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.customer.profile.http-enabled=true", "apexbank.organization.http-enabled=true",
        "apexbank.account.opening-retention=PT1H", "apexbank.auth.jwt.enabled=true", "apexbank.upi.bank-suffix=profile.test",
        "server.forward-headers-strategy=none"
})
@Import({TestcontainersConfiguration.class, ProfileChangeRequestHttpIntegrationTest.Time.class})
@ActiveProfiles("test")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProfileChangeRequestHttpIntegrationTest extends DebitCardFixtures {
    private static final String PATH = "/api/v1/customer-profile-change-requests";
    private static final Instant START = Instant.parse("2028-11-02T01:00:00Z");
    private static final String ADDRESS = """
            {"line1":" Flat 1 ","line2":null,"city":"Indore","state":"MP","postalCode":"452002","country":"in"}
            """;

    @Autowired private DataSource dataSource;
    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private ProfileChangeExpiry expiry;
    @Autowired private MutableClock clock;
    @MockitoSpyBean private AuditRecorder audit;

    @DynamicPropertySource
    static void signingKeys(DynamicPropertyRegistry registry) {
        for (String property : List.of("apexbank.auth.jwt.access-signing-key", "apexbank.auth.jwt.refresh-signing-key")) {
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            String encoded = Base64.getEncoder().encodeToString(key);
            registry.add(property, () -> encoded);
        }
    }

    @BeforeEach
    void time() {
        clock.instant.set(START);
    }

    @Test
    void tracksOnlyTheOwnersRequestAndCannotReplayItsDetailsAfterCancellation() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        Actor stranger = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        String key = key();
        String body = body(branch, "{\"fullName\":\"  आशा Example  \",\"address\":" + ADDRESS + "}");
        var created = result(submit(owner, key, body), 201);
        String request = PATH + "/" + created.get("requestId").asString();
        assertThat(created.get("validTill").asString()).isEqualTo(START.plus(Duration.ofDays(14)).toString());
        assertThat(created.get("requestedChanges").get("fullName").asString()).isEqualTo("आशा Example");
        assertThat(created.get("requestedChanges").get("address").get("country").asString()).isEqualTo("IN");
        assertThat(result(submit(owner, key, body), 201)).isEqualTo(created);
        submit(owner, key, body(branch, "{\"fullName\":\"Other Name\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        mvc.perform(get(request).with(as(owner))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.originalValues").doesNotExist());
        mvc.perform(get(request).with(as(stranger))).andExpect(status().isNotFound());
        mvc.perform(delete(request).with(as(stranger))).andExpect(status().isNotFound());
        mvc.perform(get(request).with(as(branchManager))).andExpect(status().isForbidden());
        mvc.perform(delete(request).with(as(owner))).andExpect(status().isNoContent());
        submit(owner, key, body).andExpect(status().isNotFound())
                .andExpect(r -> assertThat(r.getResponse().getContentAsString()).doesNotContain("आशा", "Indore"));
        assertThat(result(submit(owner, key(), body), 201).get("requestId")).isNotEqualTo(created.get("requestId"));
        mvc.perform(get("/api/v1/customers/me").with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.fullName").value("Debit Card Customer"))
                .andExpect(jsonPath("$.address.line1").value("Fixture Address"));
    }

    @Test
    void rejectsInvalidAndProtectedFieldsAndKeepsNicknamePatchNarrow() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        for (String invalid : List.of("{}", "{\"fullName\":\"Debit Card Customer \"}", "{\"fullName\":null}",
                "{\"fullName\":17}", "{\"fullName\":\"First\",\"fullName\":\"Second\"}", "{\"fullName\":\"\\uD800\"}",
                "{\"address\":{\"line1\":\"Only one line\"}}", "{\"address\":" + ADDRESS.replace("\"in\"", "\"IND\"") + "}",
                "{\"fullName\":\"" + "x".repeat(151) + "\"}")) {
            submit(owner, key(), body(branch, invalid)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        for (String field : List.of("customerId", "role", "email", "mobileNumber", "nickname", "preferences",
                "status", "dateOfBirth", "profilePhoto", "unexpected")) {
            submit(owner, key(), body(branch, "{\"fullName\":\"Changed\",\"" + field + "\":null}"))
                    .andExpect(status().isBadRequest());
        }
        submit(owner, key(), body(branch, "{\"fullName\":\"Changed\"}") + "{}").andExpect(status().isBadRequest());
        mvc.perform(patch("/api/v1/customers/me").with(as(owner)).contentType("application/json")
                        .content("{\"nickname\":\"Alias\",\"fullName\":\"Changed\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("FIELD_NOT_EDITABLE_DIRECTLY"));
        mvc.perform(patch("/api/v1/customers/me").with(as(owner)).contentType("application/json")
                        .content("{\"nickname\":\"Alias\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value("Alias"));
        submit(owner, key(), body(branch, "{\"fullName\":\"" + "😀".repeat(75) + "\"}"))
                .andExpect(status().isCreated());
    }

    @Test
    void releasesExpiredSlotBeforeCleanupAndPurgesOnlyExpiredPendingRows() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var second = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        account(second, AccountType.SAVINGS);
        var body = body(branch, "{\"address\":" + ADDRESS + "}");
        var first = result(submit(owner, key(), body), 201);
        var untouched = result(submit(second, key(), body), 201);
        clock.instant.set(START.plus(Duration.ofDays(14)));
        mvc.perform(get(PATH + "/" + first.get("requestId").asString()).with(as(owner))).andExpect(status().isNotFound());
        var next = result(submit(owner, key(), body), 201);
        assertThat(next.get("requestId")).isNotEqualTo(first.get("requestId"));
        expiry.removeExpiredBatch();
        assertThat(exists(untouched.get("requestId").asString())).isFalse();
        assertThat(exists(next.get("requestId").asString())).isTrue();
    }

    @Test
    void serializesTwoBranchesAndPostgresEnforcesOnePendingRequest() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        UUID second = createBranchFor(actor(UserRole.MANAGER));
        account(owner, AccountType.CURRENT, second);
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> race(barrier, owner, branch));
            var other = pool.submit(() -> race(barrier, owner, second));
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), other.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 409);
        }
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO customer_profile_change_request
                    (id, customer_id, branch_id, validity_policy_version, proposed_changes,
                     original_values, reason, created_at, valid_till, status)
                SELECT gen_random_uuid(), r.customer_id, :branch, r.validity_policy_version, r.proposed_changes,
                       r.original_values, r.reason, r.created_at, r.valid_till, r.status
                FROM customer_profile_change_request r JOIN customer c ON c.id = r.customer_id
                WHERE c.user_account_id = :owner
                """).param("owner", owner.userId()).param("branch", second).update())
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("uk_profile_change_pending_owner");
    }

    @Test
    void rejectsUnownedOrInactiveBranchAccountsAndRollsBackAuditFailure() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID second = createBranchFor(actor(UserRole.MANAGER));
        UUID account = account(owner, AccountType.SAVINGS);
        String changes = "{\"fullName\":\"Changed Name\"}";
        submit(owner, key(), body(second, changes)).andExpect(status().isConflict());
        jdbc.sql("""
                UPDATE account SET status = 'SUSPENDED', suspended_until = '2028-11-03T01:00:00Z' WHERE id = :id
                """).param("id", account).update();
        submit(owner, key(), body(branch, changes)).andExpect(status().isConflict());
        jdbc.sql("UPDATE account SET status = 'ACTIVE', suspended_until = NULL WHERE id = :id")
                .param("id", account).update();
        String retryKey = key();
        AuditRecorder target = AopTestUtils.getUltimateTargetObject(audit);
        doThrow(new IllegalStateException("Injected audit failure")).doCallRealMethod().when(target).recordActorEvent(
                eq(owner.userId()), eq("CUSTOMER"), eq(branch), eq("CUSTOMER_PROFILE_CHANGE_SUBMITTED"),
                eq("CUSTOMER_PROFILE_CHANGE_REQUEST"), anyString());
        submit(owner, retryKey, body(branch, changes)).andExpect(status().isInternalServerError());
        submit(owner, retryKey, body(branch, changes)).andExpect(status().isCreated());
    }

    @Test
    void upgradesPopulatedV74WithoutRewritingCustomerOrPolicyHistory() {
        String schema = "profile_upgrade_" + key().replace("-", "");
        var migrations = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            migrations.target("74").load().migrate();
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("SET LOCAL search_path TO " + schema).update();
                jdbc.sql("""
                        INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                            otp_consumption_seconds, otp_resend_cooldown_seconds, initial_branch_funding,
                            initial_savings_account_funding, initial_current_account_funding, created_at, updated_at)
                        VALUES (1, 6, 300, 5, 120, 30, 5, 20, 20, now(), now())
                        """).update();
                jdbc.sql("""
                        WITH owner AS (
                            INSERT INTO user_account (id, login_id, password_hash, role, status, created_at, updated_at)
                            VALUES (gen_random_uuid(), 'upgrade-customer', 'fixture-hash', 'CUSTOMER', 'ACTIVE', now(), now())
                            RETURNING id
                        )
                        INSERT INTO customer (id, user_account_id, full_name, date_of_birth, email, phone_number,
                            address_line1, city, state, postal_code, country, nickname, created_at, updated_at)
                        SELECT gen_random_uuid(), id, 'Historical Name', DATE '1999-03-02', 'upgrade@example.test',
                            '7000000123', 'Old Address', 'Indore', 'MP', '452002', 'IN', 'History', now(), now() FROM owner
                        """).update();
            });
            String customers = "SELECT to_jsonb(c)::text FROM " + schema + ".customer c";
            String previousHistory = "SELECT to_jsonb(h)::text FROM " + schema
                    + ".configuration_history h WHERE setting_key <> 'profileChangeValidityPolicy' ORDER BY version";
            String existingCustomer = jdbc.sql(customers).query(String.class).single();
            List<String> existingPolicies = jdbc.sql(previousHistory).query(String.class).list();

            var upgraded = migrations.target("75").load();
            assertThat(upgraded.migrate().migrationsExecuted).isOne();
            upgraded.validate();
            assertThat(jdbc.sql(customers).query(String.class).single()).isEqualTo(existingCustomer);
            assertThat(jdbc.sql(previousHistory).query(String.class).list()).containsExactlyElementsOf(existingPolicies);
            assertThat(jdbc.sql("SELECT profile_change_validity_policy->>'validityDays' FROM " + schema + ".bank_configuration")
                    .query(String.class).single()).isEqualTo("14");
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".customer_profile_change_request")
                    .query(Long.class).single()).isZero();
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private int race(CyclicBarrier barrier, Actor owner, UUID selected) throws Exception {
        barrier.await(10, TimeUnit.SECONDS);
        return submit(owner, key(), body(selected, "{\"fullName\":\"Changed Name\"}")).andReturn().getResponse().getStatus();
    }

    private boolean exists(String requestId) {
        return jdbc.sql("SELECT EXISTS (SELECT FROM customer_profile_change_request WHERE id = :id)")
                .param("id", UUID.fromString(requestId)).query(Boolean.class).single();
    }

    private ResultActions submit(Actor actor, String key, String payload) throws Exception {
        return mvc.perform(post(PATH).with(as(actor)).header("Idempotency-Key", key)
                .contentType("application/json").content(payload));
    }

    private static String body(UUID branch, String changes) {
        return """
                {"branchId":"%s","changes":%s,"reason":"Simulation update"}
                """.formatted(branch, changes);
    }

    private JsonNode result(ResultActions action, int status) throws Exception {
        return json.readTree(action.andExpect(status().is(status)).andReturn().getResponse().getContentAsByteArray());
    }

    private static RequestPostProcessor as(Actor actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    @TestConfiguration
    static class Time {
        @Bean
        @Primary
        MutableClock profileClock() {
            return new MutableClock();
        }
    }

    static class MutableClock extends Clock {
        private final AtomicReference<Instant> instant = new AtomicReference<>(START);

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return instant.get();
        }
    }
}
