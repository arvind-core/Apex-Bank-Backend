package com.apexbank.modules.finance.api.central;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.UserRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none",
        "apexbank.finance.central-ledger.http-enabled=true", "apexbank.finance.central-ledger.injection-retention=PT24H",
        "spring.application.name=central-ledger-integrity-it"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CentralLedgerFinancialIntegrityTest extends CentralLedgerHttpFixture {
    private static final String BASE = "/api/v1/admin/ledger/central";

    @ParameterizedTest
    @ValueSource(strings = {"financial_transaction", "ledger_entry", "ledger_account", "central_ledger_movement",
            "idempotency_record"})
    void eachRequiredPersistenceFailureRollsBackAndAllowsRetry(String table) throws Exception {
        UUID actor = admin();
        String bearer = bearer(actor, UserRole.ADMIN);
        String key = key();
        var before = counts();
        var balance = balance();
        String event = List.of("ledger_account", "idempotency_record").contains(table) ? "UPDATE" : "INSERT";
        jdbc.sql("""
                CREATE FUNCTION reject_finance_test_write() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'Injected test persistence failure' USING ERRCODE = '23514';
                END;
                $$
                """).update();
        try {
            jdbc.sql("CREATE TRIGGER reject_finance_test_write BEFORE " + event + " ON " + table
                    + " FOR EACH ROW EXECUTE FUNCTION reject_finance_test_write()").update();
            MvcResult failed = inject(bearer, key, "1.50");
            assertThat(failed.getResponse().getStatus()).isEqualTo(500);
            assertThat(failed.getResponse().getContentAsString()).contains("INTERNAL_SERVER_ERROR")
                    .doesNotContain("Injected test", "23514", table);
            assertThat(counts()).isEqualTo(before);
            assertThat(balance()).isEqualByComparingTo(balance);
        } finally {
            jdbc.sql("DROP TRIGGER IF EXISTS reject_finance_test_write ON " + table).update();
            jdbc.sql("DROP FUNCTION reject_finance_test_write()").update();
        }
        assertThat(inject(bearer, key, "1.50").getResponse().getStatus()).isEqualTo(201);
        assertThat(balance()).isEqualByComparingTo(balance.add(new BigDecimal("1.50")));
        assertReconciled();
    }

    @Test
    void databaseRejectsBalancedInjectionWithIncorrectAccountingSides() {
        UUID event = UUID.randomUUID();
        var before = counts();
        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            jdbc.sql("""
                    INSERT INTO financial_transaction
                        (id, transaction_reference, transaction_type, status, amount, transaction_at, created_at, remark)
                    VALUES (:id, :reference, 'CENTRAL_FUND_INJECTION', 'SUCCESS', 1, now(), now(), 'Integrity fixture')
                    """).param("id", event).param("reference", "FT-" + event).update();
            jdbc.sql("""
                    INSERT INTO transaction_party VALUES (:id, :tx, 'CENTRAL_LEDGER', 'CENTRAL_FUNDING', 'Central Ledger')
                    """).param("id", UUID.randomUUID()).param("tx", event).update();
            jdbc.sql("INSERT INTO central_ledger_movement VALUES (:tx, 0, 1)").param("tx", event).update();
            jdbc.sql("""
                    INSERT INTO ledger_entry (id, financial_transaction_id, ledger_account_id, entry_type, amount, entry_at)
                    SELECT gen_random_uuid(), :tx, id, CASE account_code WHEN 'CENTRAL_FUNDING' THEN 'CREDIT'
                        ELSE 'DEBIT' END, 1, now() FROM ledger_account
                    WHERE account_code IN ('CENTRAL_FUNDING', 'SYSTEM_CAPITAL')
                    """).param("tx", event).update();
        })).hasRootCauseInstanceOf(java.sql.SQLException.class)
                .hasStackTraceContaining("Incomplete or invalid Central Ledger injection");
        assertThat(counts()).isEqualTo(before);
    }

    @Test
    void concurrentlyConflictingPayloadsWithOneKeyCommitExactlyOnePosting() throws Exception {
        String bearer = bearer(admin(), UserRole.ADMIN);
        String key = key();
        BigDecimal starting = balance();
        var start = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return inject(bearer, key, "2.00");
            });
            var second = workers.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return inject(bearer, key, "3.00");
            });
            start.countDown();
            var one = first.get(15, TimeUnit.SECONDS).getResponse();
            var two = second.get(15, TimeUnit.SECONDS).getResponse();
            assertThat(List.of(one.getStatus(), two.getStatus())).containsExactlyInAnyOrder(201, 409);
            assertThat(one.getStatus() == 409 ? one.getContentAsString() : two.getContentAsString())
                    .contains("IDEMPOTENCY_CONFLICT");
            assertThat(balance()).isEqualByComparingTo(starting.add(new BigDecimal(one.getStatus() == 201 ? "2" : "3")));
        }
        assertReconciled();
    }

    @Test
    void concurrentInjectionsFromIndependentAdminsBothCommitWithoutLostUpdates() throws Exception {
        String firstToken = bearer(admin(), UserRole.ADMIN);
        String secondToken = bearer(admin(), UserRole.ADMIN);
        BigDecimal starting = balance();
        long transactionCount = counts().getFirst();
        var start = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> {
                await(start);
                return inject(firstToken, key(), "1.25");
            });
            var second = workers.submit(() -> {
                await(start);
                return inject(secondToken, key(), "2.75");
            });
            start.countDown();
            assertThat(first.get(15, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(201);
            assertThat(second.get(15, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(201);
        }
        assertThat(balance()).isEqualByComparingTo(starting.add(new BigDecimal("4.00")));
        assertThat(counts().getFirst()).isEqualTo(transactionCount + 2);
        assertReconciled();
    }

    @Test
    void eligibilityChangeUnderAccountLockWinsBeforePosting() throws Exception {
        UUID actor = admin();
        String bearer = bearer(actor, UserRole.ADMIN);
        var before = counts();
        var locked = new CountDownLatch(1);
        var attempted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var deactivation = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("SELECT id FROM user_account WHERE id = :id FOR UPDATE")
                        .param("id", actor).query(UUID.class).single();
                jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE user_account_id = :id")
                        .param("id", actor).update();
                locked.countDown();
                await(release);
            }));
            var posting = workers.submit(() -> {
                await(locked);
                attempted.countDown();
                return inject(bearer, key(), "1.00");
            });
            try {
                await(attempted);
                assertThatThrownBy(() -> posting.get(350, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            } finally {
                release.countDown();
            }
            deactivation.get(10, TimeUnit.SECONDS);
            assertThat(posting.get(10, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(401);
        }
        assertThat(counts()).isEqualTo(before);
    }

    @Test
    void rejectsLockedAdminAndAdminWithoutAnEmployeeRecord() throws Exception {
        UUID locked = admin();
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", locked).update();
        UUID noEmployee = admin();
        jdbc.sql("DELETE FROM employee WHERE user_account_id = :id").param("id", noEmployee).update();
        var before = counts();
        assertThat(inject(bearer(locked, UserRole.ADMIN), key(), "1.00").getResponse().getStatus()).isEqualTo(401);
        assertThat(inject(bearer(noEmployee, UserRole.ADMIN), key(), "1.00").getResponse().getStatus()).isEqualTo(401);
        assertThat(counts()).isEqualTo(before);
    }

    @Test
    void successfulInjectionLeavesExistingCustomerAndUpiRecordsUnchanged() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID customer = UUID.randomUUID();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.sql("""
                    INSERT INTO user_account (id, login_id, password_hash, role, status, created_at, updated_at)
                    VALUES (:id, 'ledger-customer-fixture', 'test-only-hash', 'CUSTOMER', 'ACTIVE', now(), now())
                    """).param("id", owner).update();
            jdbc.sql("""
                    INSERT INTO customer (id, user_account_id, full_name, date_of_birth, email, phone_number,
                        address_line1, city, state, postal_code, country, created_at, updated_at)
                    VALUES (:id, :owner, 'Ledger Customer Fixture', DATE '1990-01-01', 'fixture@example.test',
                        '9000000001', 'Fixture Street', 'Fixture City', 'Fixture State', '000000', 'IN', now(), now())
                    """).param("id", customer).param("owner", owner).update();
            jdbc.sql("""
                    INSERT INTO upi (id, customer_id, upi_address, type, status, created_at, updated_at)
                    VALUES (:id, :customer, '9000000001@test', 'DEFAULT_PHONE', 'RESERVED', now(), now())
                    """).param("id", UUID.randomUUID()).param("customer", customer).update();
        });
        String before = customerSnapshot(customer);
        assertThat(inject(bearer(admin(), UserRole.ADMIN), key(), "1.00").getResponse().getStatus()).isEqualTo(201);
        assertThat(customerSnapshot(customer)).isEqualTo(before);
    }

    private String customerSnapshot(UUID customer) {
        return jdbc.sql("""
                SELECT jsonb_build_array(to_jsonb(u), to_jsonb(c), to_jsonb(v))::text
                FROM customer c JOIN user_account u ON u.id = c.user_account_id
                JOIN upi v ON v.customer_id = c.id WHERE c.id = :id
                """).param("id", customer).query(String.class).single();
    }

    @Test
    void refusesUnavailablePositionAndPreventsFinancialHistoryMutation() throws Exception {
        String token = bearer(admin(), UserRole.ADMIN);
        jdbc.sql("UPDATE ledger_account SET status = 'INACTIVE' WHERE account_code = 'CENTRAL_FUNDING'").update();
        try {
            http.perform(get(BASE + "/position").header(HttpHeaders.AUTHORIZATION, token))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("FINANCIAL_OPERATION_FAILED"));
        } finally {
            jdbc.sql("UPDATE ledger_account SET status = 'ACTIVE' WHERE account_code = 'CENTRAL_FUNDING'").update();
        }
        assertThat(inject(token, key(), "0.25").getResponse().getStatus()).isEqualTo(201);
        assertThatThrownBy(() -> jdbc.sql("UPDATE central_ledger_movement SET previous_balance = 0").update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("TRUNCATE ledger_entry").update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertReconciled();
    }

    private MvcResult inject(String token, String key, String amount) throws Exception {
        return http.perform(post(BASE + "/injections").header(HttpHeaders.AUTHORIZATION, token)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":%s,\"reason\":\"Financial integrity test\"}".formatted(amount))).andReturn();
    }

    private List<Long> counts() {
        return jdbc.sql("""
                SELECT (SELECT count(*) FROM financial_transaction WHERE status = 'SUCCESS'),
                       (SELECT count(*) FROM transaction_party), (SELECT count(*) FROM ledger_entry),
                       (SELECT count(*) FROM central_ledger_movement), (SELECT count(*) FROM idempotency_record),
                       (SELECT count(*) FROM audit_log WHERE action = 'CENTRAL_FUND_INJECTION')
                """).query((row, index) -> List.of(row.getLong(1), row.getLong(2), row.getLong(3),
                row.getLong(4), row.getLong(5), row.getLong(6))).single();
    }

    private BigDecimal balance() {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = 'CENTRAL_FUNDING'")
                .query(BigDecimal.class).single();
    }

    private void assertReconciled() {
        assertThat(jdbc.sql("""
                SELECT count(*) FROM ledger_account a
                WHERE a.balance <> COALESCE((SELECT SUM(CASE
                    WHEN a.account_code = 'CENTRAL_FUNDING' AND l.entry_type = 'DEBIT' THEN l.amount
                    WHEN a.account_code = 'SYSTEM_CAPITAL' AND l.entry_type = 'CREDIT' THEN l.amount
                    ELSE -l.amount END) FROM ledger_entry l WHERE l.ledger_account_id = a.id), 0)
                """).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("""
                SELECT count(*) FROM (SELECT financial_transaction_id FROM ledger_entry GROUP BY financial_transaction_id
                    HAVING SUM(amount) FILTER (WHERE entry_type = 'DEBIT')
                    IS DISTINCT FROM SUM(amount) FILTER (WHERE entry_type = 'CREDIT')) imbalance
                """).query(Long.class).single()).isZero();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
