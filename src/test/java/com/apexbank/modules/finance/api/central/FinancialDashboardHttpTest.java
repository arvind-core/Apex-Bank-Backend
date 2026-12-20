package com.apexbank.modules.finance.api.central;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.UserRole;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mockingDetails;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none",
        "spring.datasource.hikari.maximum-pool-size=3",
        "apexbank.organization.http-enabled=true", "apexbank.finance.central-ledger.http-enabled=true",
        "apexbank.finance.central-ledger.injection-retention=PT24H",
        "apexbank.organization.branch-creation-retention=PT1H"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import({TestcontainersConfiguration.class, FinancialDashboardHttpTest.FixedTime.class})
class FinancialDashboardHttpTest extends CentralLedgerHttpFixture {
    private static final String DASHBOARD = "/api/v1/admin/dashboard";
    private static final String BANK = DASHBOARD + "/financial-summary";
    private static final String ACTIVITY = DASHBOARD + "/financial-activity";
    private static final Instant MIDNIGHT = Instant.parse("2099-01-30T18:30:00Z");
    @Autowired TestClock clock;
    @Autowired JsonMapper json;
    @MockitoSpyBean JdbcClient observedJdbc;

    @Test
    void readsExactPositionsAndInclusiveIndiaWindowsAcrossAConcurrentCommit() throws Exception {
        clock.now = MIDNIGHT.minusSeconds(1);
        String admin = bearer(admin(), UserRole.ADMIN);
        report(BANK, admin).andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.centralLedgerBalance").value(0))
                .andExpect(jsonPath("$.branchCounts.total").value(0))
                .andExpect(jsonPath("$.branchTotals.branchFunds").value(0))
                .andExpect(jsonPath("$.branchTotals.customerDepositPosition").value(0))
                .andExpect(jsonPath("$.movements").isEmpty());
        inject(admin, "70.25");
        clock.now = MIDNIGHT;

        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var blocker = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("LOCK TABLE branch IN ACCESS EXCLUSIVE MODE").update();
                held.countDown();
                try {
                    assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }));
            try {
                assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
                var snapshot = workers.submit(() -> report(BANK, admin)
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.centralLedgerBalance").value(70.25))
                        .andExpect(jsonPath("$.bankOnly.centralFundInjections.amount").value(70.25))
                        .andExpect(jsonPath("$.bankOnly.centralFundInjections.count").value(1)));
                awaitBranchRead();
                inject(admin, "10.12");
                release.countDown();
                snapshot.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            blocker.get(5, TimeUnit.SECONDS);
        }

        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                    otp_resend_cooldown_seconds, initial_branch_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 25.00, now(), now())
                """).update();
        UUID first = openBranch(admin);
        openBranch(admin);
        report(BANK, admin).andExpect(status().isOk())
                .andExpect(jsonPath("$.asOf").value(MIDNIGHT.toString()))
                .andExpect(jsonPath("$.currency").value("INR"))
                .andExpect(jsonPath("$.window.from").value("2099-01-02"))
                .andExpect(jsonPath("$.window.until").value("2099-01-31"))
                .andExpect(jsonPath("$.centralLedgerBalance").value(30.37))
                .andExpect(jsonPath("$.branchCounts.active").value(2))
                .andExpect(jsonPath("$.branchTotals.branchFunds").value(50))
                .andExpect(jsonPath("$.activity.initialBranchAllocations.count").value(2))
                .andExpect(jsonPath("$.activity.initialBranchAllocations.amount").value(50))
                .andExpect(jsonPath("$.activity.creditCardPayments.count").value(0))
                .andExpect(jsonPath("$.bankOnly.centralFundInjections.count").value(2))
                .andExpect(jsonPath("$.bankOnly.centralFundInjections.amount").value(80.37));
        report(BANK + "?from=2099-01-30&until=2099-01-30", admin).andExpect(status().isOk())
                .andExpect(jsonPath("$.centralLedgerBalance").value(30.37))
                .andExpect(jsonPath("$.bankOnly.centralFundInjections.amount").value(70.25))
                .andExpect(jsonPath("$.activity.initialBranchAllocations.count").value(0));
        report(BANK + "?from=2099-01-31&until=2099-01-31", admin).andExpect(status().isOk())
                .andExpect(jsonPath("$.bankOnly.centralFundInjections.amount").value(10.12))
                .andExpect(jsonPath("$.activity.initialBranchAllocations.amount").value(50));
        String branchPath = DASHBOARD + "/branches/" + first + "/financial";
        report(branchPath, admin).andExpect(status().isOk())
                .andExpect(jsonPath("$.branchId").value(first.toString()))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.positions.branchFunds").value(25))
                .andExpect(jsonPath("$.positions.customerDepositPosition").value(0))
                .andExpect(jsonPath("$.activity.initialBranchAllocations.count").value(1))
                .andExpect(jsonPath("$.movements[0].positionType").value("BRANCH_FUNDS"))
                .andExpect(jsonPath("$.movements[0].direction").value("INCREASE"))
                .andExpect(jsonPath("$.bankOnly").doesNotExist());

        var summary = body(report(BANK, admin));
        var defaults = body(report(ACTIVITY, admin));
        assertThat(defaults.path("totalElements").asLong()).isEqualTo(4);
        assertThat(defaults.path("pageSize").asInt()).isEqualTo(20);
        assertThat(defaults.path("window")).isEqualTo(summary.path("window"));
        assertThat(defaults.path("asOf")).isEqualTo(summary.path("asOf"));
        String today = "?from=2099-01-31&until=2099-01-31";
        String allocations = today + "&transactionType=BRANCH_INITIAL_FUNDING";
        var ascending = references(admin, today, "asc");
        var descending = references(admin, today, "desc");
        assertThat(ascending).hasSize(3).doesNotHaveDuplicates().isSorted();
        Collections.reverse(descending);
        assertThat(descending).isEqualTo(ascending);
        var initial = body(report(ACTIVITY + allocations, admin));
        assertActivity(initial, summary.path("activity").path("initialBranchAllocations"));
        var origin = body(report(ACTIVITY + allocations + "&branchId=" + first, admin));
        assertThat(origin.path("totalElements").asLong()).isOne();
        assertThat(origin.path("items").get(0).path("branchIds").get(0).asString()).isEqualTo(first.toString());
        assertThat(origin.path("items").get(0).path("branchAttribution").asString()).isEqualTo("BRANCH");
        assertThat(origin.path("items").get(0).path("transactionAt").asString()).isEqualTo(MIDNIGHT.toString());
        var injections = body(report(ACTIVITY + "?transactionType=CENTRAL_FUND_INJECTION", admin));
        assertActivity(injections, summary.path("bankOnly").path("centralFundInjections"));
        assertThat(injections.path("items").get(0).path("branchAttribution").asString()).isEqualTo("BANK_ONLY");
        assertThat(injections.path("items").get(0).path("branchIds").size()).isZero();
        assertThat(body(report(ACTIVITY + "?from=2099-01-30&until=2099-01-30", admin)).path("totalElements").asLong()).isOne();
        report(ACTIVITY + "?transactionType=CENTRAL_FUND_INJECTION&branchId=" + first, admin)
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        for (int size : List.of(1, 100)) {
            clearInvocations(observedJdbc);
            report(ACTIVITY + today + "&pageSize=" + size, admin).andExpect(status().isOk());
            assertThat(activityQueries()).isEqualTo(2);
            clearInvocations(observedJdbc);
            report(ACTIVITY + allocations + "&branchId=" + first + "&pageSize=" + size, admin).andExpect(status().isOk());
            assertThat(activityQueries()).isEqualTo(3);
        }
        assertThat(body(report(BANK, admin))).isEqualTo(summary);
    }

    @Test
    void enforcesAuthorizationOriginAndStrictInput() throws Exception {
        http.perform(get(BANK)).andExpect(status().isUnauthorized());
        for (var role : new UserRole[]{UserRole.MANAGER, UserRole.CUSTOMER}) {
            report(BANK, bearer(UUID.randomUUID(), role)).andExpect(status().isForbidden());
        }
        UUID actor = admin();
        String admin = bearer(actor, UserRole.ADMIN);
        http.perform(post(BANK).header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isForbidden());
        http.perform(get(ACTIVITY)).andExpect(status().isUnauthorized());
        http.perform(post(ACTIVITY).header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isForbidden());
        report(ACTIVITY, bearer(UUID.randomUUID(), UserRole.MANAGER)).andExpect(status().isForbidden());
        http.perform(get(ACTIVITY).header(HttpHeaders.AUTHORIZATION, admin).header(HttpHeaders.ORIGIN, "https://other.example"))
                .andExpect(status().isForbidden());
        http.perform(get(ACTIVITY).header(HttpHeaders.AUTHORIZATION, admin).header(HttpHeaders.ORIGIN, "http://localhost"))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        http.perform(get(BANK).header(HttpHeaders.AUTHORIZATION, admin).header(HttpHeaders.ORIGIN, "https://other.example"))
                .andExpect(status().isForbidden());
        http.perform(get(BANK).header(HttpHeaders.AUTHORIZATION, admin).header("Sec-Fetch-Site", "cross-site"))
                .andExpect(status().isForbidden());
        http.perform(get(BANK).header(HttpHeaders.AUTHORIZATION, admin).header(HttpHeaders.ORIGIN, "http://localhost"))
                .andExpect(status().isOk());
        for (String query : new String[]{"?from=2099-01-01", "?until=2099-01-01", "?from=2099-01-02&until=2099-01-01",
                "?from=2099-02-29&until=2099-03-01", "?from=0000-01-01&until=0000-01-01",
                "?from=2099-01-01&until=2100-01-02", "?from=2099-01-01&from=2099-01-01&until=2099-01-01", "?page=0"}) {
            report(BANK + query, admin).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        report(BANK + "?from=2099-01-01&until=2100-01-01", admin).andExpect(status().isOk());
        report(DASHBOARD + "/branches/1-1-1-1-1/financial", admin).andExpect(status().isBadRequest());
        report(DASHBOARD + "/branches/" + UUID.randomUUID() + "/financial", admin).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("BRANCH_NOT_FOUND"));
        jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE user_account_id = :id").param("id", actor).update();
        report(BANK, admin).andExpect(status().isUnauthorized());
        report(ACTIVITY, admin).andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsInvalidActivityFiltersAndRedactsStoredFailures() throws Exception {
        String admin = bearer(admin(), UserRole.ADMIN);
        for (String query : List.of("?transactionType=loan_payment", "?transactionType=TRANSFER",
                "?status=PENDING", "?status=FAILED&status=SUCCESS", "?sort=amount,asc", "?page=1001", "?page=-1",
                "?pageSize=0", "?pageSize=101", "?page=2147483648", "?page=0&page=1", "?type=LOAN_PAYMENT",
                "?from=2099-02-29&until=2099-03-01", "?from=2099-01-01", "?branchId=1-1-1-1-1")) {
            report(ACTIVITY + query, admin).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        report(ACTIVITY + "?branchId=" + UUID.randomUUID(), admin).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("BRANCH_NOT_FOUND"));
        report(ACTIVITY + "?page=1000&pageSize=1&from=2080-01-01&until=2080-12-31", admin)
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.totalPages").value(0));
        jdbc.sql("""
                INSERT INTO financial_transaction (id, transaction_reference, transaction_type, status, amount,
                    transaction_at, created_at, remark, failure_reason)
                VALUES (gen_random_uuid(), 'FT-TEST-DECLINE', 'CENTRAL_FUND_INJECTION', 'FAILED', 81.43,
                        '2099-01-07 19:00:00+00', '2099-01-07 19:00:00+00', 'fixture remark', 'fixture failure')
                """).update();
        String window = "?from=2099-01-08&until=2099-01-08";
        report(ACTIVITY + window, admin).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        var failed = body(report(ACTIVITY + window + "&status=FAILED", admin));
        assertThat(failed.path("totalElements").asLong()).isOne();
        var item = failed.path("items").get(0);
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("transactionReference", "transactionType",
                "transactionAt", "currency", "amount", "status", "kind", "branchAttribution", "branchIds");
        assertThat(item.path("status").asString()).isEqualTo("FAILED");
        assertThat(item.path("amount").decimalValue()).isEqualByComparingTo("81.43");
        assertThat(item.path("kind").asString()).isEqualTo("ADMINISTRATIVE_ACCOUNTING");
        assertThat(item.path("branchAttribution").asString()).isEqualTo("BANK_ONLY");
        assertThat(item.toString()).doesNotContain("fixture remark", "fixture failure");
    }

    @Test
    void unavailableCentralStateUsesSanitizedError() {
        String admin = bearer(admin(), UserRole.ADMIN);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.sql("UPDATE ledger_account SET status = 'INACTIVE' WHERE account_code = 'CENTRAL_FUNDING'").update();
            try {
                report(BANK, admin).andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.code").value("FINANCIAL_OPERATION_FAILED"))
                        .andExpect(jsonPath("$.message").value("The financial position is unavailable."));
            } catch (Exception failure) {
                throw new AssertionError(failure);
            } finally {
                tx.setRollbackOnly();
            }
        });
    }

    @Test
    void existingBranchWithoutMandatoryPositionIsUnavailableInBothReports() {
        String admin = bearer(admin(), UserRole.ADMIN);
        UUID branch = UUID.randomUUID();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            // The deferred foreign key prevents saving this incomplete state. Observe it only in this rolled-back fixture.
            jdbc.sql("""
                    INSERT INTO branch (id, branch_code, name, address, status, created_at, updated_at)
                    VALUES (:id, 'MISSING-POSITION', 'Synthetic branch', 'Synthetic address', 'INACTIVE', now(), now())
                    """).param("id", branch).update();
            try {
                for (String uri : new String[]{BANK, DASHBOARD + "/branches/" + branch + "/financial"}) {
                    report(uri, admin).andExpect(status().isServiceUnavailable())
                            .andExpect(jsonPath("$.code").value("FINANCIAL_OPERATION_FAILED"));
                }
            } catch (Exception failure) {
                throw new AssertionError(failure);
            } finally {
                tx.setRollbackOnly();
            }
        });
    }

    private ResultActions report(String uri, String token) throws Exception {
        return http.perform(get(uri).header(HttpHeaders.AUTHORIZATION, token));
    }

    private JsonNode body(ResultActions response) throws Exception {
        return json.readTree(response.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private long activityQueries() {
        return mockingDetails(observedJdbc).getInvocations().stream().filter(i -> i.getMethod().getName().equals("sql"))
                .map(i -> i.<String>getArgument(0))
                .filter(sql -> sql.startsWith("WITH candidates AS") || sql.startsWith("SELECT EXISTS (SELECT 1 FROM branch "))
                .count();
    }

    private List<String> references(String admin, String window, String order) throws Exception {
        var references = new ArrayList<String>();
        for (int page = 0; page < 3; page++) {
            var response = body(report(ACTIVITY + window + "&sort=transactionAt," + order + "&pageSize=1&page=" + page, admin));
            assertThat(response.path("totalPages").asInt()).isEqualTo(3);
            assertThat(response.path("page").asInt()).isEqualTo(page);
            references.add(response.path("items").get(0).path("transactionReference").asString());
        }
        return references;
    }

    private static void assertActivity(JsonNode page, JsonNode summary) {
        assertThat(page.path("totalElements").asLong()).isEqualTo(summary.path("count").asLong());
        var sum = java.math.BigDecimal.ZERO;
        for (var item : page.path("items")) {
            sum = sum.add(item.path("amount").decimalValue());
        }
        assertThat(sum).isEqualByComparingTo(summary.path("amount").decimalValue());
    }

    private void inject(String token, String amount) throws Exception {
        http.perform(post("/api/v1/admin/ledger/central/injections").header(HttpHeaders.AUTHORIZATION, token)
                .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":" + amount + ",\"reason\":\"Synthetic funding\"}")).andExpect(status().isCreated());
    }

    private UUID openBranch(String token) throws Exception {
        UUID manager = jdbc.sql("SELECT id FROM employee WHERE user_account_id = :user")
                .param("user", employee(UserRole.MANAGER)).query(UUID.class).single();
        var response = http.perform(post("/api/v1/admin/branches").header(HttpHeaders.AUTHORIZATION, token)
                .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON).content("""
                {"branchCode":"BR-%s","name":"Test Branch","location":{"address":"10 Test Road"},"managerId":"%s"}
                """.formatted(key().substring(0, 12).toUpperCase(java.util.Locale.ROOT), manager)))
                .andExpect(status().isCreated()).andReturn().getResponse();
        return UUID.fromString(json.readTree(response.getContentAsString()).path("branchId").stringValue());
    }

    private void awaitBranchRead() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM pg_locks WHERE relation = 'branch'::regclass
                        AND mode = 'AccessShareLock' AND NOT granted)
                    """).query(Boolean.class).single()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("The dashboard did not reach the branch position read");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedTime {
        @Bean
        @Primary
        TestClock dashboardClock() {
            return new TestClock();
        }
    }

    static final class TestClock extends Clock {
        volatile Instant now = MIDNIGHT;

        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
