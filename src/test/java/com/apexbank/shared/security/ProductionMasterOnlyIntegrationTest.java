package com.apexbank.shared.security;

import com.apexbank.shared.scheduling.Production;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "APEXBANK_PRODUCTION_ENABLED=true")
class ProductionMasterOnlyIntegrationTest extends ProductionHttpDisabledIntegrationTest {
    @Test
    void masterIsEnabledWithoutBankingHttp(@Autowired Environment environment) {
        assertThat(Production.enabled(environment)).isTrue();
        assertThat(ProductionIngress.enabled(environment)).isFalse();
    }
}
