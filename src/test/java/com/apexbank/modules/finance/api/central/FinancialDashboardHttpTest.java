package com.apexbank.modules.finance.api.central;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.UserRole;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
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
    private static final Instant MIDNIGHT = Instant.parse("2099-01-30T18:30:00Z");
    @Autowired TestClock clock;
    @Autowired JsonMapper json;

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
        report(DASHBOARD + "/financial-activity", admin).andExpect(status().isForbidden());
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
