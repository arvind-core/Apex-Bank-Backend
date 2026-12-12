package com.apexbank.modules.finance.api.central;

import java.math.BigDecimal;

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
        assertThat(jdbc.sql("SELECT balance FROM ledger_account ORDER BY account_code").query(BigDecimal.class).list())
                .containsExactly(new BigDecimal("0.00"), new BigDecimal(maximum), new BigDecimal("0.00"),
                        new BigDecimal(maximum), new BigDecimal("0.00"));
        assertThat(jdbc.sql("SELECT count(*) FROM central_ledger_movement").query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_record").query(Long.class).single()).isEqualTo(1);
    }

    private ResultActions inject(String token, String amount) throws Exception {
        return http.perform(post("/api/v1/admin/ledger/central/injections").header(HttpHeaders.AUTHORIZATION, token)
                .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":%s,\"reason\":\"Precision limit fixture\"}".formatted(amount)));
    }
}
