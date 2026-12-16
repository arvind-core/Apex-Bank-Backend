package com.apexbank.modules.loan.api;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.support.DebitCardFixtures;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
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
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.organization.http-enabled=true",
        "apexbank.account.http-enabled=true",
        "apexbank.auth.jwt.enabled=true",
        "apexbank.upi.bank-suffix=loan.test"
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, LoanProductHttpIntegrationTest.PreviewClock.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LoanProductHttpIntegrationTest extends DebitCardFixtures {
    private static final String PRODUCTS = "/api/v1/loan-products";
    private static final String ADMIN = "/api/v1/admin/loan-products";
    private static final String VALIDITY = "/api/v1/admin/configuration/settings/loanValidityPolicy";

    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private DataSource dataSource;
    @MockitoSpyBean private AuditRecorder audit;

    @DynamicPropertySource
    static void signingKeys(DynamicPropertyRegistry properties) {
        for (String name : List.of("apexbank.auth.jwt.access-signing-key", "apexbank.auth.jwt.refresh-signing-key")) {
            byte[] bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
            String encoded = Base64.getEncoder().encodeToString(bytes);
            properties.add(name, () -> encoded);
        }
    }

    @Test
    void roleChecksAndInactivePrivacyApplyToEveryEntryPoint() throws Exception {
        Actor customer = actor(UserRole.CUSTOMER);
        mvc.perform(get(PRODUCTS)).andExpect(status().isUnauthorized());
        mvc.perform(get(PRODUCTS).with(as(admin))).andExpect(status().isForbidden());
        mvc.perform(get(ADMIN).with(as(customer))).andExpect(status().isForbidden());
        mvc.perform(post(ADMIN).with(as(branchManager)).contentType(MediaType.APPLICATION_JSON).content(product("NOPE")))
                .andExpect(status().isForbidden());
        UUID id = create("INACTIVE", false);
        mvc.perform(get(PRODUCTS + "/" + id).with(as(customer))).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("LOAN_PRODUCT_NOT_FOUND"));
        mvc.perform(get(PRODUCTS + "/" + UUID.randomUUID()).with(as(customer))).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("LOAN_PRODUCT_NOT_FOUND"));
        mvc.perform(preview(id, customer, "{\"amount\":1200,\"tenureMonths\":12}"))
                .andExpect(status().isNotFound());
        mvc.perform(get(ADMIN + "/" + id).with(as(admin))).andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));
        mvc.perform(get(PRODUCTS).with(as(customer)).param("active", "false")).andExpect(status().isBadRequest());
        mvc.perform(get(PRODUCTS).with(as(customer)).param("pageSize", "101")).andExpect(status().isBadRequest());
    }

    @Test
    void replaysCommittedVersionsAndRejectsConflictsAndInvalidInput() throws Exception {
        String code = "  test-replay  ";
        String idempotency = key();
        JsonNode created = response(mvc.perform(createRequest(product(code), idempotency, admin))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        assertThat(created.path("code").asString()).isEqualTo("TEST-REPLAY");
        String id = created.path("productId").asString();
        String editKey = key();
        mvc.perform(change(id, "{\"expectedVersion\":1,\"annualInterestRate\":12.5000}", editKey))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        mvc.perform(change(id, "{\"expectedVersion\":1,\"annualInterestRate\":12.5}", editKey))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        mvc.perform(change(id, "{\"expectedVersion\":1,\"annualInterestRate\":12.6}", editKey))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        mvc.perform(change(id, "{\"expectedVersion\":1,\"active\":false}", key()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFIGURATION_VERSION_CONFLICT"));
        mvc.perform(createRequest(product("TEST-REPLAY"), idempotency, admin))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.version").value(1));
        mvc.perform(createRequest(product("test-replay"), key(), admin))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOAN_PRODUCT_CODE_EXISTS"));
        for (String invalid : List.of("\"code\":\"OTHER\"", "\"annualInterestRate\":\"12\"", "\"annualInterestRate\":0.00000",
                "\"minimumAmount\":100.001", "\"minimumAge\":70,\"maximumAge\":65", "\"maximumTenureMonths\":0",
                "\"maximumAmount\":0.99", "\"active\":null", "\"active\":false,\"active\":true")) {
            mvc.perform(change(id, "{\"expectedVersion\":2," + invalid + "}", key())).andExpect(status().isBadRequest());
        }
        assertThat(jdbc.sql("SELECT count(*) FROM loan_product_version WHERE product_id = cast(:id as uuid)")
                .param("id", id).query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_type = 'LOAN_PRODUCT' AND entity_id = :id")
                .param("id", id).query(Long.class).single()).isEqualTo(2);
    }

    @Test
    void previewUsesKolkataDateAndDoesNotWriteAnything() throws Exception {
        UUID id = create("PREVIEW", true);
        Actor customer = actor(UserRole.CUSTOMER);
        long before = financialAndAuditCount();
        String body = "{\"amount\":1200.00,\"tenureMonths\":12}";
        String first = mvc.perform(preview(id, customer, body)).andExpect(status().isOk())
                .andExpect(jsonPath("$.assumedDisbursementDate").value("2028-01-31"))
                .andExpect(jsonPath("$.firstDueDate").value("2028-02-29"))
                .andExpect(jsonPath("$.regularEmi").value(100.0))
                .andExpect(jsonPath("$.finalEmi").value(100.0))
                .andExpect(jsonPath("$.totalInstallmentsPayable").value(1200.0))
                .andReturn().getResponse().getContentAsString();
        assertThat(mvc.perform(preview(id, customer, body)).andReturn().getResponse().getContentAsString()).isEqualTo(first);
        mvc.perform(preview(id, customer, "{\"amount\":1,\"tenureMonths\":360}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("LOAN_INSTALLMENTS_INFEASIBLE"));
        assertThat(financialAndAuditCount()).isEqualTo(before);
    }

    @Test
    void concurrentCanonicalCreateLeavesOneProductAndVersion() throws Exception {
        var secondAdmin = actor(UserRole.ADMIN);
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> raceCreate(start, "  race-code", admin));
            var second = executor.submit(() -> raceCreate(start, "RACE-CODE  ", secondAdmin));
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 409);
        }
        assertThat(jdbc.sql("SELECT count(*) FROM loan_product WHERE code = 'RACE-CODE'").query(Long.class).single()).isOne();
    }

    @Test
    void auditFailureRollsBackVersionAndIdempotencyReceipt() throws Exception {
        AuditRecorder target = AopTestUtils.getUltimateTargetObject(audit);
        doThrow(new IllegalStateException("Injected test audit rollback")).doCallRealMethod().when(target)
                .recordActorEvent(eq(admin.userId()), eq("ADMIN"), any(), eq("LOAN_PRODUCT_CREATED"),
                        eq("LOAN_PRODUCT"), any(), any(), any(), any());
        String key = key();
        mvc.perform(createRequest(product("AUDIT-ROLLBACK"), key, admin)).andExpect(status().isInternalServerError());
        assertThat(jdbc.sql("SELECT count(*) FROM loan_product WHERE code = 'AUDIT-ROLLBACK'")
                .query(Long.class).single()).isZero();
        mvc.perform(createRequest(product("AUDIT-ROLLBACK"), key, admin)).andExpect(status().isCreated());
    }

    @Test
    void upgradePreservesExistingConfigurationAndHistory() {
        String schema = "loan_upgrade_" + key().replace("-", "");
        var config = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            config.target("58").load().migrate();
            jdbc.sql("INSERT INTO " + schema + ".bank_configuration " + """
                    (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                     otp_resend_cooldown_seconds, initial_trust_score, created_at, updated_at)
                    VALUES (1, 6, 300, 5, 120, 30, 47, now(), now())
                    """).update();
            String history = "SELECT to_jsonb(h)::text FROM " + schema + ".configuration_history h"
                    + " WHERE setting_key = 'trustScorePolicy'";
            String previous = jdbc.sql(history).query(String.class).single();
            var upgraded = config.target("59").load();
            assertThat(upgraded.migrate().migrationsExecuted).isOne();
            upgraded.validate();
            assertThat(jdbc.sql(history).query(String.class).single()).isEqualTo(previous);
            assertThat(jdbc.sql("SELECT initial_trust_score = 47 AND loan_validity_policy->>'applicationValidityDays' = '14' "
                    + "FROM " + schema + ".bank_configuration").query(Boolean.class).single()).isTrue();
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".loan_product").query(Long.class).single()).isZero();
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    @Test
    void sqlProtectsHistoryAndProductIdentity() throws Exception {
        UUID id = create("HISTORY", true);
        assertThatThrownBy(() -> jdbc.sql("UPDATE loan_product SET code = 'REWRITTEN', version = 2 WHERE id = :id")
                .param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM loan_product_version WHERE product_id = :id")
                .param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM loan_product WHERE id = :id")
                .param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE loan_product SET minimum_amount = maximum_amount + 1, version = 2 WHERE id = :id")
                .param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void adminCanUpdateVersionedValidityPolicyWithIdempotency() throws Exception {
        var initial = response(mvc.perform(get(VALIDITY).with(as(admin))).andExpect(status().isOk())
                .andExpect(jsonPath("$.value.applicationValidityDays").value(14))
                .andExpect(jsonPath("$.value.revisedOfferValidityDays").value(7))
                .andReturn().getResponse().getContentAsString());
        long before = initial.path("version").asLong();
        String body = """
                {"value":{"applicationValidityDays":90,"revisedOfferValidityDays":1},"expectedVersion":%d,"reason":"Simulation test"}
                """.formatted(before);
        String idempotency = key();
        for (int i = 0; i < 2; i++) {
            mvc.perform(patch(VALIDITY).with(as(admin)).contentType(MediaType.APPLICATION_JSON)
                            .header("Idempotency-Key", idempotency).content(body))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(before + 1));
        }
        mvc.perform(patch(VALIDITY).with(as(admin)).contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", key()).content(body.replace("90", "91")))
                .andExpect(status().isUnprocessableContent());
    }

    private int raceCreate(CyclicBarrier start, String code, Actor actor) throws Exception {
        start.await(10, TimeUnit.SECONDS);
        return mvc.perform(createRequest(product(code), key(), actor)).andReturn().getResponse().getStatus();
    }

    private UUID create(String code, boolean active) throws Exception {
        var result = mvc.perform(createRequest(product(code).replace("\"active\":true", "\"active\":" + active), key(), admin))
                .andExpect(status().isCreated()).andReturn();
        return UUID.fromString(response(result.getResponse().getContentAsString()).path("productId").asString());
    }

    private static String product(String code) {
        return """
                {"code":"%s","name":"Test product","description":"Simulated terms","active":true,
                 "minimumAmount":1,"maximumAmount":10000000,"annualInterestRate":0,"minimumTenureMonths":1,
                 "maximumTenureMonths":360,"minimumAge":18,"maximumAge":100,"minimumTrustScore":1}
                """.formatted(code);
    }

    private static MockHttpServletRequestBuilder createRequest(String body, String key, Actor admin) {
        return post(ADMIN).with(as(admin)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MockHttpServletRequestBuilder change(String id, String body, String key) {
        return patch(ADMIN + "/" + id).with(as(admin)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static MockHttpServletRequestBuilder preview(UUID id, Actor customer, String body) {
        return post(PRODUCTS + "/" + id + "/emi-preview").with(as(customer))
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static RequestPostProcessor as(Actor actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    private JsonNode response(String body) {
        return json.readTree(body);
    }

    private long financialAndAuditCount() {
        return jdbc.sql("SELECT (SELECT count(*) FROM financial_transaction) + (SELECT count(*) FROM audit_log)")
                .query(Long.class).single();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class PreviewClock {
        @Bean
        @Primary
        Clock loanClock() {
            return Clock.fixed(Instant.parse("2028-01-30T20:30:00Z"), ZoneOffset.UTC);
        }
    }
}
