package com.apexbank.modules.finance.api.central;

import java.math.BigDecimal;
import java.util.Map;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.UserRole;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none",
        "apexbank.finance.central-ledger.http-enabled=true", "apexbank.finance.central-ledger.injection-retention=PT24H",
        "spring.application.name=central-ledger-limits-it"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CentralLedgerLimitsHttpTest extends CentralLedgerHttpFixture {
    @Test
    void acceptsTheExactMaximumAndRejectsTheNextCentAtomically() throws Exception {
        String token = bearer(admin(), UserRole.ADMIN);
        String maximum = "99999999999999999.99";
        String receipt = inject(token, maximum).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        assertThat(receipt).contains("\"amount\":" + maximum, "\"resultingBalance\":" + maximum);
        inject(token, "0.01").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FINANCIAL_OPERATION_FAILED"));
        var zero = new BigDecimal("0.00");
        var full = new BigDecimal(maximum);
        assertThat(jdbc.sql("SELECT account_code, balance FROM ledger_account ORDER BY account_code")
                .query((row, index) -> Map.entry(row.getString("account_code"), row.getBigDecimal("balance"))).list())
                .containsExactly(Map.entry("ACCOUNT_OPENING_EXPENSE", zero), Map.entry("CARD_PURCHASE_BACKING", zero),
                        Map.entry("CENTRAL_FUNDING", full), Map.entry("CREDIT_CARD_RECEIVABLES", zero),
                        Map.entry("CREDIT_CARD_REPAYMENT_BACKING", zero), Map.entry("CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY", zero),
                        Map.entry("FEE_INCOME", zero), Map.entry("INTEREST_INCOME", zero),
                        Map.entry("LOAN_FEE_BACKING", zero), Map.entry("LOAN_INTEREST_INCOME", zero), Map.entry("LOAN_RECEIVABLES", zero),
                        Map.entry("MERCHANT_SETTLEMENT_CLEARING", zero), Map.entry("REWARDS_EXPENSE", zero),
                        Map.entry("REWARDS_LIABILITY", zero), Map.entry("SYSTEM_CAPITAL", full),
                        Map.entry("TRANSFER_FEE_BACKING", zero));
        assertThat(jdbc.sql("SELECT count(*) FROM central_ledger_movement").query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_record").query(Long.class).single()).isEqualTo(1);
    }

    private ResultActions inject(String token, String amount) throws Exception {
        return http.perform(post("/api/v1/admin/ledger/central/injections").header(HttpHeaders.AUTHORIZATION, token)
                .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":%s,\"reason\":\"Precision limit fixture\"}".formatted(amount)));
    }
}
