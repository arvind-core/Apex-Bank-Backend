package com.apexbank.modules.dashboard.api;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.cleanup.ScheduledRequestCleanup;
import com.apexbank.modules.account.application.branchtransfer.BranchTransfers;
import com.apexbank.modules.account.application.closure.AccountClosures;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.application.scheduled.ScheduledPayments;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.account.domain.ScheduledPayment;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.domain.CardLimitRequest;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.card.domain.CreditCardApplication;
import com.apexbank.modules.card.domain.DebitCard;
import com.apexbank.modules.card.domain.Limits;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.customer.application.profile.CustomerProfileChanges;
import com.apexbank.modules.customer.domain.profile.ProfileChanges;
import com.apexbank.modules.dashboard.application.CustomerDashboard;
import com.apexbank.modules.dashboard.application.PendingRequests;
import com.apexbank.modules.dashboard.infrastructure.CustomerDashboardReadStore;
import com.apexbank.modules.finance.application.central.TransferFunds.Method;
import com.apexbank.modules.loan.application.LoanApplications;
import com.apexbank.modules.loan.application.LoanProducts;
import com.apexbank.modules.loan.domain.LoanApplication;
import com.apexbank.modules.loan.domain.LoanProduct;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.time.DatabaseTime;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true", "apexbank.customer.profile.http-enabled=true",
        "apexbank.account.http-enabled=true", "apexbank.organization.http-enabled=true",
        "apexbank.account.request-cleanup-enabled=true",
        "apexbank.finance.central-ledger.injection-retention=PT1H", "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.account.opening-retention=PT1H", "apexbank.upi.bank-suffix=pending.test",
        "server.forward-headers-strategy=none"
})
@Import({TestcontainersConfiguration.class, PendingRequestsHttpIntegrationTest.Time.class})
@ActiveProfiles("test")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PendingRequestsHttpIntegrationTest extends DebitCardFixtures {
    private static final String PATH = "/api/v1/customers/me/pending-requests";
    private static final String DASHBOARD = "/api/v1/customers/me/dashboard";
    private static final Instant START = Instant.parse("2030-01-02T00:00:00Z");
    private static final Money LIMIT = Money.positive(BigDecimal.TEN);
    private static final Money INCREASE = Money.positive(BigDecimal.valueOf(20));
    private static final SecureRandom RANDOM = new SecureRandom();

    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private TokenOperations tokens;
    @Autowired private EntityManager entities;
    @Autowired private PendingRequests pending;
    @Autowired private CustomerDashboard dashboard;
    @Autowired private ExecuteAccountTransfer payments;
    @Autowired private AccountClosures closures;
    @Autowired private ScheduledRequestCleanup requestCleanup;
    @Autowired private BranchTransfers transfers;
    @Autowired private CustomerProfileChanges profiles;
    @Autowired private ScheduledPayments schedules;
    @Autowired private LoanApplications loans;
    @Autowired private LoanProducts products;
    @Autowired private MutableClock clock;
    @MockitoSpyBean private JdbcClient dashboardJdbc;
    @MockitoSpyBean private CustomerDashboardReadStore dashboardReads;
    @MockitoSpyBean private AccountExpiry accountExpiry;
    @MockitoSpyBean private DatabaseTime databaseTime;

    @DynamicPropertySource
    static void signingKeys(DynamicPropertyRegistry registry) {
        for (String property : List.of("apexbank.auth.jwt.access-signing-key", "apexbank.auth.jwt.refresh-signing-key")) {
            String encoded = Base64.getEncoder().encodeToString(bytes(32));
            registry.add(property, () -> encoded);
        }
    }

    @BeforeEach
    void resetClock() {
        clock.instant = START;
        jdbc.sql("""
                UPDATE bank_configuration SET account_closure_request_validity_hours = 24, transfer_minimum = .01,
                    transfer_maximum = 100, transfer_daily_maximum = 100, transfer_otp_threshold = 100,
                    account_ifsc_fee = 0, upi_fee = 0 WHERE id = 1
                """).update();
    }

    @Test
    void globallyPagesEveryFamilyAndScopesMoneyDirectionAndDetailRoutes() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        Actor peer = actor(UserRole.CUSTOMER);
        UUID savings = account(owner, AccountType.SAVINGS);
        UUID peerAccount = account(peer, AccountType.SAVINGS);
        UUID current = zeroBalanceAccount(owner, AccountType.CURRENT);
        Actor destination = actor(UserRole.MANAGER);
        UUID target = createBranchFor(destination);
        UUID closure = closure(current);
        var branchRequest = transfers.create(owner, savings, target, "Private transfer reason", key());
        var profile = profiles.submit(owner, branch, new ProfileChanges("Private proposed name", null), "Profile reason", key());
        var peerProfile = profiles.submit(peer, branch, new ProfileChanges("Private proposed name", null), "Profile reason", key());
        UUID loan = loan(owner, savings);
        cards(owner, savings);
        UUID outward = money(savings, peer);
        UUID inward = money(peerAccount, owner);
        UUID scheduled = schedule(owner, savings, peer, peerAccount);

        long auditBefore = auditCount();
        var all = page(owner, "");
        assertThat(all.path("totalElements").asLong()).isEqualTo(10);
        assertThat(all.path("items").valueStream().map(row -> row.path("requestType").asString()).toList())
                .containsExactly("ACCOUNT_CLOSURE", "BRANCH_TRANSFER", "CREDIT_CARD_APPLICATION", "CREDIT_CARD_LIMIT",
                        "DEBIT_CARD_LIMIT", "LOAN_APPLICATION", "MONEY_REQUEST", "MONEY_REQUEST",
                        "PROFILE_CHANGE", "SCHEDULED_PAYMENT");
        assertThat(all.path("items").valueStream().map(row -> row.path("createdAt").asString()).distinct())
                .containsExactly(START.toString());
        assertThat(all.toString()).doesNotContain("Private", "fixture-address", "example.test");
        for (var row : all.path("items")) {
            mvc.perform(get(row.path("navigation").path("detailPath").asString()).header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                    .andExpect(status().isOk());
        }
        assertThat(page(owner, "?pageSize=3&page=3").path("items").size()).isEqualTo(1);
        assertThat(page(owner, "?pageSize=3&page=3").path("totalPages").asLong()).isEqualTo(4);
        assertThat(page(owner, "?pageSize=3&page=1000").path("totalElements").asLong()).isEqualTo(10);
        assertThat(page(owner, "?sort=createdAt,asc").path("items")).isEqualTo(all.path("items"));
        var pendingOnly = page(owner, "?status=PENDING&pageSize=2&page=2");
        assertThat(pendingOnly.path("totalElements").asLong()).isEqualTo(6);
        assertThat(pendingOnly.path("totalPages").asLong()).isEqualTo(3);
        assertThat(pendingOnly.path("items").valueStream().map(row -> row.path("status").asString()))
                .containsExactly("PENDING", "PENDING");

        String pendingMoney = "?requestType=MONEY_REQUEST&status=PENDING&pageSize=1&page=";
        var firstMoney = page(owner, pendingMoney + "0");
        var secondMoney = page(owner, pendingMoney + "1");
        var afterMoney = page(owner, pendingMoney + "2");
        assertThat(firstMoney.path("totalElements").asLong()).isEqualTo(2);
        assertThat(secondMoney.path("totalPages").asLong()).isEqualTo(2);
        assertThat(afterMoney.path("totalElements").asLong()).isEqualTo(2);
        assertThat(afterMoney.path("items").isEmpty()).isTrue();
        assertThat(List.of(firstMoney.path("items").get(0), secondMoney.path("items").get(0)))
                .containsExactlyElementsOf(page(owner, "?requestType=MONEY_REQUEST").path("items").valueStream().toList());
        var incompatible = page(owner, "?requestType=MONEY_REQUEST&status=SCHEDULED");
        assertThat(incompatible.path("totalElements").asLong()).isZero();
        assertThat(incompatible.path("items").isEmpty()).isTrue();
        assertThat(row(page(peer, "?status=PENDING&requestType=MONEY_REQUEST"), outward)
                .path("direction").asString()).isEqualTo("INCOMING");

        var preview = pending.latest(owner, START);
        assertThat(preview.totalElements()).isEqualTo(10);
        assertThat(preview.items()).extracting(item -> item.requestId().toString())
                .containsExactlyElementsOf(all.path("items").valueStream().limit(3).map(row -> row.path("requestId").asString()).toList());
        var dashboardPreview = dashboardPage(owner).path("pendingRequests");
        assertThat(dashboardPreview.path("totalElements")).isEqualTo(all.path("totalElements"));
        assertThat(dashboardPreview.path("items").valueStream().toList())
                .containsExactlyElementsOf(all.path("items").valueStream().limit(3).toList());

        var creditLimit = type(all, "CREDIT_CARD_LIMIT");
        var debitLimit = type(all, "DEBIT_CARD_LIMIT");
        for (var cardLimit : List.of(creditLimit, debitLimit)) {
            check(cardLimit, "PENDING", false);
            assertThat(cardLimit.path("maskedHint").asString()).isEqualTo("************1234");
        }
        assertThat(debitLimit.path("navigation").path("detailPath").asString()).matches("/api/v1/debit-cards/[^/]+");
        assertThat(creditLimit.path("navigation").path("detailPath").asString())
                .isEqualTo("/api/v1/credit-cards/" + creditLimit.path("navigation").path("cardId").asString()
                        + "/limit-requests/" + creditLimit.path("requestId").asString());
        assertThat(page(owner, "?requestType=MONEY_REQUEST").path("items").valueStream()
                .map(item -> item.path("requestId").asString()).toList()).isSorted();
        check(row(all, closure), "PENDING", true);
        check(row(all, profile.requestId()), "PENDING", true);
        check(row(all, outward), "PENDING", true);
        check(row(all, inward), "PENDING", false);
        assertThat(row(all, inward).path("direction").asString()).isEqualTo("INCOMING");
        assertThat(row(page(peer, "?requestType=MONEY_REQUEST"), outward).path("direction").asString()).isEqualTo("INCOMING");
        check(row(page(peer, "?requestType=MONEY_REQUEST"), outward), "PENDING", false);
        check(row(page(peer, "?requestType=MONEY_REQUEST"), inward), "PENDING", true);
        assertThat(page(peer, "").path("totalElements").asLong()).isEqualTo(3);
        mvc.perform(get(row(all, profile.requestId()).path("navigation").path("detailPath").asString())
                .header(HttpHeaders.AUTHORIZATION, bearer(peer))).andExpect(status().isNotFound());
        assertThat(auditCount()).isEqualTo(auditBefore);

        assertThat(row(all, loan).path("cancellationAllowed").asBoolean()).isEqualTo(loans.get(owner, loan).cancellationAllowed());
        check(row(all, branchRequest.requestId()), branchRequest.status().name(), branchRequest.cancellationAllowed());
        transfers.decide(branchManager, branch, branchRequest.requestId(), BranchTransfers.Decision.APPROVE, null, key());
        var next = transfers.customerDetails(owner, branchRequest.requestId());
        check(row(page(owner, "?requestType=BRANCH_TRANSFER"), branchRequest.requestId()), next.status().name(), next.cancellationAllowed());
        transfers.decide(destination, target, branchRequest.requestId(), BranchTransfers.Decision.APPROVE, null, key());
        check(row(page(owner, "?requestType=BRANCH_TRANSFER"), branchRequest.requestId()), "SCHEDULED", false);
        closures.cancel(owner, closure);
        profiles.cancel(owner, profile.requestId());
        mvc.perform(post("/api/v1/money-requests/" + outward + "/cancel")
                .header(HttpHeaders.AUTHORIZATION, bearer(peer)).header("Idempotency-Key", key()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/money-requests/" + outward + "/cancel")
                .header(HttpHeaders.AUTHORIZATION, bearer(owner)).header("Idempotency-Key", key()))
                .andExpect(status().isNoContent());

        clock.instant = START.plus(Duration.ofMinutes(30));
        check(row(page(owner, "?requestType=SCHEDULED_PAYMENT"), scheduled), "SCHEDULED", true);
        schedules.cancel(owner, scheduled);
        assertThat(page(owner, "?requestType=SCHEDULED_PAYMENT").path("totalElements").asLong()).isZero();
        clock.instant = START.plus(Duration.ofHours(1)).minusNanos(1000);
        assertThat(page(owner, "?requestType=MONEY_REQUEST&status=PENDING").path("totalElements").asLong()).isOne();
        clock.instant = START.plus(Duration.ofHours(1));
        assertThat(page(owner, "?requestType=MONEY_REQUEST&status=PENDING").path("totalElements").asLong()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM money_request WHERE id = :id").param("id", inward).query(Long.class).single()).isEqualTo(1);
        assertThat(page(owner, "").path("totalElements").asLong()).isEqualTo(5);
        clock.instant = START.plus(Duration.ofDays(10));
        for (String type : List.of("DEBIT_CARD_LIMIT", "CREDIT_CARD_LIMIT", "CREDIT_CARD_APPLICATION")) {
            assertThat(page(owner, "?requestType=" + type).path("items").isEmpty()).isTrue();
        }
        clock.instant = branchRequest.validTill();
        check(row(page(owner, "?requestType=BRANCH_TRANSFER"), branchRequest.requestId()), "SCHEDULED", false);

        clock.instant = clock.instant.isBefore(peerProfile.validTill()) ? peerProfile.validTill() : clock.instant;
        doReturn(START.plus(Duration.ofHours(1))).when(databaseTime).now();
        var excluded = List.of("account", "upi", "financial_transaction", "ledger_entry", "loan_application",
                "credit_card_application", "card_limit_request", "debit_card", "credit_card", "otp_challenge",
                "authentication_cleanup_schedule", "scheduled_payment", "branch_funding_request", "notification",
                "idempotency_record");
        var beforeCleanup = excluded.stream().map(this::storedRows).toList();
        assertThat(requestCleanup.runDueBatch(() -> 20_000)).isPresent();
        assertThat(jdbc.sql("SELECT count(*) FROM money_request WHERE id = :id")
                .param("id", inward).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM customer_profile_change_request WHERE id = :id")
                .param("id", peerProfile.requestId()).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE action = 'CUSTOMER_PROFILE_CHANGE_EXPIRED' AND entity_id = :id")
                .param("id", peerProfile.requestId().toString()).query(Long.class).single()).isOne();
        assertThat(excluded.stream().map(this::storedRows).toList()).isEqualTo(beforeCleanup);
        assertThat(page(owner, "?requestType=MONEY_REQUEST").path("totalElements").asLong()).isZero();
        check(row(page(owner, "?requestType=BRANCH_TRANSFER"), branchRequest.requestId()), "SCHEDULED", false);
    }

    private List<String> storedRows(String table) {
        return jdbc.sql("SELECT to_jsonb(row)::text FROM " + table + " row ORDER BY 1").query(String.class).list();
    }

    @Test
    void respectsExecutionDeadlineAndInFlightState() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        Actor peer = actor(UserRole.CUSTOMER);
        UUID source = account(owner, AccountType.SAVINGS);
        UUID destination = account(peer, AccountType.SAVINGS);
        UUID scheduled = schedule(owner, source, peer, destination);
        clock.instant = START.plusSeconds(1800);
        check(row(page(owner, "?requestType=SCHEDULED_PAYMENT&status=SCHEDULED"), scheduled), "SCHEDULED", true);
        clock.instant = clock.instant.plusNanos(1000);
        assertThat(page(owner, "?requestType=SCHEDULED_PAYMENT&status=SCHEDULED").path("items").isEmpty()).isTrue();
        assertThat(page(peer, "?requestType=SCHEDULED_PAYMENT").path("items").isEmpty()).isTrue();

        var transaction = new TransactionTemplate(transactions);
        transaction.executeWithoutResult(tx -> entities.find(ScheduledPayment.class, scheduled).begin(START.plusSeconds(1200)));
        check(row(page(owner, "?requestType=SCHEDULED_PAYMENT&status=PROCESSING"), scheduled), "PROCESSING", false);
        mvc.perform(delete("/api/v1/scheduled-payments/" + scheduled).header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SCHEDULE_NOT_CANCELLABLE"));
        transaction.executeWithoutResult(tx -> entities.find(ScheduledPayment.class, scheduled).finish(false, clock.instant()));
        assertThat(page(owner, "?requestType=SCHEDULED_PAYMENT").path("items").isEmpty()).isTrue();
    }

    @Test
    void readsCountAndPreviewFromTheSameSnapshotAfterAConcurrentCommit() {
        Actor owner = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        var snapshot = new TransactionTemplate(transactions);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        try (var writer = Executors.newSingleThreadExecutor()) {
            snapshot.executeWithoutResult(tx -> {
                assertThat(pending.latest(owner, START).totalElements()).isZero();
                var submission = writer.submit(() -> profiles.submit(owner, branch, new ProfileChanges("Updated fixture name", null),
                        "Fixture profile reason", key()));
                assertDoesNotThrow(() -> submission.get(10, TimeUnit.SECONDS));
                var before = pending.latest(owner, START);
                assertThat(before.totalElements()).isZero();
                assertThat(before.items()).isEmpty();
            });
        }
        var after = pending.latest(owner, START);
        assertThat(after.totalElements()).isOne();
        assertThat(after.items()).hasSize(1);
    }

    @Test
    void rejectsInvalidInputAndIneligibleCallersAndReturnsAnEmptyPage() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        String bearer = bearer(owner);
        assertThat(page(owner, "").path("totalElements").asLong()).isZero();
        assertThat(page(owner, "").path("items").isEmpty()).isTrue();
        for (String input : List.of("requestType=money_request", "requestType=", "requestType=MONEY_REQUEST&requestType=MONEY_REQUEST",
                "status=pending", "status=", "status=PENDING&status=PENDING", "status=PENDING&status=SCHEDULED",
                "status=PAID", "sort=status,asc", "page=1001", "page=-1", "page=1&page=2", "pageSize=0", "pageSize=101", "owner=private-marker")) {
            mvc.perform(get(PATH + "?" + input).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED")).andExpect(header().string("Cache-Control", "no-store"));
        }
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer invalid")).andExpect(status().isUnauthorized());
        for (Actor employee : List.of(admin, branchManager)) {
            mvc.perform(get(PATH + "?status=PENDING").header(HttpHeaders.AUTHORIZATION, bearer(employee))).andExpect(status().isForbidden());
        }
        mvc.perform(delete(PATH).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isForbidden());
        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, bearer).header(HttpHeaders.ORIGIN, "https://other.test"))
                .andExpect(status().isForbidden());
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", owner.userId()).update();
        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isUnauthorized());
    }

    @Test
    void dashboardScopesBalancesAndKeepsTheDefaultMappingWhileAnAccountIsUnavailable() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        Actor other = actor(UserRole.CUSTOMER);
        UUID foreignAccount = account(other, AccountType.SAVINGS);
        Actor historicalOwner = actor(UserRole.CUSTOMER);
        UUID historical = zeroBalanceAccount(historicalOwner, AccountType.SAVINGS);
        jdbc.sql("UPDATE account SET status = 'CLOSED', closed_at = updated_at WHERE id = :id").param("id", historical).update();
        var empty = dashboardPage(owner);
        assertThat(empty.path("asOf").asString()).isEqualTo(START.toString());
        assertThat(empty.path("combinedActiveBalance").decimalValue()).isEqualByComparingTo("0.00");
        assertThat(empty.path("activeAccountCount").asInt()).isZero();
        assertThat(empty.path("savings").isNull()).isTrue();
        assertThat(empty.path("current").isNull()).isTrue();
        for (String array : List.of("recentActivity", "creditCards", "activeLoans", "nearestDues")) {
            assertThat(empty.path(array).isArray()).isTrue();
            assertThat(empty.path(array).isEmpty()).isTrue();
        }
        assertThat(empty.path("upi").path("defaultAvailable").asBoolean()).isFalse();
        assertThat(empty.path("upi").path("defaultAccountId").isNull()).isTrue();
        assertThat(empty.toString()).doesNotContain(foreignAccount.toString());
        assertThat(dashboardPage(historicalOwner).path("savings").isNull()).isTrue();
        mvc.perform(get("/api/v1/accounts/" + historical).header(HttpHeaders.AUTHORIZATION, bearer(historicalOwner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CLOSED"));

        UUID savings = account(owner, AccountType.SAVINGS);
        var single = dashboardPage(owner);
        assertThat(single.path("combinedActiveBalance").decimalValue()).isEqualByComparingTo("20.00");
        assertThat(single.path("savings").path("primary").asBoolean()).isTrue();
        assertThat(single.path("savings").path("maskedAccountNumber").asString()).matches("\\*{4}[0-9]{4}");
        mvc.perform(get(single.path("savings").path("detailPath").asString())
                .header(HttpHeaders.AUTHORIZATION, bearer(other))).andExpect(status().isNotFound());

        UUID current = zeroBalanceAccount(owner, AccountType.CURRENT);
        assertThat(dashboardPage(owner).path("current").path("balance").decimalValue()).isEqualByComparingTo("0.00");
        var receipt = payments.execute(owner, savings, current, Method.OWN_ACCOUNT, new BigDecimal("1.23"),
                "Private fixture remark", key());
        var moved = dashboardPage(owner);
        assertThat(moved.path("activeAccountCount").asInt()).isEqualTo(2);
        assertThat(moved.path("combinedActiveBalance").decimalValue()).isEqualByComparingTo("20.00");
        assertThat(moved.path("savings").path("balance").decimalValue()).isEqualByComparingTo("18.77");
        assertThat(moved.path("current").path("balance").decimalValue()).isEqualByComparingTo("1.23");
        assertThat(moved.path("recentActivity").valueStream()
                .map(activity -> activity.path("transactionReference").asString()).toList()).containsOnlyOnce(receipt.transactionReference());
        assertThat(moved.toString()).doesNotContain("Private fixture remark", "example.test", foreignAccount.toString());
        payments.execute(owner, current, savings, Method.OWN_ACCOUNT, new BigDecimal("1.23"), null, key());

        mvc.perform(patch("/api/v1/customers/me/default-upi").header(HttpHeaders.AUTHORIZATION, bearer(owner))
                .contentType(MediaType.APPLICATION_JSON).content(json.createObjectNode().put("accountId", current.toString()).toString()))
                .andExpect(status().isOk());
        var customPrefix = "dashboard-" + key().substring(0, 12);
        mvc.perform(post("/api/v1/accounts/" + current + "/upis").header(HttpHeaders.AUTHORIZATION, bearer(owner))
                .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                .content(json.createObjectNode().put("prefix", customPrefix).toString()))
                .andExpect(status().isCreated());
        var mapped = dashboardPage(owner);
        assertThat(mapped.path("upi").path("availableCustomCount").asInt()).isOne();
        assertThat(mapped.toString()).doesNotContain(customPrefix);
        jdbc.sql("""
                UPDATE account SET status = 'SUSPENDED', suspended_until = :at WHERE id = :account
                """).param("at", START.plusSeconds(1).atOffset(ZoneOffset.UTC)).param("account", current).update();
        var suspended = dashboardPage(owner);
        assertThat(suspended.path("current").path("status").asString()).isEqualTo("SUSPENDED");
        assertThat(suspended.path("current").path("primary").asBoolean()).isTrue();
        assertThat(suspended.path("current").path("balance").isNull()).isTrue();
        assertThat(suspended.path("upi").path("defaultAccountId").asString()).isEqualTo(current.toString());
        assertThat(suspended.path("upi").path("defaultAvailable").asBoolean()).isFalse();
        assertThat(suspended.path("upi").path("availableCustomCount").asInt()).isZero();
        clock.instant = START.plusSeconds(1);
        assertThat(dashboardPage(owner).path("current").path("status").asString()).isEqualTo("ACTIVE");
        assertThat(dashboardPage(owner).path("upi").path("defaultAvailable").asBoolean()).isTrue();

        jdbc.sql("""
                UPDATE account SET status = 'CLOSURE_COOLING', suspended_until = NULL, closure_cooling_ends_at = :at
                WHERE id = :account
                """).param("at", START.plusSeconds(2).atOffset(ZoneOffset.UTC)).param("account", current).update();
        long audit = auditCount();
        assertThat(dashboardPage(owner).path("current").path("status").asString()).isEqualTo("CLOSURE_COOLING");
        clock.instant = START.plusSeconds(2);
        var closed = dashboardPage(owner);
        assertThat(closed.path("current").isNull()).isTrue();
        assertThat(closed.path("upi").path("defaultAccountId").isNull()).isTrue();
        assertThat(jdbc.sql("SELECT status FROM account WHERE id = :id").param("id", current).query(String.class).single())
                .isEqualTo("CLOSURE_COOLING");
        assertThat(auditCount()).isEqualTo(audit);
    }

    @Test
    void closureDeadlinesAgreeAcrossReadSnapshotsAndWritesUnderClockSkew() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        Actor peer = actor(UserRole.CUSTOMER);
        UUID savings = account(owner, AccountType.SAVINGS);
        UUID closingAccount = zeroBalanceAccount(owner, AccountType.CURRENT);
        UUID reviewBranch = createBranchFor(branchManager);
        relocate(closingAccount, branch, reviewBranch);
        var closure = closures.create(owner, closingAccount, "Synthetic closure", key());
        UUID id = closure.requestId();
        Instant deadline = closure.validTill();
        UUID money = money(savings, peer, deadline.minusSeconds(3600), deadline);
        String manager = "/api/v1/manager/branches/" + reviewBranch;
        String customerDetail = manager + "/customers/" + customer(owner);
        String review = manager + "/account-closure-requests/" + id;
        long auditBefore = auditCount();

        for (Instant cutoff : List.of(deadline.minusNanos(1000), deadline, deadline.plusNanos(1000))) {
            boolean eligible = cutoff.isBefore(deadline);
            int expected = eligible ? 1 : 0;
            clock.instant = eligible ? deadline.plusSeconds(60) : deadline.minusSeconds(60);
            doReturn(cutoff).when(databaseTime).now();
            clearInvocations(databaseTime);

            var filtered = page(owner, "?requestType=ACCOUNT_CLOSURE&pageSize=1");
            assertThat(filtered.path("totalElements").asInt()).isEqualTo(expected);
            assertThat(filtered.path("items").size()).isEqualTo(expected);
            verify(databaseTime).now();
            if (eligible) {
                check(row(filtered, id), "PENDING", true);
            }
            var pageTwo = page(owner, "?requestType=ACCOUNT_CLOSURE&pageSize=1&page=1");
            assertThat(pageTwo.path("totalElements").asInt()).isEqualTo(expected);
            assertThat(pageTwo.path("items").isEmpty()).isTrue();
            var board = dashboardPage(owner);
            assertThat(board.path("asOf").asString()).isEqualTo(clock.instant.toString());
            var preview = board.path("pendingRequests");
            assertThat(preview.path("totalElements").asInt()).isOne();
            check(row(preview, eligible ? id : money), "PENDING", true);
            assertThat(page(owner, "?requestType=MONEY_REQUEST").path("totalElements").asInt()).isEqualTo(1 - expected);

            clearInvocations(databaseTime);
            mvc.perform(get(manager + "/work-queue").param("type", "ACCOUNT_CLOSURE").param("pageSize", "1")
                            .header(HttpHeaders.AUTHORIZATION, bearer(branchManager)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(expected))
                    .andExpect(jsonPath("$.totalPending").value(expected))
                    .andExpect(jsonPath("$.countsByType.ACCOUNT_CLOSURE").value(expected))
                    .andExpect(jsonPath("$.items.length()").value(expected));
            verify(databaseTime).now();
            var managerBoard = json.readTree(mvc.perform(get(manager + "/dashboard")
                            .header(HttpHeaders.AUTHORIZATION, bearer(branchManager)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.totalPending").value(expected))
                    .andExpect(jsonPath("$.countsByType.ACCOUNT_CLOSURE").value(expected))
                    .andExpect(jsonPath("$.workQueue.length()").value(expected))
                    .andReturn().getResponse().getContentAsString());
            assertThat(managerBoard.path("asOf").asString()).isEqualTo(clock.instant.toString());
            var detail = json.readTree(mvc.perform(get(customerDetail).header(HttpHeaders.AUTHORIZATION, bearer(branchManager)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.pendingRequests.length()").value(expected))
                    .andReturn().getResponse().getContentAsString());
            if (eligible) {
                assertThat(managerBoard.at("/workQueue/0/requestId").asString()).isEqualTo(id.toString());
                assertThat(detail.at("/pendingRequests/0/detailPath").asString()).isEqualTo(review);
            }
            mvc.perform(get(review).header(HttpHeaders.AUTHORIZATION, bearer(branchManager)))
                    .andExpect(eligible ? status().isOk() : status().isNotFound());
            if (!eligible) {
                mvc.perform(delete("/api/v1/account-closure-requests/" + id).header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CLOSURE_REQUEST_NOT_CANCELLABLE"));
                mvc.perform(post(review + "/decision").header(HttpHeaders.AUTHORIZATION, bearer(branchManager))
                                .header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                                .content("{\"decision\":\"REJECT\",\"reason\":\"Synthetic review\"}"))
                        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_ALREADY_EXPIRED"));
            }
        }
        assertThat(auditCount()).isEqualTo(auditBefore);
        assertThat(jdbc.sql("SELECT status FROM account_closure_request WHERE id = :id")
                .param("id", id).query(String.class).single()).isEqualTo("PENDING");
        doReturn(deadline.minusNanos(1000)).when(databaseTime).now();
        clock.instant = deadline.plusSeconds(60);
        mvc.perform(delete("/api/v1/account-closure-requests/" + id).header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isNoContent());
    }

    @Test
    void dashboardUsesOneSnapshotAndBoundsProjectionQueriesAsHistoryGrows() {
        Actor owner = actor(UserRole.CUSTOMER);
        UUID savings = account(owner, AccountType.SAVINGS);
        UUID current = zeroBalanceAccount(owner, AccountType.CURRENT);
        profiles.submit(owner, branch, new ProfileChanges("Fixture change", null), "Fixture reason", key());
        clearInvocations(dashboardJdbc);
        var small = dashboard.get(owner);
        verifyDashboardQueries();
        var snapshot = new TransactionTemplate(transactions);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        try (var writer = Executors.newSingleThreadExecutor()) {
            snapshot.executeWithoutResult(tx -> {
                var before = dashboard.get(owner);
                var transfer = writer.submit(() -> payments.execute(owner, savings, current, Method.OWN_ACCOUNT,
                        new BigDecimal("1.23"), null, key()));
                assertDoesNotThrow(() -> transfer.get(10, TimeUnit.SECONDS));
                assertThat(dashboard.get(owner)).isEqualTo(before);
            });
        }
        assertThat(dashboard.get(owner).current().balance()).isEqualByComparingTo("1.23");
        assertThat(dashboard.get(owner).recentActivity()).hasSize(small.recentActivity().size() + 1);
        for (int index = 0; index < 64; index++) {
            payments.execute(owner, savings, current, Method.OWN_ACCOUNT, new BigDecimal("0.01"), null, key());
        }
        var tiedAt = START.plusSeconds(1);
        clock.instant = tiedAt;
        doReturn(tiedAt).when(accountExpiry).now();
        var tiedReferences = new ArrayList<String>();
        for (int index = 0; index < 6; index++) {
            var failed = payments.execute(owner, savings, current, Method.OWN_ACCOUNT, new BigDecimal("30.00"), null, key());
            assertThat(failed.status()).isEqualTo("FAILED");
            tiedReferences.add(failed.transactionReference());
        }
        clearInvocations(dashboardJdbc);
        var large = dashboard.get(owner);
        verifyDashboardQueries();
        assertThat(large.recentActivity()).hasSize(5).doesNotHaveDuplicates();
        assertThat(large.recentActivity()).allMatch(activity -> activity.transactionAt().equals(tiedAt));
        assertThat(large.recentActivity().stream().map(activity -> activity.transactionReference()).toList())
                .containsExactlyElementsOf(tiedReferences.stream().sorted(Comparator.reverseOrder()).limit(5).toList());
        assertThat(dashboard.get(owner).recentActivity()).isEqualTo(large.recentActivity());
    }

    private void verifyDashboardQueries() {
        verify(dashboardJdbc, times(8)).sql(argThat(sql -> !sql.equals("select clock_timestamp()")));
        verify(dashboardJdbc).sql("select clock_timestamp()");
    }

    @Test
    void dashboardAppliesSecurityAndSanitizesRequiredQueryFailure() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        String bearer = bearer(owner);
        mvc.perform(get(DASHBOARD)).andExpect(status().isUnauthorized());
        mvc.perform(get(DASHBOARD).header(HttpHeaders.AUTHORIZATION, "Bearer invalid")).andExpect(status().isUnauthorized());
        for (Actor employee : List.of(admin, branchManager)) {
            mvc.perform(get(DASHBOARD).header(HttpHeaders.AUTHORIZATION, bearer(employee))).andExpect(status().isForbidden());
        }
        mvc.perform(post(DASHBOARD).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isForbidden());
        mvc.perform(get(DASHBOARD + "/extra").header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isForbidden());
        mvc.perform(get(DASHBOARD).header(HttpHeaders.AUTHORIZATION, bearer).header(HttpHeaders.ORIGIN, "http://localhost"))
                .andExpect(status().isOk());
        mvc.perform(get(DASHBOARD).header(HttpHeaders.AUTHORIZATION, bearer).header(HttpHeaders.ORIGIN, "https://foreign.test"))
                .andExpect(status().isForbidden());
        mvc.perform(get(DASHBOARD + "?owner=x&owner=y").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        doThrow(new DataAccessResourceFailureException("Private test diagnostic")).when(dashboardReads).accounts(any(), any());
        mvc.perform(get(DASHBOARD).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                .andExpect(jsonPath("$.combinedActiveBalance").doesNotExist())
                .andExpect(header().string("Cache-Control", "no-store"));
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", owner.userId()).update();
        mvc.perform(get(DASHBOARD).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isUnauthorized());
    }

    private JsonNode dashboardPage(Actor owner) throws Exception {
        return json.readTree(mvc.perform(get(DASHBOARD).header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString());
    }

    private JsonNode page(Actor owner, String query) throws Exception {
        return json.readTree(mvc.perform(get(PATH + query).header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString());
    }

    private static JsonNode row(JsonNode page, UUID id) {
        return page.path("items").valueStream().filter(item -> item.path("requestId").asString().equals(id.toString()))
                .reduce((first, duplicate) -> { throw new AssertionError("Duplicate pending request"); }).orElseThrow();
    }

    private static JsonNode type(JsonNode page, String type) {
        return page.path("items").valueStream().filter(item -> item.path("requestType").asString().equals(type))
                .findFirst().orElseThrow();
    }

    private static void check(JsonNode row, String status, boolean cancellationAllowed) {
        assertThat(row.path("status").asString()).isEqualTo(status);
        assertThat(row.path("cancellationAllowed").asBoolean()).isEqualTo(cancellationAllowed);
    }

    private String bearer(Actor actor) {
        return "Bearer " + tokens.issueAccessToken(actor.userId(), UserRole.valueOf(actor.role())).tokenValue();
    }

    private long auditCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log").query(Long.class).single();
    }

    private UUID customer(Actor actor) {
        return jdbc.sql("SELECT id FROM customer WHERE user_account_id = :user").param("user", actor.userId())
                .query(UUID.class).single();
    }

    private UUID loan(Actor owner, UUID account) {
        var product = products.create(admin, "PENDING-" + key(), new LoanProducts.Edit("Pending fixture", null, true,
                BigDecimal.ONE, BigDecimal.valueOf(100_000), BigDecimal.ZERO, 1, 36,
                null, null, 18, 65, 1, null), key());
        record Validity(long version, int days) {}
        var validity = jdbc.sql("""
                SELECT version, (value->>'applicationValidityDays')::int AS days FROM configuration_history
                WHERE setting_key = 'loanValidityPolicy' ORDER BY version DESC LIMIT 1
                """).query(Validity.class).single();
        return new TransactionTemplate(transactions).execute(tx -> {
            var application = LoanApplication.submit(customer(owner), entities.find(LoanProduct.class, product.productId()),
                    branch, account, BigDecimal.valueOf(100), 12, 40, 50, validity.version(), Duration.ofDays(validity.days()), START);
            entities.persist(application);
            return application.getId();
        });
    }

    private void cards(Actor owner, UUID savings) {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            UUID customer = customer(owner);
            Instant validity = START.plus(Duration.ofDays(10));
            var debit = DebitCard.issue(UUID.randomUUID(), savings, bytes(45), bytes(32), "1234",
                    validity, new Limits(LIMIT, LIMIT, LIMIT, LIMIT), START);
            var credit = CreditCard.issue(UUID.randomUUID(), customer, branch, bytes(45), bytes(32), "1234", LIMIT, START, validity);
            entities.persist(debit);
            entities.persist(credit);
            entities.persist(CreditCardApplication.submit(customer, branch, 40, 50, START, validity));
            entities.flush();
            entities.persist(CardLimitRequest.pending(debit, customer, branch, Limits.Type.DOMESTIC_MONTHLY, INCREASE, START, validity));
            entities.persist(CardLimitRequest.pending(credit, INCREASE, "Private fixture reason", START, validity));
        });
    }

    private UUID closure(UUID account) {
        return jdbc.sql("""
                INSERT INTO account_closure_request (id, account_id, customer_id, reason, status, created_at, valid_till)
                SELECT gen_random_uuid(), id, customer_id, 'Private closure reason', 'PENDING', :now, :deadline
                FROM account WHERE id = :account RETURNING id
                """).param("account", account).param("now", START.atOffset(ZoneOffset.UTC))
                .param("deadline", START.plus(Duration.ofDays(1)).atOffset(ZoneOffset.UTC)).query(UUID.class).single();
    }

    private UUID money(UUID account, Actor payer) {
        return money(account, payer, START, START.plusSeconds(3600));
    }

    private UUID money(UUID account, Actor payer, Instant createdAt, Instant deadline) {
        return jdbc.sql("""
                INSERT INTO money_request (id, requester_customer_id, payer_customer_id, requester_account_id,
                    requester_upi_snapshot, requester_account_number_snapshot, requester_display_name_snapshot,
                    payer_upi_snapshot, payer_display_name_snapshot, amount, status, created_at, valid_till)
                SELECT gen_random_uuid(), customer_id, :payer, id, 'fixture-address@pending.test', account_number,
                       'Overlapping Customer', 'fixture-address@pending.test', 'Overlapping Customer', 1.25,
                       'PENDING', :now, :deadline
                FROM account WHERE id = :account RETURNING id
                """).param("payer", customer(payer)).param("account", account)
                .param("now", createdAt.atOffset(ZoneOffset.UTC)).param("deadline", deadline.atOffset(ZoneOffset.UTC))
                .query(UUID.class).single();
    }

    private UUID schedule(Actor owner, UUID source, Actor peer, UUID destination) {
        var payment = ScheduledPayment.create(owner.userId(), party(owner, source), party(peer, destination), null,
                LIMIT, Money.ZERO, "Private scheduled reason", UUID.randomUUID(), 1, false, START.plusSeconds(1200), START);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> entities.persist(payment));
        return payment.getId();
    }

    private ScheduledPayment.Party party(Actor actor, UUID account) {
        UUID customer = customer(actor);
        return jdbc.sql("SELECT id, upi_address FROM upi WHERE customer_id = :id AND type = 'DEFAULT_PHONE'")
                .param("id", customer).query((row, index) -> new ScheduledPayment.Party(customer, account,
                        row.getObject("id", UUID.class), row.getString("upi_address"))).single();
    }

    private static byte[] bytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Time {
        @Primary @Bean MutableClock pendingRequestsTestClock() { return new MutableClock(); }
    }

    static class MutableClock extends Clock {
        private volatile Instant instant = START;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant, zone); }
        @Override public Instant instant() { return instant; }
    }
}
