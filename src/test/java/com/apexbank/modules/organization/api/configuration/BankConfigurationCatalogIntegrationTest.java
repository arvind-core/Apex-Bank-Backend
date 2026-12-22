package com.apexbank.modules.organization.api.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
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
    @Autowired private DataSource dataSource;
    @Autowired private PostgreSQLContainer postgres;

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
        jdbc.sql("""
                UPDATE bank_configuration SET otp_length = 6, otp_validity_seconds = 300, otp_max_attempts = 5,
                    otp_consumption_seconds = 120, otp_resend_cooldown_seconds = 30, initial_trust_score = NULL,
                    initial_savings_account_funding = NULL, initial_current_account_funding = NULL,
                    initial_branch_funding = NULL, manager_deactivation_grace_days = NULL,
                    account_closure_request_validity_hours = NULL, account_closure_cooling_days = 90,
                    money_request_validity_hours = NULL, scheduled_payment_min_lead_seconds = NULL,
                    scheduled_payment_max_lead_seconds = NULL, scheduled_payment_max_amount = NULL,
                    scheduled_payment_max_count = NULL, max_beneficiaries = NULL, max_custom_upis_per_account = 3,
                    transfer_minimum = NULL, transfer_maximum = NULL, transfer_daily_maximum = NULL,
                    transfer_daily_count = NULL, transfer_otp_threshold = NULL, upi_maximum = NULL,
                    account_ifsc_maximum = NULL, own_account_maximum = NULL,
                    account_ifsc_fee = 0, upi_fee = 0, own_account_fee = 0,
                    notification_retention_days = 10, notification_cleanup_interval_hours = 24,
                    statement_generation_hour_ist = 0, statement_request_retention_days = 7,
                    authentication_cleanup_hour_ist = 4, authentication_cleanup_interval_days = 1,
                    request_cleanup_hour_ist = 5, request_cleanup_interval_days = 1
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
                Map.entry("authentication", List.of("customerOtpPolicy", "authenticationCleanupHourIst",
                        "authenticationCleanupIntervalDays")),
                Map.entry("request-cleanup", List.of("requestCleanupHourIst", "requestCleanupIntervalDays")),
                Map.entry("accounts", List.of("openingFundingPolicy", "accountClosurePolicy")),
                Map.entry("branch-operations", List.of("managerDeactivationGraceDays")),
                Map.entry("money-requests", List.of("moneyRequestValidityHours")),
                Map.entry("scheduled-payments", List.of("scheduledPaymentPolicy")),
                Map.entry("beneficiaries", List.of("maxBeneficiaries")),
                Map.entry("upi", List.of("maxCustomUpisPerAccount")),
                Map.entry("statements", List.of("statementGenerationHourIst", "statementRequestRetentionDays")),
                Map.entry("notifications", List.of("notificationRetentionDays", "notificationCleanupIntervalHours")),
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
                assertThat(setting.get("configurable").asBoolean()).isTrue();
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
        read(admin, get(SETTINGS + "notificationRetentionDays"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.value").value(10))
                .andExpect(jsonPath("$.fields[0].minimum").value(1)).andExpect(jsonPath("$.fields[0].maximum").value(365));
        read(admin, get(SETTINGS + "notificationCleanupIntervalHours"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.value").value(24))
                .andExpect(jsonPath("$.fields[0].minimum").value(1)).andExpect(jsonPath("$.fields[0].maximum").value(168));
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
                .content("{}")).andExpect(status().isUnprocessableContent());
        read(admin, patch(SETTINGS + "employeeOtpPolicy").contentType(MediaType.APPLICATION_JSON)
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
        assertThat(first.isArray()).isTrue();
        assertThat(first.size()).isEqualTo(100);
        jdbc.sql("""
                INSERT INTO configuration_history (version, setting_key, actor_id, value, reason, changed_at)
                VALUES (1131, 'initialTrustScore', :actor, to_jsonb(52), 'Synthetic concurrent revision',
                        '2026-07-01T00:00:50Z')
                """).param("actor", admin.id()).update();
        assertThat(ok(admin, filteredHistory(admin)).get(0).get("version").asLong()).isEqualTo(1131);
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
        String fixtureStart = "2026-07-01T00:00:01Z";
        String fixtureEnd = "2026-07-01T00:02:10Z";
        var exact = get(HISTORY).param("category", "trust-score").param("from", fixtureStart).param("to", fixtureEnd)
                .param("beforeVersion", "1101");
        var full = ok(admin, exact);
        assertThat(full.size()).isEqualTo(100);
        assertThat(full.get(99).get("version").asLong()).isEqualTo(1001);
        assertThat(ok(admin, get(HISTORY).param("category", "trust-score").param("from", fixtureStart)
                .param("to", fixtureEnd).param("beforeVersion", "1001"))).isEmpty();
        for (var invalid : java.util.List.of(get(HISTORY).param("beforeVersion", "0"),
                get(HISTORY).param("beforeVersion", "1001", "1002"), get(HISTORY).param("page", "1"))) {
            read(admin, invalid).andExpect(status().isBadRequest());
        }
    }

    private static final String TRANSFER = """
            {"minimum":5,"maximum":100,"dailyMaximum":250,"dailyCount":null,"otpThreshold":0,
             "accountIfsc":{"maximum":null,"fee":1.25},"ownAccount":{"maximum":80,"fee":0},
             "upi":{"maximum":50,"fee":0.25}}
            """;

    static Stream<Arguments> updates() {
        return Stream.of(
                Arguments.of("customerOtpPolicy",
                        """
                        {"length":8,"validitySeconds":180,"maxAttempts":3,"consumptionSeconds":60,"resendCooldownSeconds":20}
                        """,
                        """
                        {"length":8,"validitySeconds":180,"maxAttempts":3,"consumptionSeconds":60,"resendCooldownSeconds":180}
                        """),
                Arguments.of("initialTrustScore", "55", "101"),
                Arguments.of("openingFundingPolicy", """
                        {"savings":12.34,"current":34.56}
                        """, """
                        {"savings":12.34,"current":null}
                        """),
                Arguments.of("initialBranchFunding", "99999999999999999.99", "100000000000000000.00"),
                Arguments.of("managerDeactivationGraceDays", "42", "91"),
                Arguments.of("accountClosurePolicy", """
                        {"requestValidityHours":12,"coolingDays":30}
                        """, """
                        {"requestValidityHours":12,"coolingDays":0}
                        """),
                Arguments.of("moneyRequestValidityHours", "4", "0"),
                Arguments.of("scheduledPaymentPolicy", """
                        {"minimumLeadSeconds":5,"maximumLeadSeconds":60,"maximumAmount":10.25,"maximumCount":4}
                        """, """
                        {"minimumLeadSeconds":61,"maximumLeadSeconds":60,"maximumAmount":10.25,"maximumCount":4}
                        """),
                Arguments.of("maxBeneficiaries", "2", "0"),
                Arguments.of("maxCustomUpisPerAccount", "4", "0"),
                Arguments.of("transferPolicy", TRANSFER, TRANSFER.replace("\"maximum\":50", "\"maximum\":4")));
    }

    @ParameterizedTest
    @MethodSource("updates")
    void appliesOneCompletePolicyAndKeepsExactReplayAndHistory(String setting, String value, String invalid) throws Exception {
        var admin = actor(UserRole.ADMIN);
        long version = version();
        var prior = ok(admin, get(SETTINGS + setting)).path("value");
        var key = UUID.randomUUID().toString();
        read(admin, change(setting, invalid, version, key)).andExpect(status().isUnprocessableContent());
        assertThat(version()).isEqualTo(version);

        var updated = ok(admin, change(setting, value, version, key)
                .header(HttpHeaders.ORIGIN, "http://localhost"));
        assertThat(updated.path("version").asLong()).isEqualTo(version + 1);
        var current = ok(admin, get(SETTINGS + setting));
        assertThat(current.path("value")).isEqualTo(updated.path("value"));
        assertThat(current.path("state").asString()).isEqualTo("CONFIGURED");
        var history = ok(admin, get(HISTORY).param("version", Long.toString(version + 1))).get(0);
        assertThat(history.path("previousValue")).isEqualTo(prior);
        assertThat(history.path("value")).isEqualTo(updated.path("value"));
        assertThat(history.path("actorId").asString()).isEqualTo(admin.id().toString());
        assertThat(history.path("reason").asString()).isEqualTo("Set synthetic policy");
        assertThat(auditCount(version + 1)).isOne();
        assertThat(ok(admin, change(setting, value, version, key))).isEqualTo(updated);

        read(admin, change(setting, value, version + 1, key)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        read(admin, change(setting, value, version + 1, UUID.randomUUID().toString()))
                .andExpect(status().isUnprocessableContent());
        assertThat(version()).isEqualTo(version + 1);
    }

    @Test
    void rejectsMalformedUnsafeUnauthorizedAndProtectedWrites() throws Exception {
        var admin = actor(UserRole.ADMIN);
        var key = UUID.randomUUID().toString();
        long version = version();
        var valid = payload("2", version);
        var route = SETTINGS + "maxBeneficiaries";
        for (var malformed : List.of(valid + " {}", valid.replace("\"value\":2", "\"value\":2,\"value\":3"),
                payload(TRANSFER.replace("\"fee\":1.25", "\"fee\":1.25,\"fee\":0"), version))) {
            read(admin, patch(route).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", key).content(malformed))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MALFORMED_REQUEST_BODY"));
        }
        for (var invalid : List.of(valid.replace("\"value\":2", "\"value\":\"2\""), payload("2.0", version),
                payload("2147483648", version), payload("null", version),
                valid.replace("\"expectedVersion\":" + version, "\"expectedVersion\":" + version + ".0"),
                valid.replace("\"expectedVersion\":" + version, "\"expectedVersion\":9223372036854775808"),
                valid.replace("\"expectedVersion\":" + version, "\"expectedVersion\":\"" + version + "\""),
                valid.replace("\"reason\":", "\"units\":\"count\",\"reason\":"),
                valid.replace("Set synthetic policy", "unsafe\\u202E"),
                valid.replace("Set synthetic policy", "unsafe\\ntext"),
                valid.replace("Set synthetic policy", "x".repeat(501)))) {
            read(admin, patch(route).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", key).content(invalid))
                    .andExpect(status().isUnprocessableContent());
        }
        for (var invalid : List.of(TRANSFER.replace("1.25", "1.250"), TRANSFER.replace("1.25", "-1.25"),
                TRANSFER.replace("\"otpThreshold\":0", "\"otpThreshold\":-1"),
                TRANSFER.replace("\"dailyCount\":null", "\"dailyCount\":0"),
                TRANSFER.replace("\"maximum\":null,", ""), TRANSFER.replace("\"fee\":1.25", "\"fee\":1.25,\"units\":\"INR\""))) {
            read(admin, change("transferPolicy", invalid, version, key)).andExpect(status().isUnprocessableContent());
        }
        http.perform(change("maxBeneficiaries", "2", version, key)).andExpect(status().isUnauthorized());
        read(actor(UserRole.MANAGER), change("maxBeneficiaries", "2", version, key)).andExpect(status().isForbidden());
        read(actor(UserRole.CUSTOMER), change("maxBeneficiaries", "2", version, key)).andExpect(status().isForbidden());
        read(admin, change("maxBeneficiaries", "2", version, key).header(HttpHeaders.ORIGIN, "https://other.example.test"))
                .andExpect(status().isForbidden());
        read(admin, change("maxBeneficiaries", "2", version, key).header("Sec-Fetch-Site", "cross-site"))
                .andExpect(status().isForbidden());
        read(admin, change("maxBeneficiaries", "2", version, key).header("Idempotency-Key", key))
                .andExpect(status().isBadRequest());
        read(admin, patch(route).contentType(MediaType.APPLICATION_JSON).content(valid)).andExpect(status().isBadRequest());
        read(admin, change("employeeOtpPolicy", "2", version, key)).andExpect(status().isNotFound());
        read(admin, change("unknown", "2", version, key)).andExpect(status().isNotFound());
        assertThat(version()).isEqualTo(version);

        read(admin, change("maxBeneficiaries", "2", version, key))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, org.hamcrest.Matchers.containsString("no-store")));
        jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE user_account_id = :id").param("id", admin.id()).update();
        read(admin, change("maxBeneficiaries", "2", version, key)).andExpect(status().isUnauthorized());
        assertThat(version()).isEqualTo(version + 1);
    }

    @Test
    void canonicalizesTypedMoneyAndKeepsRetainedKeysBoundToTheSettingAndActor() throws Exception {
        var admin = actor(UserRole.ADMIN);
        long version = version();
        String key = UUID.randomUUID().toString();
        var original = ok(admin, change("openingFundingPolicy", """
                {"savings":10.00,"current":20}
                """, version, key));
        assertThat(ok(admin, change("openingFundingPolicy", """
                {"current":20.0,"savings":10}
                """, version, key))).isEqualTo(original);
        read(admin, change("initialTrustScore", "55", version, key)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        read(actor(UserRole.ADMIN), change("initialTrustScore", "55", version + 1, key)).andExpect(status().isOk());
    }

    @Test
    void repairsInvalidCombinedStoredTransferBoundsAndRetainsThePriorTypedValue() throws Exception {
        var admin = actor(UserRole.ADMIN);
        jdbc.sql("""
                UPDATE bank_configuration SET transfer_minimum = 5, transfer_maximum = 10,
                    transfer_daily_maximum = 50, transfer_otp_threshold = 2, upi_maximum = 1
                """).update();
        long version = version();
        ok(admin, change("transferPolicy", TRANSFER, version, UUID.randomUUID().toString()));
        read(admin, get(HISTORY).param("version", Long.toString(version + 1)))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].previousValue.upi.maximum").value(1))
                .andExpect(jsonPath("$[0].value.upi.maximum").value(50));
    }

    @Test
    void serializesDifferentAdminEditsAndRetainsOneResultForIdenticalConcurrentRetries() throws Exception {
        var first = actor(UserRole.ADMIN);
        var second = actor(UserRole.ADMIN);
        long version = version();
        var distinct = race(
                () -> read(first, change("initialTrustScore", "50", version, UUID.randomUUID().toString())).andReturn(),
                () -> read(second, change("maxBeneficiaries", "4", version, UUID.randomUUID().toString())).andReturn());
        assertThat(distinct.stream().map(result -> result.getResponse().getStatus())).containsExactlyInAnyOrder(200, 409);
        assertThat(version()).isEqualTo(version + 1);
        assertThat(auditCount(version + 1)).isOne();

        String key = UUID.randomUUID().toString();
        var identical = race(
                () -> read(first, change("moneyRequestValidityHours", "6", version + 1, key)).andReturn(),
                () -> read(first, change("moneyRequestValidityHours", "6", version + 1, key)).andReturn());
        assertThat(identical.stream().map(result -> result.getResponse().getStatus())).containsExactly(200, 200);
        assertThat(identical.get(0).getResponse().getContentAsString()).isEqualTo(identical.get(1).getResponse().getContentAsString());
        assertThat(version()).isEqualTo(version + 2);
        assertThat(auditCount(version + 2)).isOne();
    }

    @ParameterizedTest
    @ValueSource(strings = {"configuration_history", "audit_log"})
    void rollsBackConfigurationHistoryAuditAndRetentionAfterRejectedInsert(String table) throws Exception {
        var admin = actor(UserRole.ADMIN);
        String key = UUID.randomUUID().toString();
        long version = version();
        String actorColumn = table.equals("audit_log") ? "user_account_id" : "actor_id";
        jdbc.sql("ALTER TABLE " + table + " ADD CONSTRAINT test_reject_revision CHECK ("
                + actorColumn + " <> '" + admin.id() + "'::uuid) NOT VALID").update();
        try {
            read(admin, change("initialTrustScore", "52", version, key))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.message", org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("test_reject_revision"))));
            assertThat(version()).isEqualTo(version);
            assertThat(auditCount(version + 1)).isZero();
            assertThat(ok(admin, get(HISTORY).param("version", Long.toString(version + 1)))).isEmpty();
            read(admin, get(SETTINGS + "initialTrustScore")).andExpect(jsonPath("$.state").value("UNCONFIGURED"));
        } finally {
            jdbc.sql("ALTER TABLE " + table + " DROP CONSTRAINT test_reject_revision").update();
        }
        // A different payload may use the same key because no request was retained by the failed transaction.
        read(admin, change("initialTrustScore", "53", version, key)).andExpect(status().isOk());
    }

    @Test
    void notificationPoliciesUseWholeUnitsSharedVersionHistoryAndAudit() throws Exception {
        var admin = actor(UserRole.ADMIN);
        long before = version();
        String retention = "notificationRetentionDays";
        String interval = "notificationCleanupIntervalHours";
        read(admin, change(retention, "2.5", before, UUID.randomUUID().toString()))
                .andExpect(status().isUnprocessableContent());
        read(admin, change(interval, "169", before, UUID.randomUUID().toString()))
                .andExpect(status().isUnprocessableContent());
        String key = UUID.randomUUID().toString();
        var updated = ok(admin, change(retention, "30", before, key));
        assertThat(updated.get("value").asInt()).isEqualTo(30);
        assertThat(ok(admin, change(retention, "30", before, key))).isEqualTo(updated);
        read(admin, change(interval, "48", before, UUID.randomUUID().toString())).andExpect(status().isConflict());
        read(admin, change(interval, "48", before + 1, UUID.randomUUID().toString())).andExpect(status().isOk());
        assertThat(version()).isEqualTo(before + 2);
        var history = ok(admin, get(HISTORY).param("category", "notifications"));
        assertThat(history.get(0).get("previousValue").asInt()).isEqualTo(24);
        assertThat(history.get(1).get("previousValue").asInt()).isEqualTo(10);
        assertThat(auditCount(before + 1)).isOne();
        assertThat(auditCount(before + 2)).isOne();
    }

    @Test
    void statementPoliciesUseSharedVersionAndPreserveOtherSettings() throws Exception {
        var admin = actor(UserRole.ADMIN);
        long before = version();
        String hour = "statementGenerationHourIst";
        String retention = "statementRequestRetentionDays";
        assertThat(ok(admin, get(SETTINGS + hour)).get("value").asInt()).isZero();
        assertThat(ok(admin, get(SETTINGS + retention)).get("value").asInt()).isEqualTo(7);
        read(admin, change(hour, "-1", before, UUID.randomUUID().toString())).andExpect(status().isUnprocessableContent());
        read(admin, change(hour, "6", before, UUID.randomUUID().toString())).andExpect(status().isUnprocessableContent());
        read(admin, change(retention, "1", before, UUID.randomUUID().toString())).andExpect(status().isUnprocessableContent());
        read(admin, change(retention, "31", before, UUID.randomUUID().toString())).andExpect(status().isUnprocessableContent());
        read(actor(UserRole.CUSTOMER), change(hour, "5", before, UUID.randomUUID().toString())).andExpect(status().isForbidden());
        String key = UUID.randomUUID().toString();
        var updated = ok(admin, change(hour, "5", before, key));
        assertThat(updated.get("value").asInt()).isEqualTo(5);
        read(admin, change(retention, "2", before, UUID.randomUUID().toString())).andExpect(status().isConflict());
        read(admin, change(retention, "2", before + 1, UUID.randomUUID().toString())).andExpect(status().isOk());
        assertThat(ok(admin, change(hour, "5", before, key))).isEqualTo(updated);
        assertThat(ok(admin, get(SETTINGS + "notificationRetentionDays")).get("value").asInt()).isEqualTo(10);
        var history = ok(admin, get(HISTORY).param("category", "statements"));
        assertThat(history.get(0).get("previousValue").asInt()).isEqualTo(7);
        assertThat(history.get(1).get("previousValue").asInt()).isZero();
        assertThat(auditCount(before + 1)).isOne();
        assertThat(auditCount(before + 2)).isOne();
    }

    @Test
    void authenticationCleanupUsesTypedAdminUpdatesAndPreservesOtpPolicy() throws Exception {
        var admin = actor(UserRole.ADMIN);
        long before = version();
        String hour = "authenticationCleanupHourIst";
        String interval = "authenticationCleanupIntervalDays";
        var otp = ok(admin, get(SETTINGS + "customerOtpPolicy")).get("value");
        read(admin, get(SETTINGS + hour)).andExpect(status().isOk())
                .andExpect(jsonPath("$.value").value(4))
                .andExpect(jsonPath("$.fields[0].minimum").value(0)).andExpect(jsonPath("$.fields[0].maximum").value(23));
        read(admin, get(SETTINGS + interval)).andExpect(status().isOk())
                .andExpect(jsonPath("$.value").value(1))
                .andExpect(jsonPath("$.fields[0].minimum").value(1)).andExpect(jsonPath("$.fields[0].maximum").value(30));
        for (String invalid : List.of("-1", "24", "4.0", "\"4\"")) {
            read(admin, change(hour, invalid, before, UUID.randomUUID().toString()))
                    .andExpect(status().isUnprocessableContent());
        }
        for (String invalid : List.of("0", "31", "1.5", "null")) {
            read(admin, change(interval, invalid, before, UUID.randomUUID().toString()))
                    .andExpect(status().isUnprocessableContent());
        }
        read(actor(UserRole.MANAGER), change(hour, "23", before, UUID.randomUUID().toString()))
                .andExpect(status().isForbidden());
        read(actor(UserRole.CUSTOMER), change(interval, "30", before, UUID.randomUUID().toString()))
                .andExpect(status().isForbidden());
        String key = UUID.randomUUID().toString();
        var updated = ok(admin, change(hour, "23", before, key));
        var replay = ok(admin, change(hour, "23", before, key));
        assertThat(replay).isEqualTo(updated);
        read(admin, change("notificationRetentionDays", "28", before, UUID.randomUUID().toString()))
                .andExpect(status().isConflict());
        var updatedInterval = ok(admin, change(interval, "30", before + 1, UUID.randomUUID().toString()));
        assertThat(updatedInterval.get("value").asInt()).isEqualTo(30);
        assertThat(version()).isEqualTo(before + 2);
        assertThat(ok(admin, get(SETTINGS + "customerOtpPolicy")).get("value")).isEqualTo(otp);
        var history = ok(admin, get(HISTORY).param("category", "authentication"));
        assertThat(history.get(0).get("previousValue").asInt()).isEqualTo(1);
        assertThat(history.get(1).get("previousValue").asInt()).isEqualTo(4);
        assertThat(auditCount(before + 1)).isOne();
        assertThat(auditCount(before + 2)).isOne();
    }

    @Test
    void authenticationCleanupPolicyRollsBackWhenHistoryCannotBeWritten() throws Exception {
        var admin = actor(UserRole.ADMIN);
        long before = version();
        String hour = "authenticationCleanupHourIst";
        String key = UUID.randomUUID().toString();
        jdbc.sql("""
                ALTER TABLE configuration_history ADD CONSTRAINT reject_cleanup_policy
                CHECK (setting_key <> 'authenticationCleanupHourIst') NOT VALID
                """).update();
        try {
            read(admin, change(hour, "23", before, key)).andExpect(status().isInternalServerError());
            assertThat(version()).isEqualTo(before);
            assertThat(auditCount(before + 1)).isZero();
            assertThat(ok(admin, get(HISTORY).param("version", Long.toString(before + 1)))).isEmpty();
            assertThat(ok(admin, get(SETTINGS + hour)).get("value").asInt()).isEqualTo(4);
        } finally {
            jdbc.sql("ALTER TABLE configuration_history DROP CONSTRAINT reject_cleanup_policy").update();
        }
        read(admin, change(hour, "0", before, key)).andExpect(status().isOk());
    }

    @Test
    void upgradesPopulatedV91AndPreservesConfigurationAndHistory() {
        String schema = "authentication_cleanup_upgrade";
        var flyway = Flyway.configure().dataSource(dataSource).schemas(schema);
        flyway.target("91").load().migrate();
        var source = new PGSimpleDataSource();
        source.setUrl(postgres.getJdbcUrl());
        source.setUser(postgres.getUsername());
        source.setPassword(postgres.getPassword());
        source.setCurrentSchema(schema);
        var upgrade = JdbcClient.create(source);
        var admin = actor(UserRole.ADMIN);
        upgrade.sql("INSERT INTO user_account SELECT * FROM public.user_account WHERE id = :id")
                .param("id", admin.id()).update();
        upgrade.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, notification_retention_days,
                    statement_generation_hour_ist, configuration_version, created_at, updated_at)
                VALUES (1, 7, 450, 6, 170, 40, 31, 3, 913, now(), now())
                ON CONFLICT (id) DO UPDATE SET otp_length = 7, notification_retention_days = 31,
                    statement_generation_hour_ist = 3, configuration_version = 913
                """).update();
        upgrade.sql("""
                INSERT INTO configuration_history (version, setting_key, actor_id, previous_value, value, reason, changed_at)
                VALUES (913, 'statementGenerationHourIst', :actor, '0', '3', 'Synthetic schedule change', now())
                """).param("actor", admin.id()).update();
        var before = upgrade.sql("SELECT to_jsonb(c)::text FROM bank_configuration c").query(String.class).single();
        String history = "SELECT jsonb_agg(to_jsonb(h) ORDER BY version)::text FROM configuration_history h";
        var historyBefore = upgrade.sql(history).query(String.class).single();
        var latest = flyway.target("92").load();
        assertThat(latest.migrate().migrationsExecuted).isOne();
        latest.validate();
        assertThat(upgrade.sql("""
                SELECT (to_jsonb(c) - 'authentication_cleanup_hour_ist' - 'authentication_cleanup_interval_days')::text
                FROM bank_configuration c
                """).query(String.class).single()).isEqualTo(before);
        assertThat(upgrade.sql(history).query(String.class).single()).isEqualTo(historyBefore);
        assertThat(upgrade.sql("""
                SELECT count(*) FROM authentication_cleanup_schedule
                WHERE id = 1 AND last_completed_slot IS NULL AND active_slot IS NULL AND active_cutoff IS NULL
                """).query(Long.class).single()).isOne();
        assertThat(upgrade.sql("SELECT authentication_cleanup_hour_ist FROM bank_configuration")
                .query(Integer.class).single()).isEqualTo(4);
        assertThat(upgrade.sql("SELECT authentication_cleanup_interval_days FROM bank_configuration")
                .query(Integer.class).single()).isOne();
        for (String invalid : List.of("authentication_cleanup_hour_ist = -1", "authentication_cleanup_hour_ist = 24",
                "authentication_cleanup_interval_days = 0", "authentication_cleanup_interval_days = 31")) {
            assertThatThrownBy(() -> upgrade.sql("UPDATE bank_configuration SET " + invalid).update())
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    @Test
    void requestCleanupPoliciesUseTheSharedAdminGovernance() throws Exception {
        var admin = actor(UserRole.ADMIN);
        var auth = ok(admin, get(SETTINGS + "authenticationCleanupHourIst")).get("value");
        long before = version();
        String hour = "requestCleanupHourIst";
        String interval = "requestCleanupIntervalDays";
        read(admin, get(SETTINGS + hour)).andExpect(status().isOk()).andExpect(jsonPath("$.value").value(5))
                .andExpect(jsonPath("$.fields[0].minimum").value(0)).andExpect(jsonPath("$.fields[0].maximum").value(23));
        read(admin, get(SETTINGS + interval)).andExpect(status().isOk()).andExpect(jsonPath("$.value").value(1))
                .andExpect(jsonPath("$.fields[0].minimum").value(1)).andExpect(jsonPath("$.fields[0].maximum").value(30));
        for (String invalid : List.of("-1", "24", "5.0", "\"5\"")) {
            read(admin, change(hour, invalid, before, UUID.randomUUID().toString()))
                    .andExpect(status().isUnprocessableContent());
        }
        for (String invalid : List.of("0", "31", "1.5", "null")) {
            read(admin, change(interval, invalid, before, UUID.randomUUID().toString()))
                    .andExpect(status().isUnprocessableContent());
        }
        for (var role : List.of(UserRole.MANAGER, UserRole.CUSTOMER)) {
            var actor = actor(role);
            read(actor, get(SETTINGS + hour)).andExpect(status().isForbidden());
            read(actor, change(interval, "30", before, UUID.randomUUID().toString())).andExpect(status().isForbidden());
        }

        String key = UUID.randomUUID().toString();
        var updated = ok(admin, change(hour, "0", before, key));
        assertThat(ok(admin, change(hour, "0", before, key))).isEqualTo(updated);
        read(admin, change(hour, "23", before, key)).andExpect(status().isConflict());
        read(admin, change("authenticationCleanupHourIst", "23", before, UUID.randomUUID().toString()))
                .andExpect(status().isConflict());
        assertThat(ok(admin, change(interval, "30", before + 1, UUID.randomUUID().toString())).get("value").asInt())
                .isEqualTo(30);
        assertThat(version()).isEqualTo(before + 2);
        assertThat(ok(admin, get(SETTINGS + "authenticationCleanupHourIst")).get("value")).isEqualTo(auth);
        var history = ok(admin, get(HISTORY).param("category", "request-cleanup"));
        assertThat(history.get(0).get("previousValue").asInt()).isEqualTo(1);
        assertThat(history.get(1).get("previousValue").asInt()).isEqualTo(5);
        assertThat(history.get(1).get("reason").asString()).isEqualTo("Set synthetic policy");
        assertThat(auditCount(before + 1)).isOne();
        assertThat(auditCount(before + 2)).isOne();
    }

    @Test
    void requestCleanupPolicyRollsBackWithItsHistoryAndReceipt() throws Exception {
        var admin = actor(UserRole.ADMIN);
        long before = version();
        String key = UUID.randomUUID().toString();
        jdbc.sql("""
                ALTER TABLE configuration_history ADD CONSTRAINT reject_request_cleanup_policy
                CHECK (setting_key <> 'requestCleanupHourIst') NOT VALID
                """).update();
        try {
            read(admin, change("requestCleanupHourIst", "23", before, key)).andExpect(status().isInternalServerError());
            assertThat(version()).isEqualTo(before);
            assertThat(auditCount(before + 1)).isZero();
            assertThat(ok(admin, get(HISTORY).param("version", Long.toString(before + 1)))).isEmpty();
            assertThat(ok(admin, get(SETTINGS + "requestCleanupHourIst")).get("value").asInt()).isEqualTo(5);
        } finally {
            jdbc.sql("ALTER TABLE configuration_history DROP CONSTRAINT reject_request_cleanup_policy").update();
        }
        assertThat(ok(admin, change("requestCleanupHourIst", "23", before, key)).get("value").asInt()).isEqualTo(23);
    }

    @Test
    void upgradesPopulatedV92WithoutChangingExistingPolicyHistoryOrAuthenticationProgress() {
        String schema = "request_cleanup_upgrade";
        var flyway = Flyway.configure().dataSource(dataSource).schemas(schema);
        flyway.target("92").load().migrate();
        var source = new PGSimpleDataSource();
        source.setUrl(postgres.getJdbcUrl());
        source.setUser(postgres.getUsername());
        source.setPassword(postgres.getPassword());
        source.setCurrentSchema(schema);
        var upgrade = JdbcClient.create(source);
        var admin = actor(UserRole.ADMIN);
        upgrade.sql("INSERT INTO user_account SELECT * FROM public.user_account WHERE id = :id")
                .param("id", admin.id()).update();
        upgrade.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, configuration_version, created_at, updated_at)
                VALUES (1, 7, 450, 6, 170, 40, 934, now(), now())
                ON CONFLICT (id) DO UPDATE SET otp_length = 7, configuration_version = 934
                """).update();
        upgrade.sql("UPDATE bank_configuration SET authentication_cleanup_hour_ist = 8, authentication_cleanup_interval_days = 15")
                .update();
        upgrade.sql("""
                INSERT INTO configuration_history (version, setting_key, actor_id, previous_value, value, reason, changed_at)
                VALUES (934, 'authenticationCleanupHourIst', :actor, '4', '8', 'Synthetic schedule change', now())
                """).param("actor", admin.id()).update();
        upgrade.sql("""
                UPDATE authentication_cleanup_schedule SET last_completed_slot = DATE '2026-11-01',
                    active_slot = DATE '2026-11-16', active_cutoff = TIMESTAMPTZ '2026-11-16 02:30:00.123456+00'
                """).update();

        String history = "SELECT to_jsonb(h)::text FROM configuration_history h ORDER BY version";
        var historyBefore = upgrade.sql(history).query(String.class).list();
        String auth = "SELECT to_jsonb(a)::text FROM authentication_cleanup_schedule a";
        var authBefore = upgrade.sql(auth).query(String.class).single();
        var policyBefore = upgrade.sql("SELECT to_jsonb(c)::text FROM bank_configuration c").query(String.class).single();
        var latest = flyway.target("93").load();
        assertThat(latest.migrate().migrationsExecuted).isOne();
        latest.validate();
        assertThat(upgrade.sql(history).query(String.class).list()).isEqualTo(historyBefore);
        assertThat(upgrade.sql(auth).query(String.class).single()).isEqualTo(authBefore);
        assertThat(upgrade.sql("""
                SELECT (to_jsonb(c) - 'request_cleanup_hour_ist' - 'request_cleanup_interval_days')::text
                FROM bank_configuration c
                """).query(String.class).single()).isEqualTo(policyBefore);
        assertThat(upgrade.sql("SELECT request_cleanup_hour_ist FROM bank_configuration").query(Integer.class).single()).isEqualTo(5);
        assertThat(upgrade.sql("SELECT request_cleanup_interval_days FROM bank_configuration").query(Integer.class).single()).isOne();
        for (String invalid : List.of("request_cleanup_hour_ist = -1", "request_cleanup_hour_ist = 24",
                "request_cleanup_interval_days = 0", "request_cleanup_interval_days = 31")) {
            assertThatThrownBy(() -> upgrade.sql("UPDATE bank_configuration SET " + invalid).update())
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
        for (String invalid : List.of("id = 2", "active_slot = CURRENT_DATE", "active_database_cutoff = now()",
                "active_application_cutoff = now()", "active_slot = CURRENT_DATE, active_database_cutoff = now()",
                "last_completed_slot = CURRENT_DATE, active_slot = CURRENT_DATE, active_database_cutoff = now(), active_application_cutoff = now()")) {
            assertThatThrownBy(() -> upgrade.sql("UPDATE request_cleanup_schedule SET " + invalid).update())
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
        upgrade.sql("UPDATE request_cleanup_schedule SET last_completed_slot = CURRENT_DATE").update();
        assertThatThrownBy(() -> upgrade.sql("UPDATE request_cleanup_schedule SET last_completed_slot = CURRENT_DATE - 1").update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> upgrade.sql("UPDATE request_cleanup_schedule SET last_completed_slot = NULL").update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private long version() {
        return jdbc.sql("SELECT configuration_version FROM bank_configuration").query(Long.class).single();
    }

    private long auditCount(long version) {
        return jdbc.sql("""
                SELECT count(*) FROM audit_log WHERE action = 'BANK_CONFIGURATION_UPDATED'
                    AND entity_id = :version AND old_state IS NULL AND new_state IS NULL AND reason IS NULL
                """).param("version", Long.toString(version)).query(Long.class).single();
    }

    private static String payload(String value, long version) {
        return "{\"value\":" + value + ",\"expectedVersion\":" + version + ",\"reason\":\"Set synthetic policy\"}";
    }

    private static MockHttpServletRequestBuilder change(String setting, String value, long version, String key) {
        return patch(SETTINGS + setting).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", key).content(payload(value, version));
    }

    private static List<MvcResult> race(Callable<MvcResult> first, Callable<MvcResult> second) throws Exception {
        var ready = new CountDownLatch(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = Stream.of(first, second).map(task -> executor.submit(() -> {
                ready.countDown();
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                return task.call();
            })).toList();
            return List.of(tasks.get(0).get(20, TimeUnit.SECONDS), tasks.get(1).get(20, TimeUnit.SECONDS));
        }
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
