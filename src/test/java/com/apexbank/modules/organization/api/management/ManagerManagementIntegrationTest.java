package com.apexbank.modules.organization.api.management;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.identity.DueManagerDeactivations;
import com.apexbank.modules.auth.application.identity.ManagerIdentityService;
import com.apexbank.modules.auth.application.session.SessionSecurityStore;
import com.apexbank.modules.auth.application.session.SessionService;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.modules.organization.application.management.ManagerDeactivationReconciliation;
import com.apexbank.modules.organization.application.management.ProcessManagerDeactivation;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true", "apexbank.auth.session.enabled=true",
        "server.forward-headers-strategy=none", "apexbank.organization.http-enabled=true",
        "apexbank.organization.branch-creation-retention=PT3H",
        "apexbank.finance.central-ledger.http-enabled=true",
        "apexbank.finance.central-ledger.injection-retention=PT3H"
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, ManagerManagementIntegrationTest.TestTime.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ManagerManagementIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private static final String ADMIN = "/api/v1/admin";

    @Autowired private MockMvc http;
    @Autowired private JdbcClient jdbc;
    @Autowired private EntityManager entities;
    @Autowired private TokenOperations tokens;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JsonMapper json;
    @Autowired private AdjustableClock clock;
    @Autowired private ManagerIdentityService managers;
    @Autowired private ManagerBranchAccess branchAccess;
    @Autowired private ProcessManagerDeactivation due;
    @Autowired private DueManagerDeactivations dueSchedules;
    @Autowired private ManagerDeactivationReconciliation reconciliation;
    @Autowired private SessionService sessions;
    @MockitoBean private SessionSecurityStore sessionStore;

    @DynamicPropertySource
    static void configureTestJwt(DynamicPropertyRegistry properties) {
        String access = testKey();
        String refresh = testKey();
        properties.add("apexbank.auth.jwt.access-signing-key", () -> access);
        properties.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
    }

    @BeforeEach
    void configurePolicyAndClock() {
        clock.set(NOW);
        policy(15);
    }

    @Test
    void replacesCurrentManagerKeepsHistoryAndChangesScopeAtCommit() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var previous = identity(UserRole.MANAGER);
        var incoming = identity(UserRole.MANAGER);
        UUID branch = createBranch(admin, previous);
        UUID other = createBranch(admin, incoming);
        scope(previous, branch);
        String result = replaced(admin, branch, incoming)
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.managerId").value(incoming.employeeId().toString()))
                .andExpect(jsonPath("$.changed").value(true))
                .andReturn().getResponse().getContentAsString();
        String assignment = json.readTree(result).path("assignmentId").stringValue();
        assertThat(currentManager(branch)).isEqualTo(incoming.employeeId());
        assertThat(jdbc.sql("""
                SELECT status FROM branch_manager_assignment WHERE branch_id = :id ORDER BY status
                """).param("id", branch).query(String.class).list()).containsExactly("ACTIVE", "ENDED");
        assertThat(jdbc.sql("""
                SELECT manager_id FROM branch_manager_assignment WHERE branch_id = :id AND status = 'ENDED'
                """).param("id", branch).query(UUID.class).single()).isEqualTo(previous.employeeId());
        assertThat(manager(previous).deactivationDeadline()).isEqualTo(NOW.plus(Duration.ofDays(15)));
        assertThat(jdbc.sql("SELECT count(*) FROM employee WHERE id = :id").param("id", previous.employeeId())
                .query(Long.class).single()).isEqualTo(1);
        assertThatThrownBy(() -> scope(previous, branch)).isInstanceOfSatisfying(ApexBankException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo("ACCESS_DENIED"));
        scope(incoming, branch);
        scope(incoming, other);
        replaced(admin, branch, incoming).andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(false))
                .andExpect(jsonPath("$.assignmentId").value(assignment));
        assertThat(auditCount(branch, "BRANCH_MANAGER_REPLACED")).isEqualTo(1);
        assertThat(auditCount(previous.employeeId(), "MANAGER_DEACTIVATION_SCHEDULED")).isEqualTo(1);
    }

    @Test
    void outgoingManagerRemainsActiveWhenAnotherAssignmentSurvives() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var previous = identity(UserRole.MANAGER);
        var incoming = identity(UserRole.MANAGER);
        UUID branch = createBranch(admin, previous);
        UUID remaining = createBranch(admin, previous);
        policy(null);
        replaced(admin, branch, incoming).andExpect(status().isOk());
        assertThat(manager(previous).employeeStatus().name()).isEqualTo("ACTIVE");
        assertThat(manager(previous).deactivationScheduleId()).isNull();
        scope(previous, remaining);
    }

    @Test
    void rejectsMissingInactiveBranchesAndInvalidManagers() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var previous = identity(UserRole.MANAGER);
        var incoming = identity(UserRole.MANAGER);
        UUID branch = createBranch(admin, previous);
        replaced(admin, UUID.randomUUID(), incoming).andExpect(status().isNotFound());
        replaced(admin, branch, admin).andExpect(status().isUnprocessableContent());
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id")
                .param("id", incoming.accountId()).update();
        replaced(admin, branch, incoming).andExpect(status().isUnprocessableContent());
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.sql("""
                    UPDATE branch_manager_assignment SET status = 'ENDED', ended_at = :at
                    WHERE branch_id = :id AND status = 'ACTIVE'
                    """).param("id", branch).param("at", NOW.atOffset(ZoneOffset.UTC)).update();
            jdbc.sql("UPDATE branch SET status = 'CLOSED', current_manager_id = NULL WHERE id = :id")
                    .param("id", branch).update();
        });
        replaced(admin, branch, previous).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BRANCH_NOT_ACTIVE"));
    }

    @ParameterizedTest
    @ValueSource(ints = {15, 90})
    void schedulesExactBoundedDeadlineAndReturnsItForRepeatedRequests(int days) throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        policy(days);
        scheduled(admin, manager).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DEACTIVATION_SCHEDULED"))
                .andExpect(jsonPath("$.deactivationDeadline").value(NOW.plus(Duration.ofDays(days)).toString()));
        UUID scheduleId = manager(manager).deactivationScheduleId();
        policy(null);
        clock.set(NOW.plusSeconds(1));
        scheduled(admin, manager).andExpect(status().isOk())
                .andExpect(jsonPath("$.deactivationDeadline").value(NOW.plus(Duration.ofDays(days)).toString()));
        assertThat(manager(manager).deactivationScheduleId()).isEqualTo(scheduleId);
        assertThat(auditCount(manager.employeeId(), "MANAGER_DEACTIVATION_SCHEDULED")).isEqualTo(1);
    }

    @Test
    void rejectsSchedulingWhileAssignedAndRejectsMalformedOrUnauthorizedCommands() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var manager = identity(UserRole.MANAGER);
        UUID branch = createBranch(admin, manager);
        scheduled(admin, manager).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("MANAGER_HAS_ACTIVE_BRANCHES"));
        scheduled(manager, manager).andExpect(status().isForbidden());
        scheduled(admin, admin).andExpect(status().isNotFound());
        String path = ADMIN + "/managers/" + manager.employeeId() + "/deactivation";
        http.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\":\"SCHEDULE\",\"reason\":\"Test\"}")).andExpect(status().isUnauthorized());
        for (String body : new String[]{"{\"action\":\"SCHEDULE\",\"reason\":\" \"}",
                "{\"action\":\"ACTIVATE\",\"reason\":\"Test\"}",
                "{\"action\":\"SCHEDULE\",\"action\":\"SCHEDULE\",\"reason\":\"Test\"}",
                "{\"action\":\"SCHEDULE\",\"deadline\":\"2099-01-01\",\"reason\":\"Test\"}"}) {
            command(admin, path, body).andExpect(status().isBadRequest());
        }
        command(admin, ADMIN + "/branches/" + branch + "/manager",
                replaceBody(manager).replace("Branch staffing", " ")).andExpect(status().isBadRequest());
        jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE id = :id")
                .param("id", admin.employeeId()).update();
        scheduled(admin, manager).andExpect(status().isUnauthorized());
    }

    @Test
    void staleScheduleWithSameDeadlineCannotDeactivateAfterReassignmentAndRescheduling() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var first = identity(UserRole.MANAGER);
        var successor = identity(UserRole.MANAGER);
        scheduled(admin, first).andExpect(status().isOk());
        var original = manager(first);
        assertThat(due.process(first.employeeId(), original.deactivationScheduleId(), original.deactivationDeadline()))
                .isFalse();
        UUID branch = createBranch(admin, first);
        assertThat(manager(first).deactivationScheduleId()).isNull();
        assertThat(auditCount(first.employeeId(), "MANAGER_DEACTIVATION_CANCELLED")).isEqualTo(1);
        replaced(admin, branch, successor).andExpect(status().isOk());
        var rescheduled = manager(first);
        assertThat(rescheduled.deactivationDeadline()).isEqualTo(original.deactivationDeadline());
        assertThat(rescheduled.deactivationScheduleId()).isNotEqualTo(original.deactivationScheduleId());
        clock.set(original.deactivationDeadline());
        assertThat(due.process(first.employeeId(), original.deactivationScheduleId(), original.deactivationDeadline()))
                .isFalse();
        assertThat(due.process(first.employeeId(), rescheduled.deactivationScheduleId(), rescheduled.deactivationDeadline()))
                .isTrue();
        assertThat(due.process(first.employeeId(), rescheduled.deactivationScheduleId(), rescheduled.deactivationDeadline()))
                .isFalse();
        assertThat(auditCount(first.employeeId(), "MANAGER_DEACTIVATED")).isEqualTo(1);
        assertThat(manager(first).deactivationScheduleId()).isNull();
        assertThat(currentManager(branch)).isEqualTo(successor.employeeId());
    }

    @Test
    void replacementCancelsPendingDeactivationAndRejectsRefreshFromBeforeTheRevisionChange() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var incoming = identity(UserRole.MANAGER);
        UUID branch = createBranch(admin, identity(UserRole.MANAGER));
        scheduled(admin, incoming).andExpect(status().isOk());
        var scheduled = manager(incoming);
        long revision = revision(incoming);
        var refresh = tokens.issueRefreshToken(incoming.accountId(), revision);
        clock.set(NOW.plusSeconds(1));
        replaced(admin, branch, incoming).andExpect(status().isOk());
        assertThat(manager(incoming).employeeStatus().name()).isEqualTo("ACTIVE");
        assertThat(manager(incoming).deactivationDeadline()).isNull();
        assertThat(revision(incoming)).isGreaterThan(revision);
        assertThat(due.process(incoming.employeeId(), scheduled.deactivationScheduleId(), scheduled.deactivationDeadline()))
                .isFalse();
        when(sessionStore.claimRotation(any(), any())).thenReturn(true);
        assertThatThrownBy(() -> sessions.rotate(refresh.tokenValue(), incoming.accountId(), "127.0.0.1"))
                .isInstanceOfSatisfying(ApexBankException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("INVALID_REFRESH_TOKEN"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void dueTransitionIsAtomicAndPreservesAnExistingSecurityLock(boolean locked) throws Exception {
        var admin = identity(UserRole.ADMIN);
        var target = identity(UserRole.MANAGER);
        scheduled(admin, target).andExpect(status().isOk());
        var scheduled = manager(target);
        if (locked) {
            jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", target.accountId()).update();
        }
        long previousRevision = revision(target);
        clock.set(scheduled.deactivationDeadline());
        assertThat(due.process(target.employeeId(), scheduled.deactivationScheduleId(), scheduled.deactivationDeadline()))
                .isTrue();
        var inactive = manager(target);
        assertThat(inactive.employeeStatus().name()).isEqualTo("INACTIVE");
        assertThat(inactive.accountStatus().name()).isEqualTo(locked ? "LOCKED" : "INACTIVE");
        assertThat(inactive.deactivationDeadline()).isNull();
        assertThat(revision(target)).isEqualTo(previousRevision + (locked ? 1 : 2));
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_log WHERE entity_id = :id AND action = 'MANAGER_DEACTIVATED'
                AND actor_role IS NULL AND user_account_id IS NULL
                """).param("id", target.employeeId().toString()).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void demandWakeAppliesDueManagerDeactivationOnlyOnce() throws Exception {
        clock.set(NOW.minus(Duration.ofDays(60)));
        var admin = identity(UserRole.ADMIN);
        var target = identity(UserRole.MANAGER);
        scheduled(admin, target).andExpect(status().isOk());
        var scheduled = manager(target);
        clock.set(scheduled.deactivationDeadline());

        var worker = new ManagerDeactivationReconciliation(dueSchedules, due);
        WakeFixture.dispatchDue(transactions, jdbc, clock, "MANAGER_DEACTIVATION", worker::runDueBatch);
        assertThat(manager(target).employeeStatus().name()).isEqualTo("INACTIVE");
        assertThat(auditCount(target.employeeId(), "MANAGER_DEACTIVATED")).isOne();
    }

    @Test
    void reconciliationRecoversMissedDeadlinesAndRotatesPastARetainedFailure() throws Exception {
        clock.set(NOW.minus(Duration.ofDays(60)));
        var admin = identity(UserRole.ADMIN);
        var blocked = identity(UserRole.MANAGER);
        scheduled(admin, blocked).andExpect(status().isOk());
        var original = manager(blocked);
        long revision = revision(blocked);
        assertThat(dueSchedules.findDue(null, 25)).isEmpty();

        clock.set(clock.instant().plusSeconds(1));
        var batch = new ArrayList<Identity>();
        for (int i = 0; i < 24; i++) {
            var candidate = identity(UserRole.MANAGER);
            scheduled(admin, candidate).andExpect(status().isOk());
            batch.add(candidate);
        }
        clock.set(clock.instant().plusSeconds(1));
        var next = identity(UserRole.MANAGER);
        scheduled(admin, next).andExpect(status().isOk());
        clock.set(manager(next).deactivationDeadline().plusSeconds(1));

        withRejectedAudit("MANAGER_DEACTIVATED", blocked.employeeId(), () -> {
            reconciliation.runDueBatch();
            assertThat(manager(blocked).deactivationScheduleId()).isEqualTo(original.deactivationScheduleId());
            assertThat(manager(blocked).accountStatus().name()).isEqualTo("ACTIVE");
            assertThat(revision(blocked)).isEqualTo(revision);
            assertThat(batch).allSatisfy(candidate ->
                    assertThat(manager(candidate).employeeStatus().name()).isEqualTo("INACTIVE"));
            assertThat(manager(next).employeeStatus().name()).isEqualTo("DEACTIVATION_SCHEDULED");

            reconciliation.runDueBatch();
            assertThat(manager(next).employeeStatus().name()).isEqualTo("INACTIVE");
            reconciliation.runDueBatch();
            assertThat(auditCount(blocked.employeeId(), "MANAGER_DEACTIVATED")).isZero();
            assertThat(manager(blocked).deactivationScheduleId()).isEqualTo(original.deactivationScheduleId());
        });

        var restarted = new ManagerDeactivationReconciliation(dueSchedules, due);
        concurrently(() -> {
            restarted.runDueBatch();
            return true;
        }, () -> {
            new ManagerDeactivationReconciliation(dueSchedules, due).runDueBatch();
            return true;
        });
        restarted.runDueBatch();
        assertThat(manager(blocked).employeeStatus().name()).isEqualTo("INACTIVE");
        assertThat(manager(blocked).accountStatus().name()).isEqualTo("INACTIVE");
        assertThat(revision(blocked)).isEqualTo(revision + 2);
        assertThat(auditCount(blocked.employeeId(), "MANAGER_DEACTIVATED")).isOne();
    }

    @Test
    void concurrentReplacementsKeepOneActiveAssignment() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var otherAdmin = identity(UserRole.ADMIN);
        var incoming = identity(UserRole.MANAGER);
        var otherIncoming = identity(UserRole.MANAGER);
        UUID branch = createBranch(admin, identity(UserRole.MANAGER));
        Pair<Integer> results = concurrently(() -> statusOf(replaced(admin, branch, incoming)),
                () -> statusOf(replaced(otherAdmin, branch, otherIncoming)));
        assertThat(results).isEqualTo(new Pair<>(200, 200));
        assertThat(jdbc.sql("""
                SELECT status FROM branch_manager_assignment WHERE branch_id = :id ORDER BY status
                """).param("id", branch).query(String.class).list()).containsExactly("ACTIVE", "ENDED", "ENDED");
        assertThat(auditCount(branch, "BRANCH_MANAGER_REPLACED")).isEqualTo(2);
    }

    @Test
    void concurrentReplacementAndCreationKeepTheManagersRemainingScopeActive() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var otherAdmin = identity(UserRole.ADMIN);
        var current = identity(UserRole.MANAGER);
        var incoming = identity(UserRole.MANAGER);
        UUID branch = createBranch(admin, current);
        inject(otherAdmin);
        Pair<Object> result = concurrently(() -> statusOf(replaced(admin, branch, incoming)),
                () -> createFundedBranch(otherAdmin, current));
        assertThat(result.first()).isEqualTo(200);
        UUID secondBranch = (UUID) result.second();
        assertThat(currentManager(branch)).isEqualTo(incoming.employeeId());
        assertThat(currentManager(secondBranch)).isEqualTo(current.employeeId());
        assertThat(manager(current).employeeStatus().name()).isEqualTo("ACTIVE");
        assertThat(manager(current).deactivationDeadline()).isNull();
    }

    @Test
    void concurrentReplacementAndExplicitDeactivationScheduleOneFinalLossDeadline() throws Exception {
        var replacer = identity(UserRole.ADMIN);
        var scheduler = identity(UserRole.ADMIN);
        var outgoing = identity(UserRole.MANAGER);
        var incoming = identity(UserRole.MANAGER);
        UUID branch = createBranch(replacer, outgoing);
        var result = concurrently(() -> statusOf(replaced(replacer, branch, incoming)),
                () -> statusOf(scheduled(scheduler, outgoing)));
        assertThat(result.first()).isEqualTo(200);
        assertThat(result.second()).isIn(200, 409);
        assertThat(currentManager(branch)).isEqualTo(incoming.employeeId());
        assertThat(manager(outgoing).deactivationDeadline()).isEqualTo(NOW.plus(Duration.ofDays(15)));
        assertThat(manager(outgoing).deactivationScheduleId()).isNotNull();
        assertThat(auditCount(outgoing.employeeId(), "MANAGER_DEACTIVATION_SCHEDULED")).isEqualTo(1);
    }

    @Test
    void branchAuthorizationLockSerializesWithReplacement() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var previous = identity(UserRole.MANAGER);
        var incoming = identity(UserRole.MANAGER);
        UUID branch = createBranch(admin, previous);
        CountDownLatch authorized = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch preparingReplacement = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var access = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                branchAccess.lockAuthorizedBranch(previous.principal(), branch);
                authorized.countDown();
                await(release);
            }));
            try {
                await(authorized);
                var replacing = pool.submit(() -> {
                    preparingReplacement.countDown();
                    return statusOf(replaced(admin, branch, incoming));
                });
                await(preparingReplacement);
                assertThatThrownBy(() -> replacing.get(200, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                release.countDown();
                assertThat(replacing.get(15, TimeUnit.SECONDS)).isEqualTo(200);
                access.get(15, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        assertThatThrownBy(() -> scope(previous, branch)).isInstanceOf(ApexBankException.class);
        scope(incoming, branch);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 1})
    void concurrentReassignmentAndDueProcessingRespectTheExactDeadline(long secondsFromDeadline) throws Exception {
        var admin = identity(UserRole.ADMIN);
        var target = identity(UserRole.MANAGER);
        var previous = identity(UserRole.MANAGER);
        UUID branch = createBranch(admin, previous);
        scheduled(admin, target).andExpect(status().isOk());
        var scheduled = manager(target);
        clock.set(scheduled.deactivationDeadline().plusSeconds(secondsFromDeadline));
        Pair<Object> results = concurrently(() -> statusOf(replaced(admin, branch, target)),
                () -> due.process(target.employeeId(), scheduled.deactivationScheduleId(), scheduled.deactivationDeadline()));
        boolean expired = secondsFromDeadline >= 0;
        assertThat(results.first()).isEqualTo(expired ? 422 : 200);
        assertThat(results.second()).isEqualTo(expired);
        assertThat(currentManager(branch)).isEqualTo(expired ? previous.employeeId() : target.employeeId());
        assertThat(manager(target).employeeStatus().name()).isEqualTo(expired ? "INACTIVE" : "ACTIVE");
    }

    @Test
    void auditFailureRollsBackReplacementSchedulingAndDueProcessing() throws Exception {
        var admin = identity(UserRole.ADMIN);
        var previous = identity(UserRole.MANAGER);
        var incoming = identity(UserRole.MANAGER);
        UUID branch = createBranch(admin, previous);
        scheduled(admin, incoming).andExpect(status().isOk());
        var scheduled = manager(incoming);
        long revisionBefore = revision(incoming);
        policy(null);
        replaced(admin, branch, incoming).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("MANAGER_DEACTIVATION_POLICY_UNAVAILABLE"));
        assertThat(currentManager(branch)).isEqualTo(previous.employeeId());
        assertThat(manager(incoming).deactivationScheduleId()).isEqualTo(scheduled.deactivationScheduleId());
        policy(15);
        withRejectedAudit("BRANCH_MANAGER_REPLACED", () ->
                replaced(admin, branch, incoming).andExpect(status().isInternalServerError()));
        assertThat(currentManager(branch)).isEqualTo(previous.employeeId());
        assertThat(manager(incoming).deactivationScheduleId()).isEqualTo(scheduled.deactivationScheduleId());
        assertThat(manager(previous).deactivationDeadline()).isNull();
        assertThat(revision(incoming)).isEqualTo(revisionBefore);
        assertThat(jdbc.sql("SELECT count(*) FROM branch_manager_assignment WHERE branch_id = :id")
                .param("id", branch).query(Long.class).single()).isEqualTo(1);

        clock.set(scheduled.deactivationDeadline());
        withRejectedAudit("MANAGER_DEACTIVATED", () -> assertThatThrownBy(() ->
                due.process(incoming.employeeId(), scheduled.deactivationScheduleId(), scheduled.deactivationDeadline()))
                .hasStackTraceContaining("Audit fixture rejected Manager operation"));
        assertThat(manager(incoming).deactivationScheduleId()).isEqualTo(scheduled.deactivationScheduleId());
        assertThat(manager(incoming).accountStatus().name()).isEqualTo("ACTIVE");
        assertThat(revision(incoming)).isEqualTo(revisionBefore);

        var unassigned = identity(UserRole.MANAGER);
        withRejectedAudit("MANAGER_DEACTIVATION_SCHEDULED", () ->
                scheduled(admin, unassigned).andExpect(status().isInternalServerError()));
        assertThat(manager(unassigned).deactivationScheduleId()).isNull();
    }

    private void withRejectedAudit(String action, ThrowingAction test) throws Exception {
        withRejectedAudit(action, null, test);
    }

    private void withRejectedAudit(String action, UUID employeeId, ThrowingAction test) throws Exception {
        jdbc.sql("""
                CREATE FUNCTION reject_manager_audit_fixture() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'Audit fixture rejected Manager operation' USING ERRCODE = '23514';
                END;
                $$
                """).update();
        try {
            String employee = employeeId == null ? "" : " AND NEW.entity_id = '" + employeeId + "'";
            jdbc.sql("""
                    CREATE TRIGGER reject_manager_audit_fixture BEFORE INSERT ON audit_log
                    FOR EACH ROW WHEN (NEW.action = '%s'%s) EXECUTE FUNCTION reject_manager_audit_fixture()
                    """.formatted(action, employee)).update();
            test.run();
        } finally {
            jdbc.sql("DROP TRIGGER IF EXISTS reject_manager_audit_fixture ON audit_log").update();
            jdbc.sql("DROP FUNCTION reject_manager_audit_fixture()").update();
        }
    }

    private void policy(Integer graceDays) {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, initial_branch_funding,
                    manager_deactivation_grace_days, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 1.00, :days, now(), now())
                ON CONFLICT (id) DO UPDATE SET manager_deactivation_grace_days = EXCLUDED.manager_deactivation_grace_days
                """).param("days", graceDays).update();
    }

    private Identity identity(UserRole role) {
        return new TransactionTemplate(transactions).execute(tx -> {
            String label = UUID.randomUUID().toString().substring(0, 24);
            var account = UserAccount.create("test-" + label, "test-only-hash", role, clock.instant());
            entities.persist(account);
            var employee = Employee.create(account, label, "Test Employee", label + "@example.test", clock.instant());
            entities.persist(employee);
            return new Identity(account.getId(), employee.getId(), role);
        });
    }

    private UUID createBranch(Identity admin, Identity manager) throws Exception {
        inject(admin);
        return createFundedBranch(admin, manager);
    }

    private void inject(Identity admin) throws Exception {
        http.perform(post(ADMIN + "/ledger/central/injections").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, bearer(admin)).header("Idempotency-Key", UUID.randomUUID().toString())
                .content("{\"amount\":5,\"reason\":\"Test capital\"}")).andExpect(status().isCreated());
    }

    private UUID createFundedBranch(Identity admin, Identity manager) throws Exception {
        String result = http.perform(post(ADMIN + "/branches").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, bearer(admin)).header("Idempotency-Key", UUID.randomUUID().toString())
                .content("""
                        {"branchCode":"B-%s","name":"Test","location":{"address":"Test Road"},"managerId":"%s"}
                        """.formatted(UUID.randomUUID().toString().substring(0, 18), manager.employeeId())))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return UUID.fromString(json.readTree(result).path("branchId").stringValue());
    }

    private ResultActions replaced(Identity admin, UUID branch, Identity manager) throws Exception {
        return command(admin, ADMIN + "/branches/" + branch + "/manager", replaceBody(manager));
    }

    private static String replaceBody(Identity manager) {
        return "{\"managerId\":\"" + manager.employeeId() + "\",\"reason\":\"Branch staffing\"}";
    }

    private ResultActions scheduled(Identity admin, Identity manager) throws Exception {
        return command(admin, ADMIN + "/managers/" + manager.employeeId() + "/deactivation",
                "{\"action\":\"SCHEDULE\",\"reason\":\"No active assignments\"}");
    }

    private ResultActions command(Identity admin, String path, String body) throws Exception {
        return http.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, bearer(admin)).content(body));
    }

    private String bearer(Identity identity) {
        return "Bearer " + tokens.issueAccessToken(identity.accountId(), identity.role()).tokenValue();
    }

    private ManagerIdentityService.ManagerSummary manager(Identity identity) {
        return managers.findManager(identity.employeeId()).orElseThrow();
    }

    private UUID currentManager(UUID branch) {
        return jdbc.sql("SELECT current_manager_id FROM branch WHERE id = :id").param("id", branch)
                .query(UUID.class).single();
    }

    private long revision(Identity person) {
        return jdbc.sql("SELECT auth_revision FROM user_account WHERE id = :id").param("id", person.accountId())
                .query(Long.class).single();
    }

    private long auditCount(UUID id, String action) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE entity_id = :id AND action = :action")
                .param("id", id.toString()).param("action", action).query(Long.class).single();
    }

    private void scope(Identity person, UUID branch) {
        new TransactionTemplate(transactions).executeWithoutResult(tx ->
                branchAccess.lockAuthorizedBranch(person.principal(), branch));
    }

    private static int statusOf(ResultActions result) {
        return result.andReturn().getResponse().getStatus();
    }

    private static <T> Pair<T> concurrently(Callable<T> first, Callable<T> second) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { await(start); return first.call(); });
            var b = pool.submit(() -> { await(start); return second.call(); });
            start.countDown();
            return new Pair<>(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String testKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private record Identity(UUID accountId, UUID employeeId, UserRole role) {
        AuthenticatedIdentity principal() {
            return new Principal(accountId, role.name());
        }
    }

    private record Principal(UUID userId, String role) implements AuthenticatedIdentity {
        @Override
        public String getName() {
            return userId.toString();
        }
    }

    private record Pair<T>(T first, T second) {}

    private interface ThrowingAction {
        void run() throws Exception;
    }

    @TestConfiguration
    static class TestTime {
        @Bean
        @Primary
        AdjustableClock managerTestClock() {
            return new AdjustableClock();
        }
    }

    static final class AdjustableClock extends Clock {
        private final AtomicReference<Instant> value = new AtomicReference<>(NOW);

        void set(Instant instant) {
            value.set(instant);
        }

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
            return value.get();
        }
    }
}
