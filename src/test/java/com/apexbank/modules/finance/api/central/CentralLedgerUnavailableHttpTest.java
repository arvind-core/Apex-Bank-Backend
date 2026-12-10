package com.apexbank.modules.finance.api.central;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.UserRole;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none",
        "apexbank.finance.central-ledger.http-enabled=true", "spring.application.name=central-ledger-unavailable-it"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CentralLedgerUnavailableHttpTest extends CentralLedgerHttpFixture {
    private static final String BASE = "/api/v1/admin/ledger/central";

    @Test
    void missingRetentionAndMissingSystemAccountFailSafely() throws Exception {
        String bearer = bearer(admin(), UserRole.ADMIN);
        http.perform(post(BASE + "/injections").header(HttpHeaders.AUTHORIZATION, bearer)
                        .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1.00,\"reason\":\"Missing policy fixture\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("FINANCIAL_OPERATION_FAILED"));
        assertThat(jdbc.sql("SELECT count(*) FROM financial_transaction").query(Long.class).single()).isZero();
        jdbc.sql("DELETE FROM ledger_account WHERE account_code = 'CENTRAL_FUNDING'").update();
        http.perform(get(BASE + "/position").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("FINANCIAL_OPERATION_FAILED"));
    }
}
