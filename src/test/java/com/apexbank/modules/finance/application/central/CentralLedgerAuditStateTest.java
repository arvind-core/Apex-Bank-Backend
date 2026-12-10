package com.apexbank.modules.finance.application.central;

import java.math.BigDecimal;
import java.util.Map;

import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.audit.domain.AuditStatePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class CentralLedgerAuditStateTest {
    @Test
    void acceptsCanonicalBalanceAndKeepsExistingStatusState() {
        assertThat(AuditState.centralLedgerBalance(new BigDecimal("99999999999999999.99"))).isNotNull();
        assertThat(AuditStatePolicy.validateAndCopy(Map.of("centralLedgerBalance", "0.00")))
                .containsExactlyEntriesOf(Map.of("centralLedgerBalance", "0.00"));
        assertThat(AuditStatePolicy.validateAndCopy(Map.of("status", "ACTIVE"))).containsEntry("status", "ACTIVE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1.00", "01.00", "1", "1.0", "1.001", "1e0", "100000000000000000.00", "secret"})
    void rejectsNoncanonicalOrSensitiveBalanceState(String value) {
        assertThatIllegalArgumentException().isThrownBy(() ->
                AuditStatePolicy.validateAndCopy(Map.of("centralLedgerBalance", value)));
    }

    @Test
    void doesNotAllowArbitraryExtraFields() {
        assertThatIllegalArgumentException().isThrownBy(() -> AuditStatePolicy.validateAndCopy(
                Map.of("centralLedgerBalance", "1.00", "password", "fixture")));
    }
}
