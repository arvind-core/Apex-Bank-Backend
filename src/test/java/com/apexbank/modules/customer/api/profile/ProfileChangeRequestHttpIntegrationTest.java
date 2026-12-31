package com.apexbank.modules.customer.api.profile;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.customer.application.profile.ProfileChangeExpiry;
import com.apexbank.modules.organization.application.decommission.BranchDecommissionExecution;
import com.apexbank.modules.organization.application.decommission.BranchDecommissioning;
import com.apexbank.modules.organization.application.management.ReplaceBranchManager;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H", "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.customer.profile.http-enabled=true", "apexbank.organization.http-enabled=true",
        "apexbank.account.opening-retention=PT1H", "apexbank.auth.jwt.enabled=true", "apexbank.upi.bank-suffix=profile.test",
        "server.forward-headers-strategy=none"
})
@Import({TestcontainersConfiguration.class, ProfileChangeRequestHttpIntegrationTest.Time.class})
@ActiveProfiles("test")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProfileChangeRequestHttpIntegrationTest extends DebitCardFixtures {
    private static final String PATH = "/api/v1/customer-profile-change-requests";
    private static final Instant START = Instant.parse("2028-11-02T01:00:00Z");
    private static final String ADDRESS = """
            {"line1":" Flat 1 ","line2":null,"city":"Indore","state":"MP","postalCode":"452002","country":"in"}
            """;

    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired private DataSource dataSource;
    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private ProfileChangeExpiry expiry;
    @Autowired private ReplaceBranchManager managers;
    @Autowired private BranchDecommissioning decommission;
    @Autowired private BranchDecommissionExecution consolidation;
    @Autowired private MutableClock clock;
    @MockitoSpyBean private AuditRecorder audit;

    @DynamicPropertySource
    static void signingKeys(DynamicPropertyRegistry registry) {
        for (String property : List.of("apexbank.auth.jwt.access-signing-key", "apexbank.auth.jwt.refresh-signing-key")) {
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            String encoded = Base64.getEncoder().encodeToString(key);
            registry.add(property, () -> encoded);
        }
    }

    @BeforeEach
    void time() {
        clock.instant.set(START);
        jdbc.sql("UPDATE bank_configuration SET manager_deactivation_grace_days = 30 WHERE id = 1").update();
    }

    @Test
    void tracksOnlyTheOwnersRequestAndCannotReplayItsDetailsAfterCancellation() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        Actor stranger = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        String key = key();
        String body = body(branch, "{\"fullName\":\"  आशा Example  \",\"address\":" + ADDRESS + "}");
        var created = result(submit(owner, key, body), 201);
        String request = PATH + "/" + created.get("requestId").asString();
        assertThat(created.get("validTill").asString()).isEqualTo(START.plus(Duration.ofDays(14)).toString());
        assertThat(created.get("requestedChanges").get("fullName").asString()).isEqualTo("आशा Example");
        assertThat(created.get("requestedChanges").get("address").get("country").asString()).isEqualTo("IN");
        assertThat(result(submit(owner, key, body), 201)).isEqualTo(created);
        submit(owner, key, body(branch, "{\"fullName\":\"Other Name\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        mvc.perform(get(request).with(as(owner))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.originalValues").doesNotExist());
        mvc.perform(get(request).with(as(stranger))).andExpect(status().isNotFound());
        mvc.perform(delete(request).with(as(stranger))).andExpect(status().isNotFound());
        mvc.perform(get(request).with(as(branchManager))).andExpect(status().isForbidden());
        mvc.perform(delete(request).with(as(owner))).andExpect(status().isNoContent());
        submit(owner, key, body).andExpect(status().isNotFound())
                .andExpect(r -> assertThat(r.getResponse().getContentAsString()).doesNotContain("आशा", "Indore"));
        assertThat(result(submit(owner, key(), body), 201).get("requestId")).isNotEqualTo(created.get("requestId"));
        mvc.perform(get("/api/v1/customers/me").with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.fullName").value("Debit Card Customer"))
                .andExpect(jsonPath("$.address.line1").value("Fixture Address"));
    }

    @Test
    void rejectsInvalidAndProtectedFieldsAndKeepsNicknamePatchNarrow() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        for (String invalid : List.of("{}", "{\"fullName\":\"Debit Card Customer \"}", "{\"fullName\":null}",
                "{\"fullName\":17}", "{\"fullName\":\"First\",\"fullName\":\"Second\"}", "{\"fullName\":\"\\uD800\"}",
                "{\"address\":{\"line1\":\"Only one line\"}}", "{\"address\":" + ADDRESS.replace("\"in\"", "\"IND\"") + "}",
                "{\"fullName\":\"" + "x".repeat(151) + "\"}")) {
            submit(owner, key(), body(branch, invalid)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        for (String field : List.of("customerId", "role", "email", "mobileNumber", "nickname", "preferences",
                "status", "dateOfBirth", "profilePhoto", "unexpected")) {
            submit(owner, key(), body(branch, "{\"fullName\":\"Changed\",\"" + field + "\":null}"))
                    .andExpect(status().isBadRequest());
        }
        submit(owner, key(), body(branch, "{\"fullName\":\"Changed\"}") + "{}").andExpect(status().isBadRequest());
        mvc.perform(patch("/api/v1/customers/me").with(as(owner)).contentType("application/json")
                        .content("{\"nickname\":\"Alias\",\"fullName\":\"Changed\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("FIELD_NOT_EDITABLE_DIRECTLY"));
        mvc.perform(patch("/api/v1/customers/me").with(as(owner)).contentType("application/json")
                        .content("{\"nickname\":\"Alias\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value("Alias"));
        submit(owner, key(), body(branch, "{\"fullName\":\"" + "😀".repeat(75) + "\"}"))
                .andExpect(status().isCreated());
    }

    @Test
    void releasesExpiredSlotBeforeCleanupAndPurgesOnlyExpiredPendingRows() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var second = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        account(second, AccountType.SAVINGS);
        var body = body(branch, "{\"address\":" + ADDRESS + "}");
        var first = result(submit(owner, key(), body), 201);
        var untouched = result(submit(second, key(), body), 201);
        clock.instant.set(START.plus(Duration.ofDays(14)));
        mvc.perform(get(PATH + "/" + first.get("requestId").asString()).with(as(owner))).andExpect(status().isNotFound());
        var next = result(submit(owner, key(), body), 201);
        assertThat(next.get("requestId")).isNotEqualTo(first.get("requestId"));
        WakeFixture.dispatchDue(transactions, jdbc, clock, "PROFILE_CHANGE_EXPIRY", expiry::removeExpiredBatch);
        assertThat(exists(untouched.get("requestId").asString())).isFalse();
        assertThat(exists(next.get("requestId").asString())).isTrue();
    }

    @Test
    void serializesTwoBranchesAndPostgresEnforcesOnePendingRequest() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        UUID second = createBranchFor(actor(UserRole.MANAGER));
        account(owner, AccountType.CURRENT, second);
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> race(barrier, owner, branch));
            var other = pool.submit(() -> race(barrier, owner, second));
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), other.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 409);
        }
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO customer_profile_change_request
                    (id, customer_id, branch_id, validity_policy_version, proposed_changes,
                     original_values, reason, created_at, valid_till, status)
                SELECT gen_random_uuid(), r.customer_id, :branch, r.validity_policy_version, r.proposed_changes,
                       r.original_values, r.reason, r.created_at, r.valid_till, r.status
                FROM customer_profile_change_request r JOIN customer c ON c.id = r.customer_id
                WHERE c.user_account_id = :owner
                """).param("owner", owner.userId()).param("branch", second).update())
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("uk_profile_change_pending_owner");
    }

    @Test
    void rejectsUnownedOrInactiveBranchAccountsAndRollsBackAuditFailure() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID second = createBranchFor(actor(UserRole.MANAGER));
        UUID account = account(owner, AccountType.SAVINGS);
        String changes = "{\"fullName\":\"Changed Name\"}";
        submit(owner, key(), body(second, changes)).andExpect(status().isConflict());
        jdbc.sql("""
                UPDATE account SET status = 'SUSPENDED', suspended_until = greatest(created_at, updated_at) + interval '1 day'
                WHERE id = :id
                """).param("id", account).update();
        submit(owner, key(), body(branch, changes)).andExpect(status().isConflict());
        jdbc.sql("UPDATE account SET status = 'ACTIVE', suspended_until = NULL WHERE id = :id")
                .param("id", account).update();
        String retryKey = key();
        AuditRecorder target = AopTestUtils.getUltimateTargetObject(audit);
        doThrow(new IllegalStateException("Injected audit failure")).doCallRealMethod().when(target).recordActorEvent(
                eq(owner.userId()), eq("CUSTOMER"), eq(branch), eq("CUSTOMER_PROFILE_CHANGE_SUBMITTED"),
                eq("CUSTOMER_PROFILE_CHANGE_REQUEST"), anyString());
        submit(owner, retryKey, body(branch, changes)).andExpect(status().isInternalServerError());
        submit(owner, retryKey, body(branch, changes)).andExpect(status().isCreated());
    }

    @Test
    void listsSafeBranchSummariesAndAppliesOnlyTheReviewedFields() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        UUID ownerId = customerId(owner);
        UUID otherBranch = createBranchFor(actor(UserRole.MANAGER));
        String id = result(submit(owner, key(), body(branch, "{\"fullName\":\"Asha Example\",\"address\":" + ADDRESS + "}")), 201)
                .get("requestId").asString();

        mvc.perform(get(queue(branch)).with(as(branchManager)).param("customerId", ownerId.toString())
                        .param("requestType", "FULL_NAME_AND_ADDRESS").param("status", "PENDING")
                        .param("from", START.toString()).param("until", START.plusSeconds(1).toString())
                        .param("page", "0").param("pageSize", "1").param("sort", "createdAt,asc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].requestId").value(id))
                .andExpect(jsonPath("$.items[0].requestedChanges").doesNotExist())
                .andExpect(jsonPath("$.items[0].reason").doesNotExist());
        mvc.perform(get(queue(branch)).with(as(branchManager)).param("sort", "email")).andExpect(status().isBadRequest());
        mvc.perform(get(queue(branch)).with(as(branchManager)).param("pageSize", "101")).andExpect(status().isBadRequest());
        mvc.perform(get(queue(otherBranch) + "/" + id).with(as(branchManager))).andExpect(status().isForbidden());
        mvc.perform(get(queue(branch) + "/" + id).with(as(admin))).andExpect(status().isForbidden());
        mvc.perform(get(queue(branch) + "/" + id).with(as(branchManager))).andExpect(status().isOk())
                .andExpect(jsonPath("$.requestedChanges.fullName").value("Asha Example"))
                .andExpect(jsonPath("$.originalValues").doesNotExist()).andExpect(jsonPath("$.email").doesNotExist());
        review(branchManager, branch, id, "REJECT", " ", key()).andExpect(status().isBadRequest());
        review(branchManager, branch, id, "REJECT", "Invalid\nreason", key()).andExpect(status().isBadRequest());

        mvc.perform(patch("/api/v1/customers/me").with(as(owner)).contentType("application/json")
                        .content("{\"nickname\":\"Different nickname\"}")).andExpect(status().isOk());
        String email = jdbc.sql("SELECT email FROM customer WHERE id = :id").param("id", ownerId).query(String.class).single();
        long revision = jdbc.sql("SELECT auth_revision FROM user_account WHERE id = :id")
                .param("id", owner.userId()).query(Long.class).single();
        String approvalKey = key();
        JsonNode approved = result(review(branchManager, branch, id, "APPROVE", null, approvalKey), 200);
        assertThat(approved.path("status").asString()).isEqualTo("APPROVED");
        assertThat(result(review(branchManager, branch, id, "APPROVE", null, approvalKey), 200)).isEqualTo(approved);
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.PROFILE_REQUEST_DECIDED, UUID.fromString(id), owner.userId());
        review(branchManager, branch, id, "REJECT", "Different decision", approvalKey)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        mvc.perform(get("/api/v1/customers/me").with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.fullName").value("Asha Example")).andExpect(jsonPath("$.address.line1").value("Flat 1"))
                .andExpect(jsonPath("$.nickname").value("Different nickname")).andExpect(jsonPath("$.email").value(email));
        assertThat(jdbc.sql("SELECT auth_revision FROM user_account WHERE id = :id").param("id", owner.userId())
                .query(Long.class).single()).isEqualTo(revision);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :id AND action = 'CUSTOMER_PROFILE_CHANGE_APPROVED'")
                .param("id", id).query(Long.class).single()).isOne();
    }

    @Test
    void keepsRequestsWithTheirBranchWhenManagersChangeAndRejectsStaleOriginalValues() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var former = actor(UserRole.MANAGER);
        var replacement = actor(UserRole.MANAGER);
        UUID selected = createBranchFor(former);
        account(owner, AccountType.SAVINGS, selected);
        String id = result(submit(owner, key(), body(selected, "{\"fullName\":\"Requested Name\"}")), 201)
                .get("requestId").asString();
        managers.replace(admin, selected, replacement.employeeId(), "Manager rotation");
        review(former, selected, id, "APPROVE", null, key()).andExpect(status().isForbidden());
        jdbc.sql("UPDATE customer SET full_name = 'Concurrent Name' WHERE user_account_id = :owner")
                .param("owner", owner.userId()).update();
        review(replacement, selected, id, "APPROVE", null, key()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_PROFILE_CHANGE"));
        review(replacement, selected, id, "REJECT", "Please submit an updated request.", key()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        mvc.perform(get(PATH + "/" + id).with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.decisionReason").value("Please submit an updated request."));
        mvc.perform(get("/api/v1/customers/me").with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.fullName").value("Concurrent Name"));
    }

    @Test
    void rollsBackApprovedProfileAndReceiptOnAuditFailure() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        String id = result(submit(owner, key(), body(branch, "{\"fullName\":\"New Name\"}")), 201)
                .get("requestId").asString();
        AuditRecorder target = AopTestUtils.getUltimateTargetObject(audit);
        doThrow(new IllegalStateException("Injected review audit failure")).doCallRealMethod().when(target).recordActorOutcome(
                eq(branchManager.userId()), eq("MANAGER"), eq(branch), eq("CUSTOMER_PROFILE_CHANGE_APPROVED"),
                eq("CUSTOMER_PROFILE_CHANGE_REQUEST"), eq(id), any(), any(), isNull(), org.mockito.ArgumentMatchers.any());
        String retry = key();
        review(branchManager, branch, id, "APPROVE", null, retry).andExpect(status().isInternalServerError());
        mvc.perform(get(PATH + "/" + id).with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"));
        mvc.perform(get("/api/v1/customers/me").with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.fullName").value("Debit Card Customer"));
        review(branchManager, branch, id, "APPROVE", null, retry).andExpect(status().isOk());
    }

    @Test
    void serializesDecisionsWithEachOtherAndWithCustomerCancellation() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        String body = body(branch, "{\"fullName\":\"Race Name\"}");
        String id = result(submit(owner, key(), body), 201).get("requestId").asString();
        var firstRace = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var approve = pool.submit(() -> {
                firstRace.await(10, TimeUnit.SECONDS);
                return review(branchManager, branch, id, "APPROVE", null, key()).andReturn().getResponse().getStatus();
            });
            var reject = pool.submit(() -> {
                firstRace.await(10, TimeUnit.SECONDS);
                return review(branchManager, branch, id, "REJECT", "Request not verified", key()).andReturn().getResponse().getStatus();
            });
            assertThat(List.of(approve.get(15, TimeUnit.SECONDS), reject.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);

            String next = result(submit(owner, key(), body(branch, "{\"fullName\":\"Second Race Name\"}")), 201)
                    .get("requestId").asString();
            var secondRace = new CyclicBarrier(2);
            var decision = pool.submit(() -> {
                secondRace.await(10, TimeUnit.SECONDS);
                return review(branchManager, branch, next, "APPROVE", null, key()).andReturn().getResponse().getStatus();
            });
            var cancel = pool.submit(() -> {
                secondRace.await(10, TimeUnit.SECONDS);
                return mvc.perform(delete(PATH + "/" + next).with(as(owner))).andReturn().getResponse().getStatus();
            });
            assertThat(List.of(decision.get(15, TimeUnit.SECONDS), cancel.get(15, TimeUnit.SECONDS)))
                    .isIn(List.of(200, 409), List.of(404, 204));
        }
    }

    @Test
    void deniesApprovalAtTheDeadlineAndLetsCleanupRemoveTheExpiredRequest() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        account(owner, AccountType.SAVINGS);
        var submitted = result(submit(owner, key(), body(branch, "{\"fullName\":\"Expired Name\"}")), 201);
        String id = submitted.get("requestId").asString();
        clock.instant.set(Instant.parse(submitted.get("validTill").asString()));
        assertThat(exists(id)).isTrue();
        mvc.perform(get("/api/v1/manager/branches/" + branch + "/work-queue").with(as(branchManager)).param("type", "PROFILE_CHANGE"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].requestId", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem(id))));
        mvc.perform(get(queue(branch) + "/" + id).with(as(branchManager))).andExpect(status().isNotFound());
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var decide = pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return review(branchManager, branch, id, "APPROVE", null, key()).andReturn().getResponse().getStatus();
            });
            var cleanup = pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return expiry.removeExpiredBatch();
            });
            assertThat(decide.get(15, TimeUnit.SECONDS)).isIn(404, 409);
            cleanup.get(15, TimeUnit.SECONDS);
        }
        expiry.removeExpiredBatch();
        assertThat(exists(id)).isFalse();
        mvc.perform(get("/api/v1/customers/me").with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.fullName").value("Debit Card Customer"));
    }

    @Test
    void routesOnlyAfterTheLastEligibleAccountMovesAndPreservesTheDeadline() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var destinationManager = actor(UserRole.MANAGER);
        UUID destination = createBranchFor(destinationManager);
        UUID savings = account(owner, AccountType.SAVINGS);
        UUID current = account(owner, AccountType.CURRENT);
        var submitted = result(submit(owner, key(), body(branch, "{\"fullName\":\"Routing Name\"}")), 201);
        String id = submitted.get("requestId").asString();
        String localWork = "/api/v1/manager/branches/" + branch + "/work-queue";
        String destinationWork = "/api/v1/manager/branches/" + destination + "/work-queue";
        var first = moveApprovedAccount(owner, savings, branch, destination, destinationManager, clock.instant::set);
        assertThat(first.status().name()).isEqualTo("COMPLETED");
        mvc.perform(get(queue(branch) + "/" + id).with(as(branchManager))).andExpect(status().isOk());
        mvc.perform(get(queue(destination) + "/" + id).with(as(destinationManager))).andExpect(status().isNotFound());

        mvc.perform(get(localWork).with(as(branchManager)).param("type", "PROFILE_CHANGE"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].requestId", org.hamcrest.Matchers.hasItem(id)));
        mvc.perform(get(destinationWork).with(as(destinationManager)).param("type", "PROFILE_CHANGE"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        var second = moveApprovedAccount(owner, current, branch, destination, destinationManager, clock.instant::set);
        assertThat(second.status().name()).isEqualTo("COMPLETED");
        review(branchManager, branch, id, "APPROVE", null, key()).andExpect(status().isNotFound());
        mvc.perform(get(queue(destination) + "/" + id).with(as(destinationManager))).andExpect(status().isOk())
                .andExpect(jsonPath("$.validTill").value(submitted.get("validTill").asString()));
        mvc.perform(get(localWork).with(as(branchManager)).param("type", "PROFILE_CHANGE"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].requestId", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem(id))));
        mvc.perform(get(destinationWork).with(as(destinationManager)).param("type", "PROFILE_CHANGE"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].requestId").value(id))
                .andExpect(jsonPath("$.items[0].validTill").value(submitted.get("validTill").asString()));
        review(destinationManager, destination, id, "APPROVE", null, key()).andExpect(status().isOk());
        mvc.perform(get(destinationWork).with(as(destinationManager)).param("type", "PROFILE_CHANGE"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
    }

    @Test
    void consolidatesPendingReviewsBeforeClosingTheSourceBranch() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        var sourceManager = actor(UserRole.MANAGER);
        var destinationManager = actor(UserRole.MANAGER);
        UUID source = createBranchFor(sourceManager);
        UUID destination = createBranchFor(destinationManager);
        account(owner, AccountType.SAVINGS, source);
        var submitted = result(submit(owner, key(), body(source, "{\"fullName\":\"Consolidated Name\"}")), 201);
        String id = submitted.get("requestId").asString();
        var operation = decommission.schedule(admin, source, destination, "Consolidate review work", key());
        clock.instant.set(operation.scheduledAt());
        consolidation.process(operation.scheduledAt(), () -> 50_000);
        assertThat(decommission.status(admin, source, operation.operationId()).status()).isEqualTo("COMPLETED");
        mvc.perform(get(queue(source) + "/" + id).with(as(sourceManager))).andExpect(status().isForbidden());
        mvc.perform(get(PATH + "/" + id).with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.branchId").value(destination.toString()))
                .andExpect(jsonPath("$.validTill").value(submitted.get("validTill").asString()));
        review(destinationManager, destination, id, "APPROVE", null, key()).andExpect(status().isOk());
    }

    private ResultActions review(Actor manager, UUID branch, String id, String decision, String reason, String key)
            throws Exception {
        var body = json.createObjectNode().put("decision", decision);
        if (reason != null) {
            body.put("reason", reason);
        }
        return mvc.perform(post(queue(branch) + "/" + id + "/approval").with(as(manager)).header("Idempotency-Key", key)
                .contentType("application/json").content(json.writeValueAsString(body)));
    }

    private UUID customerId(Actor owner) {
        return jdbc.sql("SELECT id FROM customer WHERE user_account_id = :owner").param("owner", owner.userId())
                .query(UUID.class).single();
    }

    private static String queue(UUID branch) {
        return "/api/v1/manager/branches/" + branch + "/profile-change-requests";
    }

    @Test
    void upgradesPopulatedV74WithoutRewritingCustomerOrPolicyHistory() {
        String schema = "profile_upgrade_" + key().replace("-", "");
        var migrations = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            migrations.target("74").load().migrate();
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("SET LOCAL search_path TO " + schema).update();
                jdbc.sql("""
                        INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                            otp_consumption_seconds, otp_resend_cooldown_seconds, initial_branch_funding,
                            initial_savings_account_funding, initial_current_account_funding, created_at, updated_at)
                        VALUES (1, 6, 300, 5, 120, 30, 5, 20, 20, now(), now())
                        """).update();
                jdbc.sql("""
                        WITH owner AS (
                            INSERT INTO user_account (id, login_id, password_hash, role, status, created_at, updated_at)
                            VALUES (gen_random_uuid(), 'upgrade-customer', 'fixture-hash', 'CUSTOMER', 'ACTIVE', now(), now())
                            RETURNING id
                        )
                        INSERT INTO customer (id, user_account_id, full_name, date_of_birth, email, phone_number,
                            address_line1, city, state, postal_code, country, nickname, created_at, updated_at)
                        SELECT gen_random_uuid(), id, 'Historical Name', DATE '1999-03-02', 'upgrade@example.test',
                            '7000000123', 'Old Address', 'Indore', 'MP', '452002', 'IN', 'History', now(), now() FROM owner
                        """).update();
            });
            String customers = "SELECT to_jsonb(c)::text FROM " + schema + ".customer c";
            String previousHistory = "SELECT to_jsonb(h)::text FROM " + schema
                    + ".configuration_history h WHERE setting_key <> 'profileChangeValidityPolicy' ORDER BY version";
            String existingCustomer = jdbc.sql(customers).query(String.class).single();
            List<String> existingPolicies = jdbc.sql(previousHistory).query(String.class).list();

            var upgraded = migrations.target("75").load();
            assertThat(upgraded.migrate().migrationsExecuted).isOne();
            upgraded.validate();
            assertThat(jdbc.sql(customers).query(String.class).single()).isEqualTo(existingCustomer);
            assertThat(jdbc.sql(previousHistory).query(String.class).list()).containsExactlyElementsOf(existingPolicies);
            assertThat(jdbc.sql("SELECT profile_change_validity_policy->>'validityDays' FROM " + schema + ".bank_configuration")
                    .query(String.class).single()).isEqualTo("14");
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".customer_profile_change_request")
                    .query(Long.class).single()).isZero();
            var reviewUpgrade = migrations.target("76").load();
            assertThat(reviewUpgrade.migrate().migrationsExecuted).isOne();
            reviewUpgrade.validate();
            assertThat(jdbc.sql(customers).query(String.class).single()).isEqualTo(existingCustomer);
            assertThat(jdbc.sql(previousHistory).query(String.class).list()).containsExactlyElementsOf(existingPolicies);
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("SET LOCAL search_path TO " + schema).update();
                jdbc.sql("""
                        INSERT INTO otp_challenge (id, challenge_reference, user_account_id, purpose, target_email,
                            code_hash, status, expires_at, attempt_count, request_fingerprint, idempotency_key,
                            created_at, updated_at, last_code_issued_at)
                        SELECT gen_random_uuid(), gen_random_uuid(), id, 'CUSTOMER_PHONE_NUMBER_CHANGE', 'upgrade@example.test',
                            repeat('a',64), 'PENDING', now() + interval '1 minute', 0, repeat('b',64), repeat('c',64),
                            now(), now(), now() FROM user_account WHERE login_id = 'upgrade-customer'
                        """).update();
            });
            String proofs = "SELECT to_jsonb(c)::text FROM " + schema + ".otp_challenge c";
            String legacyProof = jdbc.sql(proofs).query(String.class).single();
            var mobileUpgrade = migrations.target("77").load();
            assertThat(mobileUpgrade.migrate().migrationsExecuted).isOne();
            mobileUpgrade.validate();
            assertThat(jdbc.sql(proofs).query(String.class).single()).isEqualTo(legacyProof);
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private int race(CyclicBarrier barrier, Actor owner, UUID selected) throws Exception {
        barrier.await(10, TimeUnit.SECONDS);
        return submit(owner, key(), body(selected, "{\"fullName\":\"Changed Name\"}")).andReturn().getResponse().getStatus();
    }

    private boolean exists(String requestId) {
        return jdbc.sql("SELECT EXISTS (SELECT FROM customer_profile_change_request WHERE id = :id)")
                .param("id", UUID.fromString(requestId)).query(Boolean.class).single();
    }

    private ResultActions submit(Actor actor, String key, String payload) throws Exception {
        return mvc.perform(post(PATH).with(as(actor)).header("Idempotency-Key", key)
                .contentType("application/json").content(payload));
    }

    private static String body(UUID branch, String changes) {
        return """
                {"branchId":"%s","changes":%s,"reason":"Simulation update"}
                """.formatted(branch, changes);
    }

    private JsonNode result(ResultActions action, int status) throws Exception {
        return json.readTree(action.andExpect(status().is(status)).andReturn().getResponse().getContentAsByteArray());
    }

    private static RequestPostProcessor as(Actor actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    @TestConfiguration
    static class Time {
        @Bean
        @Primary
        MutableClock profileClock() {
            return new MutableClock();
        }
    }

    static class MutableClock extends Clock {
        private final AtomicReference<Instant> instant = new AtomicReference<>(START);

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return instant.get();
        }
    }
}
