package com.apexbank.shared.security;

import com.apexbank.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import java.util.UUID;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "SMTP_HOST=smtp.example.com",
        "apexbank.auth.jwt.enabled=true",
        "apexbank.auth.jwt.access-signing-key=AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=",
        "apexbank.auth.jwt.refresh-signing-key=QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVpbXF1eX2A=",
        "apexbank.customer.profile.http-enabled=true"
})
@ActiveProfiles("prod")
@Import(TestcontainersConfiguration.class)
@TestPropertySource("/production-http-fixture.properties")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ProductionHttpDisabledIntegrationTest {
    @Autowired MockMvc mvc;

    @Test
    void productionDefaultsClosedWithPublicMinimalLiveness(@Autowired ApplicationContext context) throws Exception {
        assertThat(ProductionIngress.enabled(context.getEnvironment())).isFalse();
        assertThat(AuthHttpActivation.customerProfile(context.getEnvironment())).isFalse();
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk())
                .andExpect(jsonPath("$.details").doesNotExist()).andExpect(jsonPath("$.components").doesNotExist());
        mvc.perform(get("/api/v1/customers/me")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
    }

    @Test
    void authenticatedRolesCannotBypassGlobalSwitch(@Autowired TokenOperations tokens) throws Exception {
        for (UserRole role : UserRole.values()) {
            String bearer = "Bearer " + tokens.issueAccessToken(UUID.randomUUID(), role).tokenValue();
            for (String path : new String[]{"/api/v1/customers/me", "/api/v1/upis/pin/status",
                    "/api/v1/manager/branches", "/api/v1/admin/branches", "/actuator/health", "/actuator/info"}) {
                mvc.perform(get(path).header("Authorization", bearer)).andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
            }
        }
    }
}
