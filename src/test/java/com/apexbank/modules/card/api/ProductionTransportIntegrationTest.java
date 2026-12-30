package com.apexbank.modules.card.api;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.application.CardRevelations;
import com.apexbank.modules.customer.application.photo.ProfilePhotoAccess;
import com.apexbank.modules.customer.application.photo.ProfilePhotoLifecycle;
import com.apexbank.modules.customer.application.profile.CurrentCustomerProfile;
import com.apexbank.modules.statement.application.StatementFileAccess;
import com.apexbank.shared.security.ProductionHttpFixture;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.finance.central-ledger.http-enabled=true",
        "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.organization.http-enabled=true",
        "apexbank.account.http-enabled=true",
        "apexbank.customer.profile.http-enabled=true",
        "server.forward-headers-strategy=none",
        "apexbank.account.opening-retention=PT1H",
        "apexbank.auth.jwt.enabled=true",
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.session.enabled=true",
        "apexbank.auth.session.rate-limit.max-requests=30",
        "apexbank.auth.session.rate-limit.window=PT1M",
        "apexbank.card.number-reveal.enabled=true",
        "apexbank.card.cvv-reveal.enabled=true",
        "apexbank.card.cvv-reveal.active-key-version=1",
        "apexbank.auth.otp.rate-limit.issue-identity.max-requests=12",
        "apexbank.auth.otp.rate-limit.issue-ip.max-requests=200",
        "apexbank.auth.otp.rate-limit.verify-ip.max-requests=200",
        "spring.datasource.hikari.maximum-pool-size=4",
        "apexbank.upi.bank-suffix=credit.test"
})
@ActiveProfiles("prod")
@Import({TestcontainersConfiguration.class, DebitCardHttpIntegrationTest.RedisInfrastructure.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestPropertySource(locations = "/production-http-fixture.properties", properties = {
        "SMTP_HOST=127.0.0.1", "APEXBANK_PRODUCTION_ENABLED=true", "PRODUCTION_HTTP_ENABLED=true",
        "apexbank.statement.http-enabled=true", "apexbank.auth.otp.rate-limit.verify-identity.max-requests=20"
})
class ProductionTransportIntegrationTest {
    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        CreditCardHttpIntegrationTest.secrets(properties);
        properties.add("APEX_INGRESS_TOKEN", () -> ProductionHttpFixture.TOKEN);
        properties.add("APEX_PUBLIC_ORIGIN", () -> ProductionHttpFixture.ORIGIN);
    }

    @MockitoBean(enforceOverride = true) private StatementFileAccess files;
    @MockitoBean(enforceOverride = true) private ProfilePhotoLifecycle photos;
    @MockitoBean(enforceOverride = true) private ProfilePhotoAccess access;
    @MockitoBean(enforceOverride = true) private CurrentCustomerProfile profiles;
    @MockitoBean(enforceOverride = true) private CardRevelations cards;
    private MockMvc mvc;
    private String customer;
    private String manager;

    @BeforeEach
    void proxy(@Autowired MockMvc installed, @Autowired TokenOperations tokens) throws Exception {
        mvc = ProductionHttpFixture.proxy(installed);
        customer = "Bearer " + tokens.issueAccessToken(UUID.randomUUID(), UserRole.CUSTOMER).tokenValue();
        manager = "Bearer " + tokens.issueAccessToken(UUID.randomUUID(), UserRole.MANAGER).tokenValue();
    }

    @Test
    void statementsRetainAttachmentAndExactBytes() throws Exception {
        download("statement.pdf", "application/pdf", new byte[]{37, 80, 68, 70, 0, -1, 13, 10});
        download("statement.csv", "text/csv", "amount,reference\r\n1,test\r\n".getBytes(StandardCharsets.UTF_8));
    }

    private void download(String name, String type, byte[] bytes) throws Exception {
        UUID id = UUID.randomUUID();
        when(files.download(any(), eq(id))).thenReturn(new StatementFileAccess.Download(name, type, bytes));
        String path = "/api/v1/statements/" + id + "/file";
        mvc.perform(get(path).header("Authorization", manager)).andExpect(status().isForbidden());
        mvc.perform(get(path).header("Authorization", customer)).andExpect(status().isOk())
                .andExpect(content().contentType(type)).andExpect(content().bytes(bytes))
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"" + name + "\""))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cache-Control", "no-store, private"));
    }

    @Test
    void profileAndMultipartPreserveBoundaryAndBinaryContent() throws Exception {
        when(profiles.read(any())).thenReturn(new CurrentCustomerProfile.Profile(UUID.randomUUID(), "synthetic",
                "Fixture", null, null, null, null, null, null, ProfilePhotoAccess.Metadata.unavailable()));
        mvc.perform(get("/api/v1/customers/me").header("Authorization", customer)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.userId").value("synthetic"));
        String key = UUID.randomUUID().toString();
        String binary = "\u0089PNG\r\n\0\u00ff";
        String body = "--fixture\r\nContent-Disposition: form-data; name=\"photo\"; filename=\"test.png\"\r\n"
                + "Content-Type: image/png\r\n\r\n" + binary + "\r\n--fixture--\r\n";
        var result = new ProfilePhotoLifecycle.Result(UUID.randomUUID(), Instant.now(), true);
        when(photos.upload(any(), eq(true), eq(key), any(), eq("image/png"))).thenAnswer(call -> {
            assertThat(call.getArgument(3, InputStream.class).readAllBytes())
                    .isEqualTo(binary.getBytes(StandardCharsets.ISO_8859_1));
            return result;
        });
        when(access.written(any(), eq(result))).thenReturn(ProfilePhotoAccess.Metadata.unavailable());
        mvc.perform(post("/api/v1/customers/me/profile-photo").header("Authorization", customer)
                .header("Idempotency-Key", key).contentType("multipart/form-data; boundary=fixture")
                .content(body.getBytes(StandardCharsets.ISO_8859_1))).andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.available").value(false));
    }

    @Test
    void disclosureRequiresCustomerForBothCardFamilies() throws Exception {
        for (String family : new String[]{"credit-cards", "debit-cards"}) {
            UUID id = UUID.randomUUID();
            UUID request = UUID.randomUUID();
            UUID proof = UUID.randomUUID();
            String body = """
                    {"requestId":"%s","verificationChallengeId":"%s"}
                    """.formatted(request, proof);
            for (String kind : new String[]{"number-reveal", "cvv-reveal"}) {
                String path = "/api/v1/" + family + "/" + id + "/" + kind;
                boolean cvv = kind.equals("cvv-reveal");
                when(cards.disclose(any(), eq(id), any(), eq(request), eq(proof))).thenReturn(cvv
                        ? new CardRevelations.Cvv("123", 30) : new CardRevelations.Number("1234567890123456", 30));
                mvc.perform(post(path).header("Authorization", manager).contentType("application/json").content(body))
                        .andExpect(status().isForbidden());
                mvc.perform(post(path).header("Authorization", customer).contentType("application/json").content(body))
                        .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                        .andExpect(jsonPath(cvv ? "$.cvv" : "$.cardNumber").exists());
            }
        }
    }
}
