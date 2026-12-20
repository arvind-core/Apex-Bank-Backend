package com.apexbank.modules.organization.api.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {"apexbank.auth.jwt.enabled=true", "apexbank.organization.http-enabled=true"})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class BankConfigurationCatalogIntegrationTest {
    private static final String ROOT = "/api/v1/admin/configuration";
    private static final String HISTORY = ROOT + "/history";
    private static final String SETTINGS = ROOT + "/settings/";

    @Autowired private MockMvc http;
    @Autowired private JdbcClient jdbc;
    @Autowired private JsonMapper json;
    @Autowired private EntityManager entities;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private TokenOperations tokens;

    @DynamicPropertySource
    static void configureJwt(DynamicPropertyRegistry registry) {
        String access = testKey();
        String refresh = testKey();
        registry.add("apexbank.auth.jwt.access-signing-key", () -> access);
        registry.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
    }

    @BeforeEach
    void initialize() {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                        otp_consumption_seconds, otp_resend_cooldown_seconds, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, now(), now()) ON CONFLICT (id) DO NOTHING
                """).update();
    }

    @Test
    void advertisesExactlyTheSupportedPoliciesWithOneSharedVersion() throws Exception {
        var admin = actor(UserRole.ADMIN);
        var expected = Map.ofEntries(
                Map.entry("debit-cards", List.of("debitCardPolicy")),
                Map.entry("credit-cards", List.of("creditCardPolicy")),
                Map.entry("trust-score", List.of("trustScorePolicy", "initialTrustScore")),
                Map.entry("loans", List.of("loanValidityPolicy")),
                Map.entry("branch-transfers", List.of("branchTransferValidityPolicy")),
                Map.entry("branch-funding", List.of("branchFundingPolicy", "initialBranchFunding")),
                Map.entry("profile-changes", List.of("profileChangeValidityPolicy")),
                Map.entry("authentication", List.of("customerOtpPolicy")),
                Map.entry("accounts", List.of("openingFundingPolicy", "accountClosurePolicy")),
                Map.entry("branch-operations", List.of("managerDeactivationGraceDays")),
                Map.entry("money-requests", List.of("moneyRequestValidityHours")),
                Map.entry("scheduled-payments", List.of("scheduledPaymentPolicy")),
                Map.entry("beneficiaries", List.of("maxBeneficiaries")),
                Map.entry("upi", List.of("maxCustomUpisPerAccount")),
                Map.entry("transactions", List.of("transferPolicy")));
        var categories = ok(admin, get(ROOT + "/categories"));
        assertThat(categories.valueStream().map(category -> category.get("category").asString()).toList())
                .containsExactlyInAnyOrderElementsOf(expected.keySet());
        long version = jdbc.sql("SELECT configuration_version FROM bank_configuration").query(Long.class).single();
        for (var entry : expected.entrySet()) {
            var settings = ok(admin, get(ROOT + "/categories/" + entry.getKey() + "/settings"));
            assertThat(settings.valueStream().map(setting -> setting.get("settingKey").asString()).toList())
                    .containsExactlyElementsOf(entry.getValue());
            for (var setting : settings) {
                assertThat(setting.get("category").asString()).isEqualTo(entry.getKey());
                assertThat(setting.get("version").asLong()).isEqualTo(version);
                assertThat(setting.get("description").asString()).isNotBlank();
                assertThat(setting.get("effect").asString()).isNotBlank();
                assertThat(setting.get("fields").size()).isPositive();
                boolean established = !List.of("customerOtpPolicy", "initialTrustScore", "openingFundingPolicy",
                        "initialBranchFunding", "managerDeactivationGraceDays", "accountClosurePolicy",
                        "moneyRequestValidityHours", "scheduledPaymentPolicy", "maxBeneficiaries",
                        "maxCustomUpisPerAccount", "transferPolicy").contains(setting.get("settingKey").asString());
                assertThat(setting.get("configurable").asBoolean()).isEqualTo(established);
                assertThat(ok(admin, get(SETTINGS + setting.get("settingKey").asString()))).isEqualTo(setting);
            }
        }
    }

    @Test
    void showsExactConstraintsAndPreservesUnsetAndPartialValues() throws Exception {
        var admin = actor(UserRole.ADMIN);
        read(admin, get(SETTINGS + "customerOtpPolicy").header(HttpHeaders.ORIGIN, "http://localhost"))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.value.validitySeconds").value(300))
                .andExpect(jsonPath("$.fields[1].unit").value("seconds"))
                .andExpect(jsonPath("$.fields[1].minimum").value(30))
                .andExpect(jsonPath("$.fields[1].maximum").value(900));
        read(admin, get(SETTINGS + "managerDeactivationGraceDays"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("UNCONFIGURED"))
                .andExpect(jsonPath("$.value").doesNotExist()).andExpect(jsonPath("$.fields[0].minimum").value(15))
                .andExpect(jsonPath("$.fields[0].maximum").value(90));
        read(admin, get(SETTINGS + "accountClosurePolicy"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PARTIAL"))
                .andExpect(jsonPath("$.value.coolingDays").value(90))
                .andExpect(jsonPath("$.value.requestValidityHours").doesNotExist());
        read(admin, get(SETTINGS + "openingFundingPolicy")).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("UNCONFIGURED")).andExpect(jsonPath("$.value").doesNotExist());
        jdbc.sql("UPDATE bank_configuration SET initial_savings_account_funding = 12.34").update();
        try {
            var opening = ok(admin, get(SETTINGS + "openingFundingPolicy"));
            assertThat(opening.get("state").asString()).isEqualTo("PARTIAL");
            assertThat(opening.get("value").get("savings").decimalValue()).isEqualByComparingTo("12.34");
            assertThat(opening.get("value").path("current").isNull()).isTrue();
            assertThat(opening.get("fields").get(0).get("maximum").decimalValue())
                    .isEqualByComparingTo("99999999999999999.99");
            assertThat(opening.get("fields").get(0).get("fractionalDigits").asInt()).isEqualTo(2);
        } finally {
            jdbc.sql("UPDATE bank_configuration SET initial_savings_account_funding = NULL").update();
        }
    }

    @Test
    void isolatesInvalidStoredCombinedPolicyFromOtherReads() throws Exception {
        var admin = actor(UserRole.ADMIN);
        jdbc.sql("""
                UPDATE bank_configuration SET transfer_minimum = 5, transfer_maximum = 10,
                    transfer_daily_maximum = 50, transfer_otp_threshold = 2, upi_maximum = 1
                """).update();
        try {
            read(admin, get(SETTINGS + "transferPolicy")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("INVALID")).andExpect(jsonPath("$.value").doesNotExist());
            read(admin, get(SETTINGS + "loanValidityPolicy")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("CONFIGURED"));
            jdbc.sql("UPDATE bank_configuration SET upi_maximum = NULL").update();
            read(admin, get(SETTINGS + "transferPolicy")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("CONFIGURED"))
                    .andExpect(jsonPath("$.value.upi.maximum").doesNotExist());
        } finally {
            jdbc.sql("""
                    UPDATE bank_configuration SET transfer_minimum = NULL, transfer_maximum = NULL,
                        transfer_daily_maximum = NULL, transfer_otp_threshold = NULL, upi_maximum = NULL
                    """).update();
        }
    }

    @Test
    void gatesReadsAndRejectsUnknownProtectedAndMalformedInput() throws Exception {
        var admin = actor(UserRole.ADMIN);
        http.perform(get(HISTORY)).andExpect(status().isUnauthorized());
        read(actor(UserRole.MANAGER), get(HISTORY)).andExpect(status().isForbidden());
        read(actor(UserRole.CUSTOMER), get(ROOT + "/categories")).andExpect(status().isForbidden());
        read(admin, get(HISTORY).header(HttpHeaders.ORIGIN, "https://other.example.test")).andExpect(status().isForbidden());
        read(admin, get(HISTORY).header("Sec-Fetch-Site", "cross-site")).andExpect(status().isForbidden());
        read(admin, delete(SETTINGS + "debitCardPolicy")).andExpect(status().isForbidden());
        read(admin, get(SETTINGS + "employeeOtpPolicy")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CONFIGURATION_NOT_FOUND"));
        read(admin, get(ROOT + "/categories/provider/settings")).andExpect(status().isNotFound());
        read(admin, get(HISTORY).param("settingKey", "otpPepper")).andExpect(status().isNotFound());
        read(admin, patch(SETTINGS + "customerOtpPolicy").contentType(MediaType.APPLICATION_JSON)
                .content("{}")).andExpect(status().isNotFound());
        read(admin, get(HISTORY).param("version", "1", "2")).andExpect(status().isBadRequest());
        read(admin, get(HISTORY).param("version", "9223372036854775808")).andExpect(status().isBadRequest());
        read(admin, get(HISTORY).param("beforeVersion", "0")).andExpect(status().isBadRequest());
        read(admin, get(HISTORY).param("actorId", "1-2-3-4-5")).andExpect(status().isBadRequest());
        read(admin, get(HISTORY).param("from", "2026-07-01")).andExpect(status().isBadRequest());
        read(admin, get(HISTORY).param("category", "")).andExpect(status().isBadRequest());
        read(admin, get(HISTORY).param("page", "1")).andExpect(status().isBadRequest());
        read(admin, get(SETTINGS + "debitCardPolicy").param("unknown", "1")).andExpect(status().isBadRequest());
        jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE user_account_id = :id").param("id", admin.id()).update();
        read(admin, get(HISTORY)).andExpect(status().isUnauthorized());
    }

    @Test
    void combinesHistoryFiltersAcrossPagesAndDecodesLegacyPolicyAndNulls() throws Exception {
        var admin = actor(UserRole.ADMIN);
        var other = actor(UserRole.ADMIN);
        jdbc.sql("""
                INSERT INTO configuration_history (version, setting_key, actor_id, previous_value, value, reason, changed_at)
                SELECT 1000 + i, CASE WHEN i % 2 = 0 THEN 'initialTrustScore' ELSE 'trustScorePolicy' END,
                    CASE WHEN i % 19 = 0 THEN :other ELSE :actor END, NULL,
                    CASE WHEN i % 2 = 0 THEN to_jsonb(51) ELSE
                        '{"statementPaidInFull":1,"statementMinimumMet":0,"statementMinimumMissed":-5,
                          "installmentPaidOnTime":1,"installmentMissed":-5,"loanPaidOffCleanly":2}'::jsonb END,
                    'Synthetic revision', '2026-07-01T00:00:00Z'::timestamptz + i * interval '1 second'
                FROM generate_series(1, 130) i
                """).param("actor", admin.id()).param("other", other.id()).update();
        jdbc.sql("""
                INSERT INTO configuration_history (version, setting_key, actor_id, value, reason, changed_at)
                VALUES (1140, 'employeeOtpPolicy', :actor, '{}'::jsonb, 'Excluded synthetic key', '2026-07-01T00:01:00Z'),
                       (1150, 'debitCardPolicy', :actor,
                        '{"savingsEligible":true,"currentEligible":false,"expiryDays":365,
                          "domesticTransaction":{"minimum":0,"defaultAmount":1,"maximum":2},
                          "domesticMonthly":{"minimum":0,"defaultAmount":2,"maximum":3},
                          "internationalTransaction":{"minimum":0,"defaultAmount":1,"maximum":2},
                          "internationalMonthly":{"minimum":0,"defaultAmount":2,"maximum":3},
                          "activationVerification":"SESSION","pinLength":4,"maxPinAttempts":3,"pinBlockSeconds":30}',
                        'Legacy synthetic policy', '2026-07-01T00:01:00Z')
                """).param("actor", admin.id()).update();

        var first = ok(admin, filteredHistory(admin));
        assertThat(first.size()).isEqualTo(100);
        var second = ok(admin, filteredHistory(admin).param("beforeVersion", Long.toString(first.get(99).get("version").asLong())));
        var expected = LongStream.iterate(1129, version -> version >= 1002, version -> version - 1)
                .filter(version -> (version - 1000) % 19 != 0).boxed().toList();
        assertThat(java.util.stream.Stream.concat(first.valueStream(), second.valueStream())
                .map(row -> row.get("version").asLong()).toList()).containsExactlyElementsOf(expected);
        read(admin, filteredHistory(admin).param("settingKey", "initialTrustScore").param("version", "1128"))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].value").value(51))
                .andExpect(jsonPath("$[0].previousValue").doesNotExist())
                .andExpect(jsonPath("$[0].actorId").value(admin.id().toString()));
        assertThat(ok(admin, filteredHistory(admin).param("settingKey", "debitCardPolicy"))).isEmpty();
        read(admin, get(HISTORY).param("version", "1150")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].value.requireManagerApprovalForLimitIncrease").value(true))
                .andExpect(jsonPath("$[0].value.requirePurchaseOtp").value(true))
                .andExpect(jsonPath("$[0].value.internationalPurchaseFeeRate").value(0));
        assertThat(ok(admin, get(HISTORY).param("version", "1140"))).isEmpty();
    }

    private static MockHttpServletRequestBuilder filteredHistory(Actor actor) {
        return get(HISTORY).param("category", "trust-score").param("actorId", actor.id().toString())
                .param("from", "2026-07-01T00:00:02Z").param("to", "2026-07-01T00:02:10Z");
    }

    private JsonNode ok(Actor actor, MockHttpServletRequestBuilder request) throws Exception {
        var response = read(actor, request).andExpect(status().isOk()).andReturn().getResponse();
        return json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(response.getContentAsByteArray());
    }

    private ResultActions read(Actor actor, MockHttpServletRequestBuilder request) throws Exception {
        return http.perform(request.header(HttpHeaders.AUTHORIZATION, actor.bearer()));
    }

    private Actor actor(UserRole role) {
        UUID id = new TransactionTemplate(transactions).execute(tx -> {
            var now = Instant.now();
            String label = UUID.randomUUID().toString().substring(0, 24);
            var account = UserAccount.create("test-" + label, "fixture-hash", role, now);
            entities.persist(account);
            if (role != UserRole.CUSTOMER) {
                entities.persist(Employee.create(account, label, "Test Employee", label + "@example.test", now));
            }
            return account.getId();
        });
        return new Actor(id, "Bearer " + tokens.issueAccessToken(id, role).tokenValue());
    }

    private static String testKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private record Actor(UUID id, String bearer) {}
}
