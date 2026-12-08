package com.apexbank.modules.auth.infrastructure.security.jwt;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;

import java.time.Clock;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static com.apexbank.modules.auth.infrastructure.security.jwt.JwtTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Import({
        TestcontainersConfiguration.class,
        JwtSecurityIntegrationTest.ProbeConfiguration.class
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=false",
        "apexbank.auth.jwt.access-signing-key=invalid-access-secret",
        "apexbank.auth.jwt.refresh-signing-key=invalid-refresh-secret",
        "apexbank.auth.otp.enabled=false",
        "apexbank.auth.otp.http-enabled=false"
})
class JwtDisabledSecurityIntegrationTest {

    private static final String CUSTOMER_PROBE =
            "/api/v1/customers/jwt-test-probe";

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private Clock clock;

    @Autowired
    private FilterChainProxy filterChainProxy;

    @Test
    void disabledJwtDoesNotRegisterCryptographicBeans() {

        assertThat(context.getBeansOfType(
                JwtCryptoProperties.class
        )).isEmpty();

        assertThat(context.getBeansOfType(
                JwtSigningKeys.class
        )).isEmpty();

        assertThat(context.getBeansOfType(
                TokenOperations.class
        )).isEmpty();

        assertThat(context.getBeansOfType(
                JwtDecoder.class
        )).isEmpty();

        assertThat(context.getBeansOfType(
                JwtAuthenticationConverter.class
        )).isEmpty();
    }

    @Test
    void disabledJwtDoesNotRegisterBearerFilter() {

        var filters = filterChainProxy
                .getFilters(CUSTOMER_PROBE);

        assertThat(filters)
                .noneMatch(
                        BearerTokenAuthenticationFilter.class
                                ::isInstance
                );
    }

    @Test
    void disabledJwtDoesNotAuthenticateValidAccessToken()
            throws Exception {

        // Created outside the disabled application context.
        String token = tokenOperations(clock.instant())
                .issueAccessToken(
                        USER_ID,
                        UserRole.CUSTOMER
                )
                .tokenValue();

        MvcResult result = mockMvc.perform(
                        get(CUSTOMER_PROBE)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer " + token
                                )
                )
                .andExpect(status().isUnauthorized())
                .andExpect(
                        jsonPath("$.code")
                                .value("AUTHENTICATION_REQUIRED")
                )
                .andExpect(
                        header().doesNotExist(
                                HttpHeaders.WWW_AUTHENTICATE
                        )
                )
                .andExpect(
                        cookie().doesNotExist("JSESSIONID")
                )
                .andReturn();

        assertThat(result.getRequest().getSession(false))
                .isNull();

        assertThat(result.getResponse().getContentAsString())
                .doesNotContain(token);
    }

    @Test
    void anonymousRequestRetainsExistingUnauthorizedContract()
            throws Exception {

        mockMvc.perform(get(CUSTOMER_PROBE))
                .andExpect(status().isUnauthorized())
                .andExpect(
                        jsonPath("$.code")
                                .value("AUTHENTICATION_REQUIRED")
                )
                .andExpect(
                        jsonPath("$.message").value(
                                "Authentication is required "
                                        + "to access this resource."
                        )
                )
                .andExpect(
                        jsonPath("$.fieldErrors").isEmpty()
                )
                .andExpect(
                        jsonPath("$.traceId").isNotEmpty()
                )
                .andExpect(
                        header().exists("X-Trace-Id")
                )
                .andExpect(
                        header().doesNotExist(
                                HttpHeaders.WWW_AUTHENTICATE
                        )
                );
    }

    @Test
    void disabledJwtPreservesPublicHealthEndpoint()
            throws Exception {

        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.status").value("UP")
                );
    }

    @Test
    void disabledJwtDoesNotProcessMalformedBearerCredentials()
            throws Exception {

        mockMvc.perform(
                        get("/actuator/health")
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer aaa.bbb.ccc"
                                )
                )
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.status").value("UP")
                )
                .andExpect(
                        header().doesNotExist(
                                HttpHeaders.WWW_AUTHENTICATE
                        )
                );
    }
}
