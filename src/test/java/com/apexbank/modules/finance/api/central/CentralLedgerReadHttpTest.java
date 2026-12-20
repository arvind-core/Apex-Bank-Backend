package com.apexbank.modules.finance.api.central;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.UserRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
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
        "apexbank.finance.central-ledger.http-enabled=true", "apexbank.finance.central-ledger.injection-retention=PT24H"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, CentralLedgerReadHttpTest.FixedTime.class})
class CentralLedgerReadHttpTest extends CentralLedgerHttpFixture {
    private static final String BASE = "/api/v1/admin/ledger/central";
    private static final Instant TRANSACTION_TIME = Instant.parse("2099-01-01T00:00:00Z");

    @Test
    void showsOnlyCommittedFundsAndReturnsStableFilteredHistory() throws Exception {
        UUID actor = admin();
        String token = bearer(actor, UserRole.ADMIN);
        http.perform(get(BASE + "/position").header(HttpHeaders.AUTHORIZATION, token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.balance").value(0)).andExpect(jsonPath("$.currency").value("INR"))
                .andExpect(jsonPath("$.positionAt").isString());
        history(token, "").andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.pageSize").value(20)).andExpect(jsonPath("$.totalPages").value(0));

        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        String originalKey = key();
        String first;
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var auditBlock = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("LOCK TABLE audit_log IN SHARE MODE").update();
                locked.countDown();
                try {
                    assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            var posting = workers.submit(() -> inject(token, originalKey, "1.25", "First"));
            try {
                awaitUncommittedPosting();
                http.perform(get(BASE + "/position").header(HttpHeaders.AUTHORIZATION, token))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.balance").value(0));
                history(token, "").andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
            } finally {
                release.countDown();
            }
            auditBlock.get(5, TimeUnit.SECONDS);
            first = posting.get(15, TimeUnit.SECONDS);
        }

        http.perform(get(BASE + "/position").header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.balance").value(1.25));
        String second = inject(token, key(), "2.75", "Second");
        assertThat(inject(token, originalKey, "1.25", "First")).isEqualTo(first);
        http.perform(get(BASE + "/position").header(HttpHeaders.AUTHORIZATION, token)).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.balance").value(4)).andExpect(jsonPath("$.positionAt").value(TRANSACTION_TIME.toString()));

        List<String> order = List.of(first, second).stream().sorted().toList();
        history(token, "?page=0&pageSize=1&sort=transactionAt,asc&type=CENTRAL_FUND_INJECTION&from=2099-01-01&to=2099-01-01")
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.totalPages").value(2)).andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.items[0].transactionReference").value(order.getFirst()))
                .andExpect(jsonPath("$.items[0].transactionAt").value(TRANSACTION_TIME.toString()))
                .andExpect(jsonPath("$.items[0].direction").value("INCREASE"));
        history(token, "?page=1&pageSize=1&sort=transactionAt,asc")
                .andExpect(jsonPath("$.items[0].transactionReference").value(order.getLast()));
        history(token, "?page=2&pageSize=1").andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.totalElements").value(2));
        history(token, "?from=2099-01-02").andExpect(jsonPath("$.totalElements").value(0));
        var all = new JsonMapper().readTree(history(token, "").andReturn().getResponse().getContentAsString());
        assertThat(all.get("items").get(0).get("transactionReference").stringValue()).isEqualTo(order.getLast());
        for (var item : all.get("items")) {
            boolean original = item.get("transactionReference").stringValue().equals(first);
            assertThat(item.get("previousBalance").decimalValue()).isEqualByComparingTo(original ? "0.00" : "1.25");
            assertThat(item.get("resultingBalance").decimalValue()).isEqualByComparingTo(original ? "1.25" : "4.00");
            assertThat(item.get("reason").stringValue()).isEqualTo(original ? "First" : "Second");
            assertThat(item.propertyNames()).containsExactlyInAnyOrder("transactionReference", "movementType", "direction",
                    "amount", "previousBalance", "resultingBalance", "reason", "transactionAt");
        }
    }

    @ParameterizedTest
    @CsvSource({"page,-1", "page,2147483648", "pageSize,101", "pageSize,0", "sort,amount", "type,TRANSFER",
            "from,2099-02-30", "actorId,customer"})
    void rejectsUnsupportedOrInvalidParameters(String name, String value) throws Exception {
        http.perform(get(BASE + "/movements").param(name, value).header(HttpHeaders.AUTHORIZATION, bearer(admin(), UserRole.ADMIN)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void rejectsIneligibleCallersAndAmbiguousParameters() throws Exception {
        http.perform(get(BASE + "/position")).andExpect(status().isUnauthorized());
        history(bearer(UUID.randomUUID(), UserRole.MANAGER), "").andExpect(status().isForbidden());
        UUID actor = admin();
        String token = bearer(actor, UserRole.ADMIN);
        http.perform(get("/api/v1/admin/dashboard/financial-summary").header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isForbidden());
        http.perform(get("/api/v1/admin/dashboard/financial-activity").header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isForbidden());
        history(token, "?page=1&page=2").andExpect(status().isBadRequest());
        history(token, "?from=2099-02-01&to=2099-01-01").andExpect(status().isBadRequest());
        jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE user_account_id = :id").param("id", actor).update();
        history(token, "").andExpect(status().isUnauthorized());
        http.perform(get(BASE + "/position").header(HttpHeaders.AUTHORIZATION, token)).andExpect(status().isUnauthorized());
    }

    private void awaitUncommittedPosting() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM pg_locks WHERE relation = 'audit_log'::regclass
                        AND mode = 'RowExclusiveLock' AND NOT granted)
                    """).query(Boolean.class).single()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("The posting did not reach the audit write");
    }

    private ResultActions history(String token, String parameters) throws Exception {
        return http.perform(get(BASE + "/movements" + parameters).header(HttpHeaders.AUTHORIZATION, token));
    }

    private String inject(String token, String key, String amount, String reason) throws Exception {
        String body = http.perform(post(BASE + "/injections").header(HttpHeaders.AUTHORIZATION, token)
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":%s,\"reason\":\"%s\"}".formatted(amount, reason)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return new JsonMapper().readTree(body).get("transactionReference").stringValue();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedTime {
        @Bean
        @Primary
        Clock centralLedgerTestClock() {
            return Clock.fixed(TRANSACTION_TIME, ZoneOffset.UTC);
        }
    }
}
