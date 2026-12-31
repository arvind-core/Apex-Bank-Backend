package com.apexbank.modules.account.api.branchtransfer;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.branchtransfer.BranchTransferExecution;
import com.apexbank.modules.account.application.branchtransfer.BranchTransferExpiry;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.account.support.OpeningReconciliation;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.finance.application.central.TransferFunds.Method;
import com.apexbank.modules.organization.application.management.ReplaceBranchManager;
import com.apexbank.shared.exception.ApexBankException;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H", "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.organization.http-enabled=true", "apexbank.account.http-enabled=true",
        "apexbank.account.opening-retention=PT1H", "apexbank.auth.jwt.enabled=true", "apexbank.upi.bank-suffix=transfer.test"
})
@Import({TestcontainersConfiguration.class, BranchTransferHttpIntegrationTest.Time.class})
@ActiveProfiles("test")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BranchTransferHttpIntegrationTest extends DebitCardFixtures {
    private static final String REQUESTS = "/api/v1/branch-transfer-requests";
    private static final String CLOSURES = "/api/v1/account-closure-requests";
    private static final Instant NOW = Instant.parse("2028-01-01T20:00:00Z");

    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired private MockMvc mvc;
    @Autowired private DataSource dataSource;
    @Autowired private PostgreSQLContainer postgres;
    @Autowired private JsonMapper json;
    @Autowired private MutableClock clock;
    @Autowired private BranchTransferExpiry expiry;
    @Autowired private BranchTransferExecution execution;
    @Autowired private ExecuteAccountTransfer financialTransfers;
    @Autowired private ReplaceBranchManager managers;
    @MockitoSpyBean private AuditRecorder audit;
    private Actor destinationManager;
    private UUID destination;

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
    void prepare() {
        clock.instant.set(NOW);
        destinationManager = actor(UserRole.MANAGER);
        destination = createBranchFor(destinationManager);
        jdbc.sql("""
                UPDATE bank_configuration SET account_closure_request_validity_hours = 24,
                    manager_deactivation_grace_days = 30 WHERE id = 1
                """).update();
    }

    @Test
    void approvesInOrderAndExposesOnlyLiveWorkAndSafeCommittedReceipts() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        var stranger = actor(UserRole.CUSTOMER);
        UUID account = account(customer, AccountType.SAVINGS);
        String submissionKey = key();
        var created = create(customer, account, submissionKey);
        String id = created.path("requestId").asString();
        assertThat(created.path("validTill").asString()).isEqualTo(NOW.plus(Duration.ofDays(14)).toString());
        assertThat(create(customer, account, submissionKey)).isEqualTo(created);
        mvc.perform(send(customer, REQUESTS, submissionKey, submission(account, destination, "Different reason")))
                .andExpect(status().isConflict());
        mvc.perform(get(REQUESTS + "/" + id).with(as(stranger))).andExpect(status().isNotFound());
        mvc.perform(get(REQUESTS).with(as(stranger)).param("accountId", account.toString())).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get(REQUESTS).with(as(customer)).param("pageSize", "101")).andExpect(status().isBadRequest());
        mvc.perform(get(REQUESTS).with(as(admin))).andExpect(status().isForbidden());
        mvc.perform(get(queue(branch)).with(as(destinationManager))).andExpect(status().isForbidden());
        mvc.perform(get(queue(destination)).with(as(destinationManager))).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(decision(destinationManager, destination, id, "APPROVE", null, key())).andExpect(status().isNotFound());

        String approvalKey = key();
        var sourceDecision = result(decision(branchManager, branch, id, "APPROVE", "Internal approval", approvalKey), 200);
        assertThat(sourceDecision.path("status").asString()).isEqualTo("PENDING_DESTINATION_BRANCH_APPROVAL");
        assertThat(sourceDecision.has("sourceReviewReason")).isFalse();
        mvc.perform(get(queue(branch) + "/" + id).with(as(branchManager))).andExpect(status().isNotFound());
        mvc.perform(get(queue(destination) + "/" + id).with(as(destinationManager))).andExpect(status().isOk());
        var scheduled = result(decision(destinationManager, destination, id, "APPROVE", null, key()), 200);
        assertThat(scheduled.path("status").asString()).isEqualTo("SCHEDULED");
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.BRANCH_TRANSFER_DECIDED, UUID.fromString(id),
                customer.userId(), customer.userId());
        assertThat(scheduled.path("scheduledAt").asString()).isEqualTo("2028-01-01T20:30:00Z");
        assertThat(scheduled.path("cancellationAllowed").asBoolean()).isFalse();
        assertThat(result(decision(branchManager, branch, id, "APPROVE", "Internal approval", approvalKey), 200))
                .isEqualTo(sourceDecision);
        assertThat(create(customer, account, submissionKey)).isEqualTo(created);
        mvc.perform(delete(REQUESTS + "/" + id).with(as(customer))).andExpect(status().isConflict());
        clock.instant.set(NOW.plus(Duration.ofDays(14)));
        expiry.removeExpiredBatch();
        mvc.perform(get(REQUESTS + "/" + id).with(as(customer))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SCHEDULED"));
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM branch_transfer_request WHERE id = CAST(:id AS uuid)")
                .param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.sql("SELECT branch_id FROM account WHERE id = :id").param("id", account)
                .query(UUID.class).single()).isEqualTo(branch);
    }

    @Test
    void keepsAnEarlierDecisionThroughManagerReplacementAndRejectsSameReviewer() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID account = account(customer, AccountType.SAVINGS);
        var shared = createBranchFor(branchManager);
        mvc.perform(send(customer, REQUESTS, key(), submission(account, shared, null))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BRANCH_TRANSFER_SHARED_MANAGER"));
        String id = create(customer, account, key()).path("requestId").asString();
        String sourceKey = key();
        result(decision(branchManager, branch, id, "APPROVE", null, sourceKey), 200);
        replace(destination, branchManager);
        mvc.perform(decision(destinationManager, destination, id, "APPROVE", null, key())).andExpect(status().isForbidden());
        mvc.perform(decision(branchManager, destination, id, "APPROVE", null, key())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BRANCH_TRANSFER_SHARED_MANAGER"));

        var replacementSource = actor(UserRole.MANAGER);
        replace(branch, replacementSource);
        try {
            mvc.perform(decision(branchManager, branch, id, "APPROVE", null, sourceKey)).andExpect(status().isForbidden());
            var replacementDestination = actor(UserRole.MANAGER);
            replace(destination, replacementDestination);
            mvc.perform(decision(replacementDestination, destination, id, "REJECT", null, key()))
                    .andExpect(status().isBadRequest());
            result(decision(replacementDestination, destination, id, "REJECT", "Destination unavailable", key()), 200);
            mvc.perform(get(REQUESTS + "/" + id).with(as(customer))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.sourceApprovedAt").value(NOW.toString()))
                    .andExpect(jsonPath("$.outcome").value("DESTINATION_REJECTED"))
                    .andExpect(jsonPath("$.rejectionReason").value("Destination unavailable"));
        } finally {
            replace(branch, branchManager);
        }
    }

    @Test
    void releasesExpiredPendingRowsAndFreezesPreviouslySubmittedValidity() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID account = account(customer, AccountType.SAVINGS);
        String id = create(customer, account, key()).path("requestId").asString();
        var otherAccount = account(customer, AccountType.CURRENT);
        String other = create(customer, otherAccount, key()).path("requestId").asString();
        String path = "/api/v1/admin/configuration/settings/branchTransferValidityPolicy";
        long version = result(get(path).with(as(admin)), 200).path("version").asLong();
        setValidity(path, version, 90, 200);
        try {
            clock.instant.set(NOW.plus(Duration.ofDays(14)));
            mvc.perform(decision(branchManager, branch, id, "APPROVE", null, key())).andExpect(status().isConflict());
            mvc.perform(get(REQUESTS + "/" + other).with(as(customer))).andExpect(status().isNotFound());
            assertThat(expiry.removeExpiredBatch()).isGreaterThanOrEqualTo(2);
            assertThat(jdbc.sql("SELECT count(*) FROM branch_transfer_request WHERE id IN (CAST(:first AS uuid), CAST(:second AS uuid))")
                    .param("first", id).param("second", other).query(Integer.class).single()).isZero();
            var reapplication = create(customer, account, key());
            assertThat(reapplication.path("requestId").asString()).isNotEqualTo(id);
            assertThat(reapplication.path("validTill").asString())
                    .isEqualTo(clock.instant().plus(Duration.ofDays(90)).toString());
            setValidity(path, version + 1, 91, 422);
        } finally {
            setValidity(path, version + 1, 14, 200);
        }
    }

    @Test
    void closureAndDuplicateSubmissionSerializeAndCancellationRacesFinalApproval() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID account = zeroBalanceAccount(customer);
        String closure = "{\"accountId\":\"" + account + "\"}";
        assertThat(race(() -> code(send(customer, REQUESTS, key(), submission(account, destination, null))),
                () -> code(send(customer, CLOSURES, key(), closure)))).containsExactlyInAnyOrder(201, 409);
        if (jdbc.sql("SELECT EXISTS (SELECT FROM account_closure_request WHERE account_id = :id)")
                .param("id", account).query(Boolean.class).single()) {
            UUID old = jdbc.sql("SELECT id FROM account_closure_request WHERE account_id = :id")
                    .param("id", account).query(UUID.class).single();
            mvc.perform(delete(CLOSURES + "/" + old).with(as(customer))).andExpect(status().isNoContent());
        } else {
            UUID old = jdbc.sql("SELECT id FROM branch_transfer_request WHERE account_id = :id")
                    .param("id", account).query(UUID.class).single();
            mvc.perform(delete(REQUESTS + "/" + old).with(as(customer))).andExpect(status().isNoContent());
        }
        assertThat(race(() -> code(send(customer, REQUESTS, key(), submission(account, destination, null))),
                () -> code(send(customer, REQUESTS, key(), submission(account, destination, null)))))
                .containsExactlyInAnyOrder(201, 409);
        String id = jdbc.sql("SELECT id FROM branch_transfer_request WHERE account_id = :id AND status = 'PENDING_CURRENT_BRANCH_APPROVAL'")
                .param("id", account).query(UUID.class).single().toString();
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO branch_transfer_request (id, account_id, customer_id, source_branch_id, destination_branch_id,
                    validity_policy_version, status, created_at, valid_till)
                SELECT gen_random_uuid(), account_id, customer_id, source_branch_id, destination_branch_id,
                    validity_policy_version, status, created_at, valid_till FROM branch_transfer_request WHERE id = CAST(:id AS uuid)
                """).param("id", id).update()).isInstanceOf(DataIntegrityViolationException.class);
        result(decision(branchManager, branch, id, "APPROVE", null, key()), 200);
        var race = race(() -> code(delete(REQUESTS + "/" + id).with(as(customer))),
                () -> code(decision(destinationManager, destination, id, "APPROVE", null, key())));
        assertThat(List.of(List.of(204, 404), List.of(409, 200))).contains(race);
    }

    @Test
    void auditFailureRollsBackApprovalAndItsIdempotencyReceipt() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        String id = create(customer, account(customer, AccountType.SAVINGS), key()).path("requestId").asString();
        var target = (AuditRecorder) AopTestUtils.getUltimateTargetObject(audit);
        doThrow(new IllegalStateException("Injected branch transfer audit failure")).doCallRealMethod().when(target)
                .recordActorOutcome(eq(branchManager.userId()), eq("MANAGER"), eq(branch),
                        eq("BRANCH_TRANSFER_SOURCE_APPROVED"), eq("BRANCH_TRANSFER_REQUEST"), anyString(), any());
        String key = key();
        mvc.perform(decision(branchManager, branch, id, "APPROVE", null, key)).andExpect(status().isInternalServerError());
        mvc.perform(get(queue(branch) + "/" + id).with(as(branchManager))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING_CURRENT_BRANCH_APPROVAL"));
        mvc.perform(decision(branchManager, branch, id, "APPROVE", null, key)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING_DESTINATION_BRANCH_APPROVAL"));
    }

    @Test
    void decommissionPreservesAnApprovedTransferAndBlocksNewTransfersAtItsSource() throws Exception {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = account(owner, AccountType.SAVINGS);
        String transfer = create(owner, account, key()).path("requestId").asString();
        result(decision(branchManager, branch, transfer, "APPROVE", null, key()), 200);
        var approved = result(decision(destinationManager, destination, transfer, "APPROVE", null, key()), 200);
        UUID otherBranch = createBranchFor(actor(UserRole.MANAGER));
        String body = "{\"destinationBranchId\":\"%s\",\"reason\":\"Consolidation\"}".formatted(otherBranch);
        String route = "/api/v1/admin/branches/%s/decommission";
        for (UUID end : List.of(branch, destination)) {
            mvc.perform(send(admin, route.formatted(end), key(), body)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("BRANCH_TRANSFER_PENDING"));
        }

        Instant slot = Instant.parse(approved.path("scheduledAt").asString());
        clock.instant.set(slot);
        execution.process(slot, () -> 50_000);
        assertThat(currentBranch(account)).isEqualTo(destination);
        result(send(admin, route.formatted(destination), key(), body), 202);
        mvc.perform(send(owner, REQUESTS, key(), submission(account, branch, "Return")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BRANCH_DECOMMISSION_CONFLICT"));
    }

    @Test
    void respectsTheWindowAndRestartsFromTheDurableSlotAfterMissedAndDuplicateDelivery() throws Exception {
        clock.instant.set(NOW.plus(Duration.ofDays(1)));
        var customer = actor(UserRole.CUSTOMER);
        UUID account = account(customer, AccountType.SAVINGS);
        String id = create(customer, account, key()).path("requestId").asString();
        result(decision(branchManager, branch, id, "APPROVE", null, key()), 200);
        var approved = result(decision(destinationManager, destination, id, "APPROVE", null, key()), 200);
        Instant slot = Instant.parse(approved.path("scheduledAt").asString());
        clock.instant.set(slot.minusNanos(1_000));
        execution.process(slot, () -> 50_000);
        assertThat(currentBranch(account)).isEqualTo(branch);
        clock.instant.set(slot.plus(Duration.ofHours(2)));
        execution.process(slot, () -> 50_000);
        var deferred = result(get(REQUESTS + "/" + id).with(as(customer)), 200);
        Instant next = slot.plus(Duration.ofDays(1));
        assertThat(deferred.path("scheduledAt").asString()).isEqualTo(next.toString());
        assertThat(deferred.path("status").asString()).isEqualTo("SCHEDULED");
        assertThat(currentBranch(account)).isEqualTo(branch);
        clock.instant.set(next);
        execution.process(slot, () -> 50_000);
        assertThat(currentBranch(account)).isEqualTo(branch);
        execution.process(next, () -> 50_000);
        execution.process(next, () -> 50_000);
        assertThat(currentBranch(account)).isEqualTo(destination);
        mvc.perform(get(REQUESTS + "/" + id).with(as(customer))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.resolvedAt").value(next.toString()));
        assertThat(jdbc.sql("SELECT count(*) FROM account_branch_relocation WHERE request_id = CAST(:id AS uuid)")
                .param("id", id).query(Integer.class).single()).isOne();
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.BRANCH_TRANSFER_COMPLETED, UUID.fromString(id), customer.userId());
    }

    @Test
    void repairedWakeDefersAnOldSlotAndMovesOnlyDuringTheNewSlot() throws Exception {
        var customer = actor(UserRole.CUSTOMER);
        UUID account = account(customer, AccountType.SAVINGS);
        String id = create(customer, account, key()).path("requestId").asString();
        result(decision(branchManager, branch, id, "APPROVE", null, key()), 200);
        var approved = result(decision(destinationManager, destination, id, "APPROVE", null, key()), 200);
        Instant original = Instant.parse(approved.path("scheduledAt").asString());
        clock.instant.set(original.plus(Duration.ofHours(27)));
        execution.process(original, () -> 50_000);
        assertThat(currentBranch(account)).isEqualTo(branch);
        assertThat(result(get(REQUESTS + "/" + id).with(as(customer)), 200).path("scheduledAt").asString())
                .isEqualTo(original.toString());

        try (var queue = WakeFixture.forExistingWork(transactions, jdbc, clock,
                (job, slot) -> execution.processWake(slot, () -> 120_000), "BRANCH_TRANSFER_EXECUTION")) {
            assertThat(queue.repair("BRANCH_TRANSFER_EXECUTION")).isTrue();
            var old = queue.messages.getFirst();
            queue.drain(clock.instant());
            queue.deliver(old, 150_000);
            var deferred = result(get(REQUESTS + "/" + id).with(as(customer)), 200);
            Instant next = original.plus(Duration.ofDays(2));
            assertThat(deferred.path("scheduledAt").asString()).isEqualTo(next.toString());
            assertThat(currentBranch(account)).isEqualTo(branch);
            clock.instant.set(next);
            queue.drain(next);
        }
        assertThat(currentBranch(account)).isEqualTo(destination);
        assertThat(jdbc.sql("SELECT count(*) FROM account_branch_relocation WHERE request_id=CAST(:id AS uuid)")
                .param("id", id).query(Integer.class).single()).isOne();
    }

    @Test
    void keepsTheDueInstructionAfterRollbackAndExposesPermanentFailureForReapplication() throws Exception {
        clock.instant.set(NOW.plus(Duration.ofDays(5)));
        var customer = actor(UserRole.CUSTOMER);
        UUID account = account(customer, AccountType.SAVINGS);
        String id = create(customer, account, key()).path("requestId").asString();
        result(decision(branchManager, branch, id, "APPROVE", null, key()), 200);
        Instant slot = Instant.parse(result(decision(destinationManager, destination, id, "APPROVE", null, key()), 200)
                .path("scheduledAt").asString());
        clock.instant.set(slot);
        var target = (AuditRecorder) AopTestUtils.getUltimateTargetObject(audit);
        doThrow(new IllegalStateException("Injected relocation interruption")).doCallRealMethod().when(target)
                .recordSystemEvent(eq("ACCOUNT_BRANCH_RELOCATED"), eq("ACCOUNT_BRANCH_RELOCATION"), anyString());
        assertThatThrownBy(() -> execution.process(slot, () -> 50_000)).hasMessage("Injected relocation interruption");
        assertThat(currentBranch(account)).isEqualTo(branch);
        mvc.perform(get(REQUESTS + "/" + id).with(as(customer))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SCHEDULED"));
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        UUID request = UUID.fromString(id);
        NotificationAssertions.expect(jdbc, NotificationType.BRANCH_TRANSFER_FAILED, request);
        NotificationAssertions.expect(jdbc, NotificationType.BRANCH_TRANSFER_COMPLETED, request);
        jdbc.sql("""
                UPDATE account SET status = 'SUSPENDED', suspended_until = greatest(created_at, :slot) + interval '1 day'
                WHERE id = :id
                """).param("slot", slot.atOffset(ZoneOffset.UTC)).param("id", account).update();
        execution.process(slot, () -> 50_000);
        mvc.perform(get(REQUESTS + "/" + id).with(as(customer))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED")).andExpect(jsonPath("$.outcome").value("INELIGIBLE"));
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expectAuditEmail(jdbc, "BRANCH_TRANSFER_FAILED_INELIGIBLE",
                NotificationType.BRANCH_TRANSFER_FAILED, request, customer.userId());
        execution.process(slot, () -> 50_000);
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expectAuditEmail(jdbc, "BRANCH_TRANSFER_FAILED_INELIGIBLE",
                NotificationType.BRANCH_TRANSFER_FAILED, request, customer.userId());
        assertThat(currentBranch(account)).isEqualTo(branch);
        jdbc.sql("UPDATE account SET status = 'ACTIVE', suspended_until = NULL WHERE id = :id").param("id", account).update();
        assertThat(create(customer, account, key()).path("requestId").asString()).isNotEqualTo(id);
    }

    @Test
    void skipsAContendedAccountAndCompletesOppositeMovesWithoutDuplicatedPostings() throws Exception {
        clock.instant.set(NOW.plus(Duration.ofDays(9)));
        var owner = actor(UserRole.CUSTOMER);
        var other = actor(UserRole.CUSTOMER);
        UUID outbound = account(owner, AccountType.SAVINGS, branch);
        UUID inbound = account(other, AccountType.SAVINGS, destination);
        UUID remaining = account(owner, AccountType.CURRENT, branch);
        var independentOwner = actor(UserRole.CUSTOMER);
        UUID independentSource = createBranchFor(branchManager);
        UUID independentDestination = createBranchFor(destinationManager);
        UUID independent = account(independentOwner, AccountType.SAVINGS, independentSource);
        jdbc.sql("""
                UPDATE bank_configuration SET transfer_minimum = 0.01, transfer_maximum = 100,
                    transfer_daily_maximum = 100, transfer_otp_threshold = 10 WHERE id = 1
                """).update();
        String first = create(owner, outbound, key()).path("requestId").asString();
        String second = result(send(other, REQUESTS, key(), submission(inbound, branch, null)), 201).path("requestId").asString();
        result(decision(branchManager, branch, first, "APPROVE", null, key()), 200);
        result(decision(destinationManager, destination, second, "APPROVE", null, key()), 200);
        Instant slot = Instant.parse(result(decision(destinationManager, destination, first, "APPROVE", null, key()), 200)
                .path("scheduledAt").asString());
        result(decision(branchManager, branch, second, "APPROVE", null, key()), 200);
        String third = result(send(independentOwner, REQUESTS, key(), submission(independent, independentDestination, null)), 201)
                .path("requestId").asString();
        result(decision(branchManager, independentSource, third, "APPROVE", null, key()), 200);
        result(decision(destinationManager, independentDestination, third, "APPROVE", null, key()), 200);
        clock.instant.set(slot);
        var held = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var writer = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                financialTransfers.execute(owner, outbound, remaining, Method.OWN_ACCOUNT,
                        new BigDecimal("3.00"), "Simulated competing payment", key());
                held.countDown();
                try {
                    if (!released.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Account contention fixture timed out");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }));
            try {
                assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
                execution.process(slot, () -> 50_000);
                assertThat(currentBranch(outbound)).isEqualTo(branch);
                assertThat(currentBranch(inbound)).isEqualTo(destination);
                assertThat(currentBranch(independent)).isEqualTo(independentDestination);
            } finally {
                released.countDown();
            }
            writer.get(10, TimeUnit.SECONDS);
        }
        execution.process(slot, () -> 50_000);
        execution.process(slot, () -> 50_000);
        assertThat(currentBranch(outbound)).isEqualTo(destination);
        assertThat(currentBranch(inbound)).isEqualTo(branch);
        assertThat(jdbc.sql("SELECT amount FROM account_branch_relocation WHERE request_id = CAST(:id AS uuid)")
                .param("id", first).query(BigDecimal.class).single()).isEqualByComparingTo("17.00");
        assertThat(jdbc.sql("""
                SELECT count(*) FROM account_branch_relocation WHERE request_id IN (CAST(:first AS uuid), CAST(:second AS uuid))
                """).param("first", first).param("second", second).query(Integer.class).single()).isEqualTo(2);
    }

    @Test
    void transferWaitingBehindRelocationRejectsTheOldIfscAndCanRetryOnTheNewRoute() throws Exception {
        clock.instant.set(NOW.plus(Duration.ofDays(25)));
        jdbc.sql("""
                UPDATE bank_configuration SET transfer_minimum = 0.01, transfer_maximum = 100,
                    transfer_daily_maximum = 100, transfer_otp_threshold = 10, account_ifsc_fee = 0 WHERE id = 1
                """).update();
        var owner = actor(UserRole.CUSTOMER);
        var sender = actor(UserRole.CUSTOMER);
        UUID receiving = account(owner, AccountType.SAVINGS, branch);
        UUID unrelated = createBranchFor(branchManager);
        UUID source = account(sender, AccountType.SAVINGS, unrelated);
        UUID independentTarget = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS, unrelated);
        String number = jdbc.sql("SELECT account_number FROM account WHERE id = :id")
                .param("id", receiving).query(String.class).single();
        String oldIfsc = branchIfsc(branch);
        String newIfsc = branchIfsc(destination);
        String requestId = create(owner, receiving, key()).path("requestId").asString();
        result(decision(branchManager, branch, requestId, "APPROVE", null, key()), 200);
        Instant slot = Instant.parse(result(decision(destinationManager, destination, requestId,
                "APPROVE", null, key()), 200).path("scheduledAt").asString());
        clock.instant.set(slot);

        var release = new CountDownLatch(1);
        var workerPid = new CompletableFuture<Integer>();
        var recorder = (AuditRecorder) AopTestUtils.getUltimateTargetObject(audit);
        doAnswer(invocation -> {
            workerPid.complete(jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single());
            if (!release.await(4, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting to release the relocation transaction");
            }
            return invocation.callRealMethod();
        }).doCallRealMethod().when(recorder)
                .recordSystemEvent(eq("ACCOUNT_BRANCH_RELOCATED"), eq("ACCOUNT_BRANCH_RELOCATION"), anyString());

        String paymentKey = key();
        var observerData = new PGSimpleDataSource();
        observerData.setUrl(postgres.getJdbcUrl());
        observerData.setUser(postgres.getUsername());
        observerData.setPassword(postgres.getPassword());
        try (var connection = observerData.getConnection(); var pool = Executors.newFixedThreadPool(2)) {
            var observer = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            observer.sql("SET statement_timeout = '2s'").update();
            var moving = pool.submit(() -> execution.process(slot, () -> 50_000));
            try {
                int blocker = workerPid.get(8, TimeUnit.SECONDS);
                // The second pool connection is still available for an unrelated posting.
                var independent = pool.submit(() -> financialTransfers.execute(sender, source, independentTarget,
                        Method.ACCOUNT_IFSC, BigDecimal.ONE, "Unrelated synthetic transfer", key()));
                assertThat(independent.get(2, TimeUnit.SECONDS).status()).isEqualTo("SUCCESS");

                var attempted = pool.submit(() -> assertThatThrownBy(() -> financialTransfers.submit(sender,
                        source, null, null, number, oldIfsc, Method.ACCOUNT_IFSC, new BigDecimal("3.00"),
                        null, paymentKey, null, "127.0.0.1")).isInstanceOfSatisfying(ApexBankException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("DESTINATION_ACCOUNT_NOT_FOUND")));
                awaitBlockedByRelocation(observer, blocker);
                assertThat(observer.sql("SELECT branch_id FROM account WHERE id = :id")
                        .param("id", receiving).query(UUID.class).single()).isEqualTo(branch);
                release.countDown();
                attempted.get(8, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            moving.get(8, TimeUnit.SECONDS);
        }

        assertThat(currentBranch(receiving)).isEqualTo(destination);
        var paid = (ExecuteAccountTransfer.Finalized) financialTransfers.submit(sender, source, null, null,
                number, newIfsc, Method.ACCOUNT_IFSC, new BigDecimal("3.00"), null, paymentKey, null, "127.0.0.1");
        assertThat(paid.receipt().status()).isEqualTo("SUCCESS");
        assertThat(paid.receipt().destinationIfsc()).isEqualTo(newIfsc);
        assertThat(financialTransfers.submit(sender, source, null, null, number, newIfsc, Method.ACCOUNT_IFSC,
                new BigDecimal("3.00"), null, paymentKey, null, "127.0.0.1")).isEqualTo(paid);
        assertThat(jdbc.sql("SELECT balance FROM account WHERE id = :id").param("id", receiving)
                .query(BigDecimal.class).single()).isEqualByComparingTo("23.00");
        assertThat(jdbc.sql("SELECT balance FROM account WHERE id = :id").param("id", source)
                .query(BigDecimal.class).single()).isEqualByComparingTo("16.00");
        assertThat(jdbc.sql("""
                SELECT m.branch_id FROM branch_financial_movement m
                JOIN financial_transaction f ON f.id = m.financial_transaction_id
                WHERE f.transaction_reference = :reference
                """).param("reference", paid.receipt().transactionReference()).query(UUID.class).list())
                .containsExactlyInAnyOrder(unrelated, destination);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_log
                WHERE entity_id = :id AND action = 'BRANCH_TRANSFER_COMPLETED'
                """).param("id", requestId).query(Long.class).single()).isOne();
        new OpeningReconciliation(jdbc).verifyTransfers();
    }

    private String branchIfsc(UUID branchId) {
        return jdbc.sql("SELECT ifsc FROM branch WHERE id = :id").param("id", branchId).query(String.class).single();
    }

    private static void awaitBlockedByRelocation(JdbcClient observer, int blocker) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (observer.sql("""
                    SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND :blocker = ANY(pg_blocking_pids(pid)))
                    """).param("blocker", blocker).query(Boolean.class).single()) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(15));
        }
        throw new AssertionError("PostgreSQL did not report a transfer waiting behind relocation");
    }

    private UUID currentBranch(UUID account) {
        return jdbc.sql("SELECT branch_id FROM account WHERE id = :id").param("id", account).query(UUID.class).single();
    }

    @Test
    void upgradesPopulatedV66WithoutChangingPriorPolicyHistory() {
        String schema = "transfer_upgrade_" + key().replace("-", "");
        var configuration = Flyway.configure().dataSource(dataSource).schemas(schema);
        configuration.target("66").load().migrate();
        jdbc.sql("""
                INSERT INTO %s.bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, initial_branch_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 345.67, now(), now())
                """.formatted(schema)).update();
        String history = "SELECT value::text FROM " + schema + ".configuration_history WHERE setting_key = 'loanValidityPolicy'";
        String prior = jdbc.sql(history).query(String.class).single();

        configuration.target("67").load().migrate();
        assertThat(jdbc.sql(history).query(String.class).single()).isEqualTo(prior);
        assertThat(jdbc.sql("""
                SELECT initial_branch_funding = 345.67 AND branch_transfer_validity_policy->>'validityDays' = '14'
                FROM %s.bank_configuration WHERE id = 1
                """.formatted(schema)).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".branch_transfer_request").query(Integer.class).single()).isZero();
        assertThatThrownBy(() -> jdbc.sql("UPDATE " + schema + ".bank_configuration"
                + " SET branch_transfer_validity_policy = '{\"validityDays\":0}'").update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private void replace(UUID branchId, Actor manager) {
        managers.replace(admin, branchId, manager.employeeId(), "Simulated reassignment");
    }

    private void setValidity(String path, long version, int days, int expected) throws Exception {
        result(patch(path).with(as(admin)).contentType("application/json").header("Idempotency-Key", key())
                .content("""
                        {"expectedVersion":%d,"reason":"Simulation policy test","value":{"validityDays":%d}}
                        """.formatted(version, days)), expected);
    }

    private JsonNode create(Actor customer, UUID account, String key) throws Exception {
        return result(send(customer, REQUESTS, key, submission(account, destination, "Move account")), 201);
    }

    private String submission(UUID account, UUID target, String reason) {
        return json.createObjectNode().put("accountId", account.toString()).put("destinationBranchId", target.toString())
                .put("reason", reason).toString();
    }

    private MockHttpServletRequestBuilder decision(Actor actor, UUID branch, String id, String decision, String reason, String key) {
        return send(actor, queue(branch) + "/" + id + "/decision", key,
                json.createObjectNode().put("decision", decision).put("reason", reason).toString());
    }

    private JsonNode result(MockHttpServletRequestBuilder request, int expected) throws Exception {
        return json.readTree(mvc.perform(request).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString());
    }

    private int code(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse().getStatus();
    }

    private List<Integer> race(Callable<Integer> first, Callable<Integer> second) throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var replies = Stream.of(first, second).map(task -> pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return task.call();
            })).toList();
            return List.of(replies.getFirst().get(15, TimeUnit.SECONDS), replies.getLast().get(15, TimeUnit.SECONDS));
        }
    }

    private static String queue(UUID branch) {
        return "/api/v1/manager/branches/" + branch + "/branch-transfer-requests";
    }

    private static MockHttpServletRequestBuilder send(Actor actor, String path, String key, String body) {
        return post(path).with(as(actor)).contentType("application/json").header("Idempotency-Key", key).content(body);
    }

    private static RequestPostProcessor as(Actor actor) {
        return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Time {
        @Bean @Primary MutableClock transferClock() {
            return new MutableClock();
        }
    }

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> instant = new AtomicReference<>(NOW);
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return instant.get(); }
    }
}
