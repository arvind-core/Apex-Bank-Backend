package com.apexbank.modules.organization.api.query;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.branchtransfer.BranchTransfers;
import com.apexbank.modules.account.application.closure.AccountClosures;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.finance.application.central.TransferFunds.Method;
import com.apexbank.modules.organization.application.management.ReplaceBranchManager;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none", "apexbank.organization.http-enabled=true",
        "apexbank.finance.central-ledger.injection-retention=PT1H", "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.account.opening-retention=PT1H", "apexbank.upi.bank-suffix=manager-customers.test"
})
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ManagerCustomersIntegrationTest extends DebitCardFixtures {
    @Autowired private MockMvc http;
    @Autowired private TokenOperations tokens;
    @Autowired private ExecuteAccountTransfer transfers;
    @Autowired private BranchTransfers branchTransfers;
    @Autowired private AccountClosures closures;
    @Autowired private ReplaceBranchManager replacement;
    @Autowired private JsonMapper json;

    @DynamicPropertySource
    static void keys(DynamicPropertyRegistry registry) {
        String access = signingKey();
        String refresh = signingKey();
        registry.add("apexbank.auth.jwt.access-signing-key", () -> access);
        registry.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
    }

    @Test
    void searchCollapsesLocalAccountsAndScopesSameNamesCountsAndDrillDowns() throws Exception {
        UUID first = createBranchFor(branchManager);
        UUID second = createBranchFor(branchManager);
        var local = actor(UserRole.CUSTOMER);
        UUID localId = customerId(local);
        UUID savings = account(local, AccountType.SAVINGS, first);
        account(local, AccountType.CURRENT, first);
        var split = actor(UserRole.CUSTOMER);
        UUID splitId = customerId(split);
        UUID splitFirst = account(split, AccountType.SAVINGS, first);
        UUID splitSecond = account(split, AccountType.CURRENT, second);
        var unrelated = actor(UserRole.CUSTOMER);
        account(unrelated, AccountType.SAVINGS, second);
        UUID unrelatedId = customerId(unrelated);
        String path = customers(first);

        String low = localId.toString().compareTo(splitId.toString()) < 0 ? localId.toString() : splitId.toString();
        String high = low.equals(localId.toString()) ? splitId.toString() : localId.toString();
        read(branchManager, get(path).param("q", "dEbIt cArD").param("pageSize", "1"))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.totalElements").value(2)).andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.items[0].customerId").value(low));
        read(branchManager, get(path).param("page", "1").param("pageSize", "1"))
                .andExpect(jsonPath("$.items[0].customerId").value(high));
        read(branchManager, get(path).param("sort", "displayName,desc"))
                .andExpect(jsonPath("$.items[0].customerId").value(high));
        read(branchManager, get(path).param("q", login(local)))
                .andExpect(jsonPath("$.items[0].accountCount").value(2))
                .andExpect(jsonPath("$.items[0].activeAccountCount").value(2));
        read(branchManager, get(path).param("q", login(unrelated))).andExpect(jsonPath("$.totalElements").value(0));
        read(branchManager, get(path).param("q", "Debit%")).andExpect(jsonPath("$.totalElements").value(0));
        read(branchManager, get(path).param("q", "Debit_Card")).andExpect(jsonPath("$.totalElements").value(0));
        read(branchManager, get(path).param("q", "Card Customer")).andExpect(jsonPath("$.totalElements").value(0));
        read(branchManager, get(path + "/" + localId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.customer.email").doesNotExist()).andExpect(jsonPath("$.customer.trustScore").doesNotExist())
                .andExpect(jsonPath("$.accounts.length()").value(2))
                .andExpect(jsonPath("$.accounts[?(@.accountId == '%s')].maskedAccountNumber", savings).value(
                        org.hamcrest.Matchers.contains(org.hamcrest.Matchers.matchesPattern("\\*{4}[0-9]{4}"))));
        read(branchManager, get(path + "/" + splitId + "/accounts"))
                .andExpect(jsonPath("$.accounts.length()").value(1))
                .andExpect(jsonPath("$.accounts[0].accountId").value(splitFirst.toString()));
        read(branchManager, get(customers(second) + "/" + splitId + "/accounts"))
                .andExpect(jsonPath("$.accounts[0].accountId").value(splitSecond.toString()));
        read(branchManager, get(path + "/" + unrelatedId)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CUSTOMER_NOT_FOUND"));
        read(branchManager, get(path + "/" + unrelatedId + "/accounts")).andExpect(status().isNotFound());
    }

    @Test
    void rejectsInvalidRequestsAndIneligibleOrUnassignedActors() throws Exception {
        String path = customers(branch);
        var unassigned = actor(UserRole.MANAGER);
        var customer = actor(UserRole.CUSTOMER);
        http.perform(get(path)).andExpect(status().isUnauthorized());
        read(admin, get(path)).andExpect(status().isForbidden());
        read(customer, get(path)).andExpect(status().isForbidden());
        read(unassigned, get(path)).andExpect(status().isForbidden());
        read(branchManager, post(path)).andExpect(status().isForbidden());
        read(branchManager, get(path).header(HttpHeaders.ORIGIN, "https://elsewhere.example.test"))
                .andExpect(status().isForbidden());
        read(branchManager, get(path).header(HttpHeaders.ORIGIN, "http://localhost")).andExpect(status().isOk());
        read(branchManager, get(path).param("q", "\tDebit")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        read(branchManager, get(path).param("q", "x".repeat(101))).andExpect(status().isBadRequest());
        read(branchManager, get(path).param("q", "A", "B")).andExpect(status().isBadRequest());
        read(branchManager, get(path).param("page", "1001")).andExpect(status().isBadRequest());
        read(branchManager, get(path).param("pageSize", "0")).andExpect(status().isBadRequest());
        read(branchManager, get(path).param("sort", "userId,desc")).andExpect(status().isBadRequest());
        read(branchManager, get(path).param("email", "x")).andExpect(status().isBadRequest());
        read(branchManager, get(path + "/1-2-3-4-5")).andExpect(status().isBadRequest());
        jdbc.sql("UPDATE employee SET status = 'DEACTIVATION_SCHEDULED', deactivation_scheduled_at = now() WHERE id = :id")
                .param("id", unassigned.employeeId()).update();
        read(unassigned, get(path)).andExpect(status().isUnauthorized());
        jdbc.sql("UPDATE employee SET status = 'INACTIVE', deactivation_scheduled_at = NULL WHERE id = :id")
                .param("id", unassigned.employeeId()).update();
        read(unassigned, get(path)).andExpect(status().isUnauthorized());
    }

    @Test
    void activityKeepsEachEffectWithItsPostingBranchAcrossRelocation() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID ownerId = customerId(owner);
        UUID source = createBranchFor(branchManager);
        var destinationManager = actor(UserRole.MANAGER);
        UUID destination = createBranchFor(destinationManager);
        UUID moving = account(owner, AccountType.SAVINGS, source);
        UUID staying = account(owner, AccountType.CURRENT, source);
        configureTransfers();
        var before = transfer(owner, moving, staying, "3.00");
        var path = activity(source);
        var first = read(branchManager, get(path).param("activityType", "ACCOUNT_TRANSFER").param("pageSize", "1"))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.totalElements").value(2)).andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.items[0].transactionReference").value(before))
                .andReturn().getResponse().getContentAsString();
        var second = read(branchManager, get(path).param("activityType", "ACCOUNT_TRANSFER").param("pageSize", "1").param("page", "1"))
                .andExpect(jsonPath("$.items[0].transactionReference").value(before))
                .andReturn().getResponse().getContentAsString();
        var firstItem = json.readTree(first).path("items").get(0);
        var secondItem = json.readTree(second).path("items").get(0);
        assertThat(firstItem.path("activityId").stringValue()).isNotEqualTo(secondItem.path("activityId").stringValue());
        assertThat(firstItem.path("direction").stringValue()).isNotEqualTo(secondItem.path("direction").stringValue());
        assertThat(firstItem.path("maskedAccountNumber").stringValue()).matches("\\*{4}[0-9]{4}");

        relocate(moving, source, destination);
        var after = transfer(owner, staying, moving, "5.00");
        var target = activity(destination);
        read(destinationManager, get(target).param("accountId", moving.toString()).param("customerId", ownerId.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].transactionReference").value(after))
                .andExpect(jsonPath("$.items[0].direction").value("CREDIT"))
                .andExpect(jsonPath("$.items[0].amount").value(5.0))
                .andExpect(jsonPath("$.items[0].remark").doesNotExist())
                .andExpect(jsonPath("$.items[0].sourceAccount").doesNotExist());
        read(destinationManager, get(target).param("accountId", staying.toString()))
                .andExpect(jsonPath("$.totalElements").value(0));
        var otherOwner = actor(UserRole.CUSTOMER);
        account(otherOwner, AccountType.SAVINGS, source);
        read(destinationManager, get(target).param("customerId", customerId(otherOwner).toString()))
                .andExpect(jsonPath("$.totalElements").value(0));
        read(destinationManager, get(target).param("customerId", UUID.randomUUID().toString()))
                .andExpect(jsonPath("$.totalElements").value(0));
        read(branchManager, get(target)).andExpect(status().isForbidden());
        read(destinationManager, get(path)).andExpect(status().isForbidden());
        read(branchManager, get(path).param("customerId", ownerId.toString()).param("accountId", moving.toString()))
                .andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.items[0].transactionReference").value(before))
                .andExpect(jsonPath("$.items[0].direction").value("DEBIT"))
                .andExpect(jsonPath("$.items[1].activityType").value("ACCOUNT_INITIAL_FUNDING"));
        read(branchManager, get(path).param("customerId", ownerId.toString()).param("accountId", staying.toString()))
                .andExpect(jsonPath("$.items[0].transactionReference").value(after))
                .andExpect(jsonPath("$.items[0].direction").value("DEBIT"));
        String day = Instant.parse(firstItem.path("transactionAt").stringValue())
                .atZone(ZoneId.of("Asia/Kolkata")).toLocalDate().toString();
        read(branchManager, get(path).param("from", day).param("until", day).param("accountId", moving.toString())
                .param("activityType", "ACCOUNT_TRANSFER")).andExpect(jsonPath("$.totalElements").value(1));
        read(branchManager, get(path).param("accountId", moving.toString()).param("sort", "transactionAt,asc"))
                .andExpect(jsonPath("$.items[0].activityType").value("ACCOUNT_INITIAL_FUNDING"));
        read(branchManager, get(path).param("until", "2000-01-01")).andExpect(jsonPath("$.totalElements").value(0));
        for (String filter : new String[] {"from", "until"}) {
            read(branchManager, get(path).param(filter, "2026-02-30")).andExpect(status().isBadRequest());
        }
        read(branchManager, get(path).param("from", "2026-12-01").param("until", "2026-11-30"))
                .andExpect(status().isBadRequest());
        read(branchManager, get(path).param("activityType", "ACCOUNT_BRANCH_RELOCATION")).andExpect(status().isBadRequest());
        read(branchManager, get(path).param("accountId", "1-2-3-4-5")).andExpect(status().isBadRequest());
        read(branchManager, get(path).param("sort", "amount,desc")).andExpect(status().isBadRequest());
        read(branchManager, get(path).param("from", day, day)).andExpect(status().isBadRequest());
        read(branchManager, get(path).param("q", "attempt")).andExpect(status().isBadRequest());
    }

    @Test
    void detailLinksOnlyToTheBranchThatOwnsTheCurrentTransferStage() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID ownerId = customerId(owner);
        var destinationManager = actor(UserRole.MANAGER);
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(destinationManager);
        UUID moving = account(owner, AccountType.SAVINGS, source);
        account(owner, AccountType.CURRENT, destination);
        var request = branchTransfers.create(owner, moving, destination, "Synthetic relocation", key());
        String sourceDetail = customers(source) + "/" + ownerId;
        String destinationDetail = customers(destination) + "/" + ownerId;
        read(branchManager, get(sourceDetail)).andExpect(jsonPath("$.pendingRequests[0].requestId").value(request.requestId().toString()));
        read(destinationManager, get(destinationDetail)).andExpect(jsonPath("$.pendingRequests").isEmpty());
        branchTransfers.decide(branchManager, source, request.requestId(), BranchTransfers.Decision.APPROVE, null, key());
        read(branchManager, get(sourceDetail)).andExpect(jsonPath("$.pendingRequests").isEmpty());
        read(destinationManager, get(destinationDetail)).andExpect(jsonPath("$.pendingRequests[0].status")
                        .value("PENDING_DESTINATION_BRANCH_APPROVAL"))
                .andExpect(jsonPath("$.pendingRequests[0].detailPath")
                        .value("/api/v1/manager/branches/" + destination + "/branch-transfer-requests/" + request.requestId()));
        branchTransfers.decide(destinationManager, destination, request.requestId(), BranchTransfers.Decision.APPROVE, null, key());
        read(destinationManager, get(destinationDetail)).andExpect(jsonPath("$.pendingRequests").isEmpty());
    }

    @Test
    void closedAccountsRemainOnlyInActivityAndFreshRequestsObserveRevocation() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID ownerId = customerId(owner);
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(branchManager);
        UUID savings = account(owner, AccountType.SAVINGS, destination);
        UUID current = account(owner, AccountType.CURRENT, source);
        configureTransfers();
        transfer(owner, current, savings, "20.00");
        jdbc.sql("""
                UPDATE account SET status = 'CLOSURE_COOLING', closure_cooling_ends_at = clock_timestamp()
                WHERE id = :id
                """).param("id", current).update();
        read(branchManager, get(customers(source)).param("q", login(owner))).andExpect(jsonPath("$.totalElements").value(0));
        jdbc.sql("UPDATE account SET status = 'CLOSED', closed_at = updated_at, closure_cooling_ends_at = NULL WHERE id = :id").param("id", current).update();
        read(branchManager, get(customers(source) + "/" + ownerId)).andExpect(status().isNotFound());
        read(branchManager, get(customers(source) + "/" + ownerId + "/accounts")).andExpect(status().isNotFound());
        read(branchManager, get(activity(source)).param("accountId", current.toString()))
                .andExpect(jsonPath("$.totalElements").value(2));

        var successor = actor(UserRole.MANAGER);
        jdbc.sql("UPDATE bank_configuration SET manager_deactivation_grace_days = 15 WHERE id = 1").update();
        replacement.replace(admin, source, successor.employeeId(), "Synthetic staffing change");
        read(branchManager, get(customers(source))).andExpect(status().isForbidden());
        read(branchManager, get(activity(source))).andExpect(status().isForbidden());
        read(branchManager, get(customers(destination))).andExpect(status().isOk());
        read(successor, get(activity(source))).andExpect(jsonPath("$.totalElements").value(2));
        UUID empty = createBranchFor(successor);
        read(successor, get(customers(empty))).andExpect(status().isOk());
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.sql("UPDATE branch_manager_assignment SET status = 'ENDED', ended_at = assigned_at WHERE branch_id = :id")
                    .param("id", empty).update();
            jdbc.sql("UPDATE branch SET status = 'CLOSED', current_manager_id = NULL WHERE id = :id").param("id", empty).update();
        });
        read(successor, get(customers(empty))).andExpect(status().isForbidden());
        read(successor, get(activity(empty))).andExpect(status().isForbidden());
    }

    @Test
    void dashboardReusesGlobalQueueOrderAndBranchMovementsAndReturnsSeparatePositions() throws Exception {
        UUID source = createBranchFor(branchManager);
        var other = actor(UserRole.MANAGER);
        UUID destination = createBranchFor(other);
        String prefix = "/api/v1/manager/branches/" + source;
        var empty = read(branchManager, get(prefix + "/dashboard")).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.branch.branchId").value(source.toString()))
                .andExpect(jsonPath("$.asOf").isString()).andExpect(jsonPath("$.financialPosition.branchFunds").value(5.0))
                .andExpect(jsonPath("$.financialPosition.customerDepositPosition").value(0.0))
                .andExpect(jsonPath("$.workQueue").isEmpty()).andExpect(jsonPath("$.totalPending").value(0));
        empty.andExpect(jsonPath("$.recentMovements[0].movementType").value("BRANCH_INITIAL_FUNDING"));
        var closingOwner = actor(UserRole.CUSTOMER);
        UUID closingAccount = zeroBalanceAccount(closingOwner);
        relocate(closingAccount, branch, source);
        jdbc.sql("UPDATE bank_configuration SET account_closure_request_validity_hours = 72 WHERE id = 1").update();
        var closure = closures.create(closingOwner, closingAccount, "Synthetic closure", key());
        var submitted = new ArrayList<UUID>();
        for (int index = 0; index < 5; index++) {
            var customer = actor(UserRole.CUSTOMER);
            UUID account = account(customer, AccountType.SAVINGS, source);
            submitted.add(branchTransfers.create(customer, account, destination, "Synthetic move", key()).requestId());
        }
        var queue = json.readTree(read(branchManager, get(prefix + "/work-queue").param("pageSize", "3"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(6))
                .andExpect(jsonPath("$.totalPages").value(2)).andExpect(jsonPath("$.countsByType.BRANCH_TRANSFER").value(5))
                .andExpect(jsonPath("$.items[0].requestId").value(closure.requestId().toString()))
                .andExpect(jsonPath("$.items[1].requestId").value(submitted.getFirst().toString()))
                .andReturn().getResponse().getContentAsString());
        read(branchManager, get(prefix + "/work-queue").param("page", "1").param("pageSize", "3"))
                .andExpect(jsonPath("$.items.length()").value(3))
                .andExpect(jsonPath("$.items[0].requestId").value(submitted.get(2).toString()));
        var board = json.readTree(read(branchManager, get(prefix + "/dashboard"))
                .andExpect(jsonPath("$.totalPending").value(6)).andExpect(jsonPath("$.workQueue.length()").value(3))
                .andExpect(jsonPath("$.financialPosition.branchFunds").value(5.0))
                .andExpect(jsonPath("$.financialPosition.customerDepositPosition").value(100.0))
                .andReturn().getResponse().getContentAsString());
        assertThat(board.path("countsByType")).isEqualTo(queue.path("countsByType"));
        assertThat(board.path("workQueue")).isEqualTo(queue.path("items"));
        var movements = json.readTree(read(branchManager, get(prefix + "/financial-movements").param("pageSize", "5"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(board.path("recentMovements")).isEqualTo(movements.path("items"));
        var position = json.readTree(read(branchManager, get(prefix + "/financial-position"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(board.path("financialPosition")).isEqualTo(position);
        read(branchManager, get(prefix + "/work-queue").param("type", "LOAN_APPLICATION"))
                .andExpect(jsonPath("$.items").isEmpty()).andExpect(jsonPath("$.totalElements").value(0))
                .andExpect(jsonPath("$.totalPending").value(6));
        read(branchManager, get(prefix + "/work-queue").param("type", "BRANCH_TRANSFER").param("page", "1").param("pageSize", "3"))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].requestId").value(submitted.get(3).toString()));

        branchTransfers.decide(branchManager, source, submitted.getFirst(), BranchTransfers.Decision.APPROVE, null, key());
        jdbc.sql("UPDATE bank_configuration SET manager_deactivation_grace_days = 15 WHERE id = 1").update();
        replacement.replace(admin, destination, branchManager.employeeId(), "Synthetic assignment change");
        read(branchManager, get(prefix + "/work-queue")).andExpect(jsonPath("$.totalElements").value(5));
        String destinationQueue = "/api/v1/manager/branches/" + destination + "/work-queue";
        read(other, get(destinationQueue)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        read(branchManager, get(destinationQueue)).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].status").value("PENDING_DESTINATION_BRANCH_APPROVAL"))
                .andExpect(jsonPath("$.items[0].detailPath").value("/api/v1/manager/branches/" + destination
                        + "/branch-transfer-requests/" + submitted.getFirst()));
        branchTransfers.decide(branchManager, destination, submitted.getFirst(), BranchTransfers.Decision.REJECT, "Synthetic rejection", key());
        read(branchManager, get(destinationQueue)).andExpect(jsonPath("$.totalElements").value(0));
    }

    @Test
    void dashboardRoutesEnforceScopeMethodOriginAndStrictInputs() throws Exception {
        String prefix = "/api/v1/manager/branches/" + branch;
        var unassigned = actor(UserRole.MANAGER);
        var customer = actor(UserRole.CUSTOMER);
        for (String route : new String[]{"/work-queue", "/financial-position", "/dashboard"}) {
            var path = prefix + route;
            http.perform(get(path)).andExpect(status().isUnauthorized());
            read(admin, get(path)).andExpect(status().isForbidden());
            read(customer, get(path)).andExpect(status().isForbidden());
            read(unassigned, get(path)).andExpect(status().isForbidden());
            read(branchManager, post(path)).andExpect(status().isForbidden());
            read(branchManager, get(path + "/extra")).andExpect(status().isForbidden());
            read(branchManager, get(path).header(HttpHeaders.ORIGIN, "https://outside.example.test")).andExpect(status().isForbidden());
            read(branchManager, get(path).param("unexpected", "1")).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        read(branchManager, get(prefix + "/work-queue").param("page", "1001")).andExpect(status().isBadRequest());
        read(branchManager, get(prefix + "/work-queue").param("type", "ADMIN_FUNDING")).andExpect(status().isBadRequest());
        read(branchManager, get(prefix + "/work-queue").param("type", "LOAN_APPLICATION", "PROFILE_CHANGE"))
                .andExpect(status().isBadRequest());
    }

    private void configureTransfers() {
        jdbc.sql("""
                UPDATE bank_configuration SET transfer_minimum = 0.01, transfer_maximum = 100,
                    transfer_daily_maximum = 100, transfer_otp_threshold = 50 WHERE id = 1
                """).update();
    }

    private String transfer(Actor owner, UUID from, UUID to, String amount) {
        return transfers.execute(owner, from, to, Method.OWN_ACCOUNT, new BigDecimal(amount), "Synthetic transfer", key())
                .transactionReference();
    }

    private static String activity(UUID branch) {
        return "/api/v1/manager/branches/" + branch + "/customer-activity";
    }

    private UUID customerId(Actor actor) {
        return jdbc.sql("SELECT id FROM customer WHERE user_account_id = :owner")
                .param("owner", actor.userId()).query(UUID.class).single();
    }

    private String login(Actor actor) {
        return jdbc.sql("SELECT login_id FROM user_account WHERE id = :owner")
                .param("owner", actor.userId()).query(String.class).single();
    }

    private ResultActions read(Actor actor, MockHttpServletRequestBuilder request) throws Exception {
        String bearer = tokens.issueAccessToken(actor.userId(), UserRole.valueOf(actor.role())).tokenValue();
        return http.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer));
    }

    private static String customers(UUID branch) {
        return "/api/v1/manager/branches/" + branch + "/customers";
    }

    private static String signingKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
