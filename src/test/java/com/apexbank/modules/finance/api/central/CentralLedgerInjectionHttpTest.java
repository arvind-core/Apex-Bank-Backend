package com.apexbank.modules.finance.api.central;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.idempotency.application.cleanup.IdempotencyRetentionCleanup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none",
        "apexbank.finance.central-ledger.http-enabled=true", "apexbank.finance.central-ledger.injection-retention=PT24H"
})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc
class CentralLedgerInjectionHttpTest extends CentralLedgerHttpFixture {
    private static final String PATH = "/api/v1/admin/ledger/central/injections";
    private static final String BODY = "{\"amount\":2.50,\"reason\":\"Capital fixture\"}";

    @Autowired private IdempotencyRetentionCleanup retention;

    @Test
    void canonicalMatchingReplayReturnsOriginalResultAndWritesOneAuditAndMovement() throws Exception {
        UUID admin = admin();
        String token = bearer(admin, UserRole.ADMIN);
        String firstKey = key();
        BigDecimal before = balance();
        String original = send(token, firstKey, BODY).andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.amount").value(2.5)).andReturn().getResponse().getContentAsString();
        send(token, key(), BODY).andExpect(status().isCreated());
        String replay = send(token, firstKey, "{\"amount\":2.5000,\"reason\":\" Capital fixture \"}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertThat(replay).isEqualTo(original);
        assertThat(balance()).isEqualByComparingTo(before.add(new BigDecimal("5.00")));
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_log a
                JOIN financial_transaction f ON a.entity_id = f.transaction_reference
                JOIN central_ledger_movement m ON m.financial_transaction_id = f.id
                JOIN idempotency_record i ON i.result_reference = f.id AND i.user_account_id = a.user_account_id
                WHERE a.user_account_id = :admin AND a.actor_role = 'ADMIN'
                  AND a.action = 'CENTRAL_FUND_INJECTION' AND a.reason = 'Capital fixture'
                  AND (a.old_state ->> 'centralLedgerBalance')::numeric = m.previous_balance
                  AND (a.new_state ->> 'centralLedgerBalance')::numeric = m.resulting_balance
                """).param("admin", admin).query(Long.class).single()).isEqualTo(2);
        send(token, firstKey, BODY.replace("2.50", "3.50")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
    }

    @Test
    void deniesMissingWrongRoleAndCurrentlyIneligibleIdentities() throws Exception {
        http.perform(request(BODY)).andExpect(status().isUnauthorized());
        for (UserRole role : new UserRole[]{UserRole.CUSTOMER, UserRole.MANAGER}) {
            send(bearer(UUID.randomUUID(), role), key(), BODY).andExpect(status().isForbidden());
        }
        UUID admin = admin();
        String token = bearer(admin, UserRole.ADMIN);
        jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE user_account_id = :id").param("id", admin).update();
        send(token, key(), BODY).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"));
        jdbc.sql("UPDATE employee SET status = 'ACTIVE' WHERE user_account_id = :id").param("id", admin).update();
        assertThatThrownBy(() -> jdbc.sql("UPDATE user_account SET role = 'MANAGER' WHERE id = :id")
                .param("id", admin).update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_employee_user_account_role");

        UUID manager = employee(UserRole.MANAGER);
        send(bearer(manager, UserRole.ADMIN), key(), BODY).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}", "{\"amount\":2}", "{\"amount\":2,\"reason\":null}", "{\"amount\":\"2\",\"reason\":\"a\"}",
            "{\"amount\":2,\"reason\":\" \"}", "{\"amount\":2,\"reason\":\"\\uD800\"}",
            "{\"amount\":0,\"reason\":\"a\"}", "{\"amount\":-1,\"reason\":\"a\"}",
            "{\"amount\":1.001,\"reason\":\"a\"}", "{\"amount\":100000000000000000,\"reason\":\"a\"}",
            "{\"amount\":1,\"amount\":2,\"reason\":\"a\"}", "{\"amount\":1,\"reason\":\"a\"} {}",
            "{\"amount\":1,\"reason\":\"a\",\"actorId\":\"a\"}", "{\"amount\":"
    })
    void rejectsMalformedOrInvalidPayloads(String body) throws Exception {
        send(bearer(admin(), UserRole.ADMIN), key(), body).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void rejectsMissingInvalidDuplicateKeysAndCrossOrigin() throws Exception {
        String bearer = bearer(admin(), UserRole.ADMIN);
        http.perform(request(BODY).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isBadRequest());
        send(bearer, "bad key", BODY).andExpect(status().isBadRequest());
        http.perform(request(BODY).param("amount", "999.99").header(HttpHeaders.AUTHORIZATION, bearer)
                .header("Idempotency-Key", key())).andExpect(status().isBadRequest());
        http.perform(request(BODY).header(HttpHeaders.AUTHORIZATION, bearer).header("Idempotency-Key", key(), key()))
                .andExpect(status().isBadRequest());
        http.perform(request(BODY).header(HttpHeaders.AUTHORIZATION, bearer).header("Idempotency-Key", key())
                        .header(HttpHeaders.ORIGIN, "http://other.example"))
                .andExpect(status().isForbidden());
    }

    @Test
    void auditFailureRollsBackPostingAndLeavesKeyAvailableForRetry() throws Exception {
        UUID admin = admin();
        String token = bearer(admin, UserRole.ADMIN);
        String key = key();
        BigDecimal before = balance();
        jdbc.sql("""
                CREATE FUNCTION reject_finance_audit_fixture() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'Audit fixture failure' USING ERRCODE = '23514';
                END;
                $$
                """).update();
        try {
            jdbc.sql("""
                    CREATE TRIGGER reject_finance_audit_fixture BEFORE INSERT ON audit_log
                    FOR EACH ROW WHEN (NEW.action = 'CENTRAL_FUND_INJECTION')
                    EXECUTE FUNCTION reject_finance_audit_fixture()
                    """).update();
            send(token, key, BODY).andExpect(status().isInternalServerError());
        } finally {
            jdbc.sql("DROP TRIGGER IF EXISTS reject_finance_audit_fixture ON audit_log").update();
            jdbc.sql("DROP FUNCTION reject_finance_audit_fixture()").update();
        }
        assertThat(balance()).isEqualByComparingTo(before);
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_record WHERE user_account_id = :id")
                .param("id", admin).query(Long.class).single()).isZero();
        send(token, key, BODY).andExpect(status().isCreated());
        assertThat(balance()).isEqualByComparingTo(before.add(new BigDecimal("2.50")));
    }

    @Test
    void concurrentMatchingRequestsInjectOnceAndTheSameKeyIsIndependentForAnotherAdmin() throws Exception {
        String token = bearer(admin(), UserRole.ADMIN);
        String sameKey = key();
        BigDecimal before = balance();
        var start = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = workers.submit(() -> awaitInjection(start, token, sameKey));
            var two = workers.submit(() -> awaitInjection(start, token, sameKey));
            start.countDown();
            assertThat(one.get(15, TimeUnit.SECONDS)).isEqualTo(two.get(15, TimeUnit.SECONDS));
        }
        assertThat(balance()).isEqualByComparingTo(before.add(new BigDecimal("2.50")));
        send(bearer(admin(), UserRole.ADMIN), sameKey, BODY).andExpect(status().isCreated());
        assertThat(balance()).isEqualByComparingTo(before.add(new BigDecimal("5.00")));
    }

    @Test
    void expiredIdempotencyCleanupRetainsHistoryAndPermitsKeyReuse() throws Exception {
        UUID admin = admin();
        String token = bearer(admin, UserRole.ADMIN);
        String sameKey = key();
        String original = send(token, sameKey, BODY).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID event = jdbc.sql("SELECT result_reference FROM idempotency_record WHERE user_account_id = :id")
                .param("id", admin).query(UUID.class).single();
        jdbc.sql("""
                UPDATE idempotency_record SET created_at = now() - interval '2 hours',
                   updated_at = now() - interval '1 hour', expires_at = now() - interval '1 minute'
                WHERE user_account_id = :id
                """).param("id", admin).update();
        send(token, sameKey, BODY).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        new TransactionTemplate(transactions).execute(status -> retention.deleteExpiredBatch(Instant.now(), 100));
        assertThat(jdbc.sql("SELECT financial_transaction_id FROM central_ledger_movement WHERE financial_transaction_id = :id")
                .param("id", event).query(UUID.class).single()).isEqualTo(event);
        assertThat(send(token, sameKey, BODY).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
                .isNotEqualTo(original);
    }

    private String awaitInjection(CountDownLatch start, String token, String key) throws Exception {
        assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
        return send(token, key, BODY).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
    }

    private ResultActions send(String token, String key, String body) throws Exception {
        return http.perform(request(body).header(HttpHeaders.AUTHORIZATION, token).header("Idempotency-Key", key));
    }

    private static MockHttpServletRequestBuilder request(String body) {
        return post(PATH).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private BigDecimal balance() {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = 'CENTRAL_FUNDING'")
                .query(BigDecimal.class).single();
    }

}
