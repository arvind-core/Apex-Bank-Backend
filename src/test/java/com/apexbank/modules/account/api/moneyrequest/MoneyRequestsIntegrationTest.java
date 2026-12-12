package com.apexbank.modules.account.api.moneyrequest;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.mapping.ChangeDefaultPhoneUpi;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.organization.application.branch.CreateBranch;
import com.apexbank.modules.upi.application.initialization.DefaultUpiReservationService;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.account.http-enabled=true", "apexbank.account.opening-retention=PT1H",
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none",
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.organization.branch-creation-retention=PT1H", "apexbank.upi.bank-suffix=money-requests.test"
})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MoneyRequestsIntegrationTest {
    private static final String PATH = "/api/v1/money-requests";
    @Autowired private MockMvc mvc;
    @Autowired private JdbcClient jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private JsonMapper json;
    @Autowired private EntityManager entities;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private CustomerIdentityService customers;
    @Autowired private DefaultUpiReservationService reservations;
    @Autowired private CreateBranch createBranch;
    @Autowired private InjectCentralFunds inject;
    @Autowired private TokenOperations tokens;
    @Autowired private ChangeDefaultPhoneUpi phoneUpi;

    private UUID branch;
    private Fixture admin;
    private Fixture manager;
    private int phoneSuffix;

    @DynamicPropertySource
    static void jwtKeys(DynamicPropertyRegistry registry) {
        registry.add("apexbank.auth.jwt.access-signing-key", () -> JwtKeys.ACCESS);
        registry.add("apexbank.auth.jwt.refresh-signing-key", () -> JwtKeys.REFRESH);
    }

    @BeforeAll
    void prepareBranch() {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, initial_branch_funding,
                    initial_savings_account_funding, initial_current_account_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 5, 20, 20, now(), now())
                """).update();
        admin = actor(UserRole.ADMIN);
        manager = actor(UserRole.MANAGER);
        inject.inject(admin, key(), new BigDecimal("10000"), "Money request fixtures");
        branch = createBranch.create(admin, key(), "MONEY-REQ", "Money Request Branch", "Fixture Address",
                manager.employeeId()).branchId();
    }

    @BeforeEach
    void configureValidity() {
        jdbc.sql("UPDATE bank_configuration SET money_request_validity_hours = 24").update();
    }

    @Test
    void createsFromExplicitCustomUpiAndSupportsBothPayerAddressesWithoutFinancialEffects() throws Exception {
        var requester = openedCustomer();
        UUID receivingAccount = open(requester.actor(), "CURRENT");
        UUID receivingUpi = customUpi(requester.actor(), receivingAccount);
        var payer = openedCustomer();
        var counts = financialCounts();
        var balances = balances(requester.account(), receivingAccount, payer.account());

        var verification = json.createObjectNode().put("transferMethod", "UPI").put("upiAddress", payer.address());
        request(requester.actor(), post("/api/v1/transfers/verify-recipient").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(verification))).andExpect(status().isOk());
        var outgoing = body(create(requester.actor(), upiPayload(receivingUpi, payer.address()), key())
                .andExpect(status().isCreated()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store")));
        var receivingNumber = jdbc.sql("SELECT account_number FROM account WHERE id = :id")
                .param("id", receivingAccount).query(String.class).single();
        assertThat(outgoing.path("status").asString()).isEqualTo("PENDING");
        assertThat(outgoing.path("direction").asString()).isEqualTo("OUTGOING");
        assertThat(outgoing.path("active").asBoolean()).isTrue();
        assertThat(outgoing.path("remark").asString()).isEqualTo("Dinner share");
        assertThat(outgoing.path("amount").decimalValue()).isEqualByComparingTo("5.25");
        assertThat(outgoing.path("receiver").path("accountNumber").asString()).isEqualTo(receivingNumber);
        assertThat(outgoing.path("payer").path("customerId").asString()).isEqualTo(payer.actor().customerId().toString());
        assertThat(outgoing.path("payer").path("displayName").asString()).isNotBlank();
        UUID id = id(outgoing);
        assertThat(jdbc.sql("SELECT requester_upi_id FROM money_request WHERE id = :id")
                .param("id", id).query(UUID.class).single()).isEqualTo(receivingUpi);
        assertThat(jdbc.sql("SELECT requester_account_id FROM money_request WHERE id = :id")
                .param("id", id).query(UUID.class).single()).isEqualTo(receivingAccount);

        var phone = json.createObjectNode().put("requesterUpiId", receivingUpi.toString())
                .put("payerPhoneNumber", payer.actor().phone()).put("amount", new BigDecimal("1.10"));
        create(requester.actor(), phone, key()).andExpect(status().isCreated())
                .andExpect(jsonPath("$.payer.upiAddress").value(payer.address()));
        assertThat(financialCounts()).isEqualTo(counts);
        assertThat(balances(requester.account(), receivingAccount, payer.account())).isEqualTo(balances);
    }

    @Test
    void listsBothDirectionsByDefaultWithStablePagingAndScopesDetailReads() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        var stranger = openedCustomer();
        UUID first = id(body(create(requester.actor(), upiPayload(requester.upi(), payer.address()), key())
                .andExpect(status().isCreated())));
        UUID second = id(body(create(payer.actor(), upiPayload(payer.upi(), requester.address()), key())
                .andExpect(status().isCreated())));

        request(requester.actor(), get(PATH).param("status", "PENDING").param("pageSize", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.items[0].moneyRequestId").value(second.toString()))
                .andExpect(jsonPath("$.items[0].receiver.accountNumber").doesNotExist());
        request(requester.actor(), get(PATH).param("page", "1").param("pageSize", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].moneyRequestId").value(first.toString()));
        request(requester.actor(), get(PATH).param("direction", "OUTGOING"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].moneyRequestId").value(first.toString()));
        request(payer.actor(), get(PATH).param("direction", "INCOMING"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].moneyRequestId").value(first.toString()));
        request(payer.actor(), get(PATH + "/" + first)).andExpect(status().isOk())
                .andExpect(jsonPath("$.direction").value("INCOMING"))
                .andExpect(jsonPath("$.receiver.accountNumber").doesNotExist());
        request(requester.actor(), get(PATH + "/" + first)).andExpect(status().isOk())
                .andExpect(jsonPath("$.receiver.accountNumber").isString());
        request(stranger.actor(), get(PATH)).andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        for (UUID unknown : List.of(first, UUID.randomUUID())) {
            request(stranger.actor(), get(PATH + "/" + unknown)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("MONEY_REQUEST_NOT_FOUND"));
        }
    }

    @Test
    void retainsExactCreationResultThroughPolicyChangesExpiryAndDeletion() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        String key = key();
        var input = upiPayload(requester.upi(), payer.address());
        var original = body(create(requester.actor(), input, key).andExpect(status().isCreated()));
        Instant created = Instant.parse(original.path("createdAt").asString());
        assertThat(Instant.parse(original.path("validTill").asString())).isEqualTo(created.plus(24, ChronoUnit.HOURS));

        jdbc.sql("UPDATE bank_configuration SET money_request_validity_hours = NULL").update();
        create(requester.actor(), input, key()).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("MONEY_REQUEST_POLICY_UNAVAILABLE"));
        var equivalent = upiPayload(requester.upi(), payer.address().toUpperCase(Locale.ROOT))
                .put("amount", new BigDecimal("5.250")).put("remark", "Dinner share");
        assertThat(body(create(requester.actor(), equivalent, key).andExpect(status().isCreated()))).isEqualTo(original);
        create(requester.actor(), input.deepCopy().put("amount", 6), key).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        UUID id = id(original);
        jdbc.sql("UPDATE money_request SET created_at = now() - interval '2 days', valid_till = now() WHERE id = :id")
                .param("id", id).update();
        request(requester.actor(), get(PATH)).andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        request(payer.actor(), get(PATH + "/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false)).andExpect(jsonPath("$.status").value("PENDING"));
        jdbc.sql("DELETE FROM money_request WHERE id = :id").param("id", id).update();
        assertThat(body(create(requester.actor(), input, key).andExpect(status().isCreated()))).isEqualTo(original);
        request(requester.actor(), get(PATH + "/" + id)).andExpect(status().isNotFound());

        jdbc.sql("UPDATE bank_configuration SET money_request_validity_hours = 72").update();
        var newer = body(create(requester.actor(), input, key()).andExpect(status().isCreated()));
        Instant newerCreated = Instant.parse(newer.path("createdAt").asString());
        assertThat(Instant.parse(newer.path("validTill").asString())).isEqualTo(newerCreated.plus(72, ChronoUnit.HOURS));
    }

    @Test
    void validatesOwnershipPayerAvailabilityAndSelfRequestsAcrossDifferentAccounts() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        var reserved = actor(UserRole.CUSTOMER);
        create(requester.actor(), upiPayload(payer.upi(), payer.address()), key()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("UPI_NOT_FOUND"));
        UUID other = open(requester.actor(), "CURRENT");
        UUID custom = customUpi(requester.actor(), other);
        create(requester.actor(), upiPayload(custom, requester.address()), key()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MONEY_REQUEST_SELF_REQUEST"));
        create(requester.actor(), upiPayload(requester.upi(), reserved.phone() + "@money-requests.test"), key())
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("MONEY_REQUEST_PAYER_NOT_FOUND"));
        create(requester.actor(), upiPayload(requester.upi(), "not-a-upi"), key()).andExpect(status().isBadRequest());

        suspend(payer.account());
        create(requester.actor(), upiPayload(requester.upi(), payer.address()), key()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("MONEY_REQUEST_PAYER_NOT_FOUND"));
        var available = openedCustomer();
        suspend(requester.account());
        create(requester.actor(), upiPayload(requester.upi(), available.address()), key()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUESTER_ACCOUNT_UNAVAILABLE"));
        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :id").param("id", available.actor().userId()).update();
        create(requester.actor(), upiPayload(custom, available.address()), key()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("MONEY_REQUEST_PAYER_NOT_FOUND"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1.00", "0.001", "100000000000000000.00", "\"5.25\"", "null"})
    void rejectsInvalidAndOutOfRangeAmounts(String amount) throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        var input = upiPayload(requester.upi(), payer.address()).set("amount", json.readTree(amount));
        create(requester.actor(), input, key()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MONEY_REQUEST_INVALID_AMOUNT"));
    }

    @Test
    void enforcesStrictParametersIdempotencyHeaderAndCustomerRole() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        var input = upiPayload(requester.upi(), payer.address());
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(input)))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        for (Fixture employee : List.of(admin, manager)) {
            create(employee, input, key()).andExpect(status().isForbidden());
            request(employee, get(PATH)).andExpect(status().isForbidden());
            request(employee, get(PATH + "/" + key())).andExpect(status().isForbidden());
        }
        create(requester.actor(), input.deepCopy().put("payerPhoneNumber", payer.actor().phone()), key())
                .andExpect(status().isBadRequest());
        create(requester.actor(), input, "with spaces").andExpect(status().isBadRequest());
        request(requester.actor(), post(PATH).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(input)))
                .andExpect(status().isBadRequest());
        request(requester.actor(), get(PATH).param("direction", "INCOMING", "OUTGOING"))
                .andExpect(status().isBadRequest());
        request(requester.actor(), get(PATH).param("status", "EXPIRED")).andExpect(status().isBadRequest());
    }

    @Test
    void concurrentIdenticalCreatesCommitOneRowAndOneAuditEvent() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        var input = upiPayload(requester.upi(), payer.address());
        String key = key();
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> {
                start.await();
                return body(create(requester.actor(), input, key).andExpect(status().isCreated()));
            });
            var second = workers.submit(() -> {
                start.await();
                return body(create(requester.actor(), input, key).andExpect(status().isCreated()));
            });
            start.countDown();
            var result = first.get(15, TimeUnit.SECONDS);
            assertThat(second.get(15, TimeUnit.SECONDS)).isEqualTo(result);
            assertThat(jdbc.sql("SELECT count(*) FROM money_request WHERE requester_customer_id = :id")
                    .param("id", requester.actor().customerId()).query(Long.class).single()).isOne();
            assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_type = 'MONEY_REQUEST' AND entity_id = :id")
                    .param("id", id(result).toString()).query(Long.class).single()).isOne();
        }
    }

    @Test
    void requestsInOppositeDirectionsShareTheSameLockOrder() throws Exception {
        var first = openedCustomer();
        var second = openedCustomer();
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var fromFirst = workers.submit(() -> {
                start.await();
                return id(body(create(first.actor(), upiPayload(first.upi(), second.address()), key())
                        .andExpect(status().isCreated())));
            });
            var fromSecond = workers.submit(() -> {
                start.await();
                return id(body(create(second.actor(), upiPayload(second.upi(), first.address()), key())
                        .andExpect(status().isCreated())));
            });
            start.countDown();
            assertThat(fromFirst.get(15, TimeUnit.SECONDS)).isNotEqualTo(fromSecond.get(15, TimeUnit.SECONDS));
        }
    }

    @Test
    void rejectsAnAddressRemappedWhileTheCreationWaitsForThePayer() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        UUID newDestination = open(payer.actor(), "CURRENT");
        var input = upiPayload(requester.upi(), payer.address());
        String key = key();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var waiting = new TransactionTemplate(transactions).execute(tx -> {
                phoneUpi.map(payer.actor(), newDestination);
                var future = worker.submit(() -> create(requester.actor(), input, key));
                awaitBlockedCreation();
                return future;
            });
            waiting.get(15, TimeUnit.SECONDS).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("MONEY_REQUEST_PAYER_NOT_FOUND"));
        }

        request(requester.actor(), get(PATH)).andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        create(requester.actor(), input, key).andExpect(status().isCreated());
    }

    private void awaitBlockedCreation() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        do {
            boolean blocked = jdbc.sql("""
                    SELECT EXISTS (
                        SELECT 1 FROM pg_locks
                        WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid))
                    )
                    """).query(Boolean.class).single();
            if (blocked) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Money request creation did not wait for the payer remap transaction");
    }

    @Test
    void deletionOfCustomUpiClearsReferenceAndConstraintsProtectPendingSnapshots() throws Exception {
        var requester = openedCustomer();
        var payer = openedCustomer();
        UUID custom = customUpi(requester.actor(), requester.account());
        UUID id = id(body(create(requester.actor(), upiPayload(custom, payer.address()), key()).andExpect(status().isCreated())));
        for (String invalid : List.of("amount = 0", "amount = 'NaN'", "payer_customer_id = requester_customer_id",
                "valid_till = 'infinity'", "created_at = '-infinity'", "requester_upi_snapshot = ' '", "status = 'PAID'")) {
            assertThatThrownBy(() -> jdbc.sql("UPDATE money_request SET " + invalid + " WHERE id = :id")
                    .param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> jdbc.sql("UPDATE money_request SET requester_upi_id = :foreign WHERE id = :id")
                .param("foreign", payer.upi()).param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE money_request SET requester_account_id = :foreign WHERE id = :id")
                .param("foreign", payer.account()).param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);

        request(requester.actor(), delete("/api/v1/upis/" + custom)).andExpect(status().isNoContent());
        assertThat(jdbc.sql("""
                SELECT requester_upi_id IS NULL AND requester_upi_snapshot LIKE 'fixture-%'
                    AND requester_account_id = :account FROM money_request WHERE id = :id
                """).param("id", id).param("account", requester.account()).query(Boolean.class).single()).isTrue();
    }

    @Test
    void migratesAnExistingV40SchemaAndValidatesAPristineSchema() {
        String schema = "money_request_upgrade_" + key().replace("-", "");
        var config = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            var original = config.target("40").load();
            assertThat(original.migrate().migrationsExecuted).isEqualTo(40);
            jdbc.sql("""
                    INSERT INTO %s.bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                        otp_consumption_seconds, otp_resend_cooldown_seconds, created_at, updated_at)
                    VALUES (1, 7, 300, 5, 120, 30, now(), now())
                    """.formatted(schema)).update();
            var latest = config.target("41").load();
            assertThat(latest.migrate().migrationsExecuted).isOne();
            latest.validate();
            assertThat(jdbc.sql("SELECT otp_length = 7 AND money_request_validity_hours IS NULL FROM "
                    + schema + ".bank_configuration").query(Boolean.class).single()).isTrue();
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".money_request").query(Long.class).single()).isZero();
            assertThat(jdbc.sql("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank DESC LIMIT 1")
                    .query(String.class).single()).isEqualTo("41");
        } finally {
            jdbc.sql("DROP SCHEMA " + schema + " CASCADE").update();
        }
    }

    private void suspend(UUID account) {
        jdbc.sql("""
                UPDATE account SET status = 'SUSPENDED', suspended_until = now() + interval '1 day', updated_at = now()
                WHERE id = :id
                """).param("id", account).update();
    }

    private Map<String, Object> financialCounts() {
        return jdbc.sql("""
                SELECT (SELECT count(*) FROM financial_transaction) AS transactions,
                       (SELECT count(*) FROM transaction_account_effect) AS effects,
                       (SELECT count(*) FROM ledger_entry) AS ledger,
                       (SELECT count(*) FROM branch_financial_movement) AS movements
                """).query().singleRow();
    }

    private List<BigDecimal> balances(UUID... ids) {
        return jdbc.sql("SELECT balance FROM account WHERE id IN (:ids) ORDER BY id")
                .param("ids", List.of(ids)).query(BigDecimal.class).list();
    }

    private ObjectNode upiPayload(UUID receiver, String payer) {
        return json.createObjectNode().put("requesterUpiId", receiver.toString()).put("payerUpiId", payer)
                .put("amount", new BigDecimal("5.25")).put("remark", "  Dinner share  ");
    }

    private ResultActions create(Fixture actor, JsonNode input, String key) throws Exception {
        return request(actor, post(PATH).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", key)
                .content(json.writeValueAsBytes(input)));
    }

    private ResultActions request(Fixture actor, MockHttpServletRequestBuilder request) throws Exception {
        String token = tokens.issueAccessToken(actor.userId(), actor.userRole()).tokenValue();
        return mvc.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    private static UUID id(JsonNode body) {
        return UUID.fromString(body.path("moneyRequestId").asString());
    }

    private Participant openedCustomer() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID account = open(customer, "SAVINGS");
        return jdbc.sql("SELECT id, upi_address FROM upi WHERE customer_id = :id AND type = 'DEFAULT_PHONE'")
                .param("id", customer.customerId()).query((row, index) -> new Participant(customer, account,
                        row.getObject("id", UUID.class), row.getString("upi_address"))).single();
    }

    private UUID open(Fixture actor, String accountType) throws Exception {
        var result = body(request(actor, post("/api/v1/accounts").contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", key()).content(json.writeValueAsBytes(Map.of("accountType", accountType, "branchId", branch))))
                .andExpect(status().isCreated()));
        return UUID.fromString(result.path("accountId").asString());
    }

    private UUID customUpi(Fixture actor, UUID account) throws Exception {
        var result = body(request(actor, post("/api/v1/accounts/" + account + "/upis").contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", key()).content(json.writeValueAsBytes(Map.of("prefix", "fixture-" + key().substring(0, 12)))))
                .andExpect(status().isCreated()));
        return UUID.fromString(result.path("upiId").asString());
    }

    private Fixture actor(UserRole role) {
        return new TransactionTemplate(transactions).execute(tx -> {
            String label = key().substring(0, 24);
            Instant now = Instant.now();
            var user = UserAccount.create("money-request-" + label, "fixture-hash", role, now);
            entities.persist(user);
            if (role == UserRole.CUSTOMER) {
                entities.flush();
                String phone = Long.toString(7_000_000_000L + ++phoneSuffix);
                var profile = new CustomerIdentityService.Profile("Money Request Customer " + phone,
                        LocalDate.of(1990, 1, 1), label + "@example.test", phone,
                        new CustomerIdentityService.Address("Fixture Address", null, "Indore", "Madhya Pradesh", "452001", "IN"),
                        null);
                UUID customer = customers.create(user.getId(), profile, false, false);
                reservations.reserve(customer);
                return new Fixture(user.getId(), role, customer, phone, null);
            }
            var employee = Employee.create(user, label, "Money Request Staff", label + "@example.test", now);
            entities.persist(employee);
            return new Fixture(user.getId(), role, null, null, employee.getId());
        });
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String signingKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static final class JwtKeys {
        private static final String ACCESS = signingKey();
        private static final String REFRESH = signingKey();
    }

    private record Participant(Fixture actor, UUID account, UUID upi, String address) {}

    private record Fixture(UUID userId, UserRole userRole, UUID customerId, String phone, UUID employeeId)
            implements AuthenticatedIdentity {
        @Override public String role() { return userRole.name(); }
        @Override public String getName() { return userId.toString(); }
    }
}
