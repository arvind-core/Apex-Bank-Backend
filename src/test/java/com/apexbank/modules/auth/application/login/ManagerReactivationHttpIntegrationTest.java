package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.identity.ManagerIdentityService;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.organization.application.management.ProcessManagerDeactivation;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ManagerReactivationHttpIntegrationTest extends LoginCompletionFixture {
    private static final String STEP_UP = "/api/v1/admin/employee-provisioning/step-up";
    private static final String MANAGERS = "/api/v1/admin/managers/";
    private static final String REASON = "Return to the branch Manager pool";
    private static final String NEW_PASSWORD = "  Synthetic new Manager password 🚀  ";
    private static final String INVITATION = "Apex Bank employee invitation";
    private final Map<String, Invitation> captured = new ConcurrentHashMap<>();

    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private TokenOperations tokens;
    @Autowired private ManagerIdentityService managers;
    @Autowired private ProcessManagerDeactivation due;
    @MockitoSpyBean private AuditRecorder auditRecorder;

    @DynamicPropertySource
    static void activation(DynamicPropertyRegistry properties) {
        EmployeeLoginHttpIntegrationTest.activateEmployeeHttp(properties);
        properties.add("apexbank.auth.manager-reactivation.http-enabled", () -> true);
        properties.add("apexbank.organization.http-enabled", () -> true);
        properties.add("apexbank.finance.central-ledger.http-enabled", () -> true);
        properties.add("apexbank.finance.central-ledger.injection-retention", () -> "PT3H");
        properties.add("apexbank.organization.branch-creation-retention", () -> "PT3H");
    }

    @BeforeEach
    void configureManagerGrace() {
        jdbc.sql("""
                UPDATE bank_configuration SET manager_deactivation_grace_days = 15, initial_branch_funding = 1.00
                WHERE id = 1
                """).update();
        doAnswer(invocation -> {
            assertOutsideTransaction();
            String message = invocation.getArgument(2);
            var reference = Pattern.compile("Invitation reference: ([0-9a-f-]{36})").matcher(message);
            var secret = Pattern.compile("Setup credential: ([A-Za-z0-9_-]{43})").matcher(message);
            assertThat(reference.find() && secret.find()).isTrue();
            captured.put(invocation.getArgument(0), new Invitation(reference.group(1), secret.group(1)));
            return null;
        }).when(email).send(anyString(), eq(INVITATION), anyString());
    }

    @Test
    void stepUpChecksCurrentAdminPasswordAndBindsAnEligibleManager() throws Exception {
        var admin = create(UserRole.ADMIN);
        var target = create(UserRole.MANAGER);
        UUID employee = deactivate(target, bearer(admin));
        String bearer = bearer(admin);
        String key = UUID.randomUUID().toString();
        var wrong = requestFields(employee, REASON);
        wrong.put("currentPassword", "incorrect password");
        mvc.perform(request(STEP_UP, bearer, key, wrong)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CURRENT_PASSWORD_INVALID"));
        String reference = start(bearer, key, employee, "  " + REASON + "  ");
        var stored = challenges.findByChallengeReference(UUID.fromString(reference)).orElseThrow();
        assertThat(stored.getPurpose()).isEqualTo(OtpPurpose.ADMIN_REACTIVATE_MANAGER);
        assertThat(stored.getUserAccount().getId()).isEqualTo(admin.id());
        mvc.perform(verification(bearer, reference, deliveredCode()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
    }

    @Test
    void stepUpRejectsUnknownAndIneligibleManagers() throws Exception {
        String bearer = bearer(create(UserRole.ADMIN));
        UUID active = employeeId(create(UserRole.MANAGER));
        mvc.perform(request(STEP_UP, bearer, UUID.randomUUID().toString(), requestFields(UUID.randomUUID(), REASON)))
                .andExpect(status().isNotFound());
        mvc.perform(request(STEP_UP, bearer, UUID.randomUUID().toString(), requestFields(active, REASON)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MANAGER_REACTIVATION_INELIGIBLE"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SCHEDULED", "LOCKED", "HISTORICAL", "PENDING", "ASSIGNED", "ADMIN", "SELF"})
    void rejectsIneligibleTargetStates(String state) throws Exception {
        var admin = create(UserRole.ADMIN);
        var target = state.equals("SELF") ? admin : create(state.equals("ADMIN") ? UserRole.ADMIN : UserRole.MANAGER);
        UUID employee = employeeId(target);
        if (state.equals("SCHEDULED")) {
            schedule(target, bearer(admin));
        } else if (state.equals("LOCKED")) {
            schedule(target, bearer(admin));
            jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", target.id()).update();
            var scheduled = managers.findManager(employee).orElseThrow();
            clock.set(scheduled.deactivationDeadline());
            assertThat(due.process(employee, scheduled.deactivationScheduleId(), scheduled.deactivationDeadline())).isTrue();
        } else if (state.equals("HISTORICAL") || state.equals("PENDING")) {
            jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :id").param("id", target.id()).update();
            jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE id = :id").param("id", employee).update();
            if (state.equals("PENDING")) {
                jdbc.sql("""
                        INSERT INTO pending_employee_provisioning (id, employee_id, generation) VALUES (:id, :employee, 1)
                        """).param("id", UUID.randomUUID()).param("employee", employee).update();
            }
        } else if (state.equals("ASSIGNED")) {
            fund(bearer(admin));
            mvc.perform(branch(bearer(admin), key(), employee)).andExpect(status().isCreated());
        }
        int expected = state.equals("ADMIN") || state.equals("SELF") ? 404 : 409;
        mvc.perform(request(STEP_UP, bearer(admin), key(), requestFields(employee, REASON)))
                .andExpect(status().is(expected));
        assertThat(captured).isEmpty();
        assertThat(audit("MANAGER_REACTIVATION_REQUESTED", employee)).isZero();
    }

    @Test
    void rejectsExpiredCrossActorAndChangedIntentProofs() throws Exception {
        var admin = create(UserRole.ADMIN);
        var subject = create(UserRole.MANAGER);
        UUID employee = deactivate(subject, bearer(admin));
        String bearer = bearer(admin);
        String key = key();
        String proof = authorize(bearer, key, employee);
        var loginProof = start(admin);
        mvc.perform(activation(bearer, key, employee, REASON, loginProof.reference().toString()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        mvc.perform(activation(bearer(create(UserRole.ADMIN)), key, employee, REASON, proof))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        mvc.perform(activation(bearer, key(), employee, REASON, proof))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        mvc.perform(activation(bearer, key, employee, "Changed intent", proof))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        clock.advance(60);
        mvc.perform(activation(bearer, key, employee, REASON, proof))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CHALLENGE_EXPIRED"));
        assertThat(captured).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"admin", "target"})
    void changingEitherAuthenticationRevisionInvalidatesStepUp(String change) throws Exception {
        var admin = create(UserRole.ADMIN);
        var subject = create(UserRole.MANAGER);
        UUID employee = deactivate(subject, bearer(admin));
        String bearer = bearer(admin);
        String key = key();
        String proof = authorize(bearer, key, employee);
        jdbc.sql("UPDATE user_account SET auth_revision = auth_revision + 1 WHERE id = :id")
                .param("id", change.equals("admin") ? admin.id() : subject.id()).update();
        mvc.perform(activation(bearer, key, employee, REASON, proof))
                .andExpect(status().is(change.equals("admin") ? 400 : 409));
        assertThat(captured).isEmpty();
        assertThat(audit("MANAGER_REACTIVATION_REQUESTED", employee)).isZero();
    }

    @Test
    void requestsReenrollmentAndAcceptsBeforeFreshLoginAndAssignment() throws Exception {
        var admin = create(UserRole.ADMIN);
        var target = create(UserRole.MANAGER);
        UUID employee = schedule(target, bearer(admin));
        var scheduled = managers.findManager(employee).orElseThrow();
        clock.set(scheduled.deactivationDeadline().minusSeconds(1));
        var previous = complete(start(target));
        String oldBearer = "Bearer " + previous.accessToken();
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, oldBearer)).andExpect(status().isOk());
        clock.set(scheduled.deactivationDeadline());
        assertThat(due.process(employee, scheduled.deactivationScheduleId(), scheduled.deactivationDeadline())).isTrue();

        String adminBearer = bearer(admin);
        String key = UUID.randomUUID().toString();
        String proof = authorize(adminBearer, key, employee);
        String branchKey = UUID.randomUUID().toString();
        fund(adminBearer);
        var pending = mvc.perform(activation(adminBearer, key, employee, "  " + REASON + "  ", proof))
                .andExpect(status().isOk()).andExpect(jsonPath("$.employeeId").value(employee.toString()))
                .andExpect(jsonPath("$.userId").value(target.id().toString()))
                .andExpect(jsonPath("$.status").value("PENDING_CREDENTIALS"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store")).andReturn();
        var invitation = captured.get(target.email());
        assertThat(invitation).isNotNull();
        assertThat(accounts.findById(target.id()).orElseThrow().getStatus().name()).isEqualTo("INACTIVE");
        mvc.perform(login(target, PASSWORD)).andExpect(status().isUnauthorized());
        mvc.perform(branch(adminBearer, branchKey, employee)).andExpect(status().isUnprocessableContent());
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, oldBearer))
                .andExpect(status().isUnauthorized());
        var replay = mvc.perform(activation(adminBearer, key, employee, REASON, null)).andExpect(status().isOk()).andReturn();
        assertThat(body(replay)).isEqualTo(body(pending));
        mvc.perform(activation(adminBearer, key, employee, "Different reason", proof)).andExpect(status().isConflict());

        mvc.perform(accept(invitation)).andExpect(status().isNoContent())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        mvc.perform(accept(invitation)).andExpect(status().isBadRequest());
        assertThat(managers.findManager(employee).orElseThrow().deactivationDeadline())
                .isEqualTo(clock.instant().plus(Duration.ofDays(15)));
        assertThat(audit("MANAGER_REACTIVATION_REQUESTED", employee)).isOne();
        assertThat(audit("MANAGER_REACTIVATED", employee)).isOne();
        verify(email).send(eq(target.email()), eq(INVITATION), anyString());
        mvc.perform(login(target, PASSWORD)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, oldBearer))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/auth/employee/refresh").header("X-ApexBank-Session", "1")
                        .header(HttpHeaders.COOKIE, "apexbank_refresh_token=" + previous.refreshToken()))
                .andExpect(status().isUnauthorized());

        var credentials = mvc.perform(login(target, NEW_PASSWORD)).andExpect(status().isOk()).andReturn();
        String loginRef = body(credentials).path("challengeId").stringValue();
        var signedIn = mvc.perform(request("/api/v1/auth/employee/verify-second-factor", null, null,
                Map.of("challengeId", loginRef, "code", deliveredCode()))).andExpect(status().isOk()).andReturn();
        String freshBearer = "Bearer " + body(signedIn).path("accessToken").stringValue();
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, freshBearer)).andExpect(status().isOk());
        var refreshCookie = signedIn.getResponse().getHeader(HttpHeaders.SET_COOKIE).split(";", 2)[0];
        var rotated = mvc.perform(post("/api/v1/auth/employee/refresh").header("X-ApexBank-Session", "1")
                        .header(HttpHeaders.COOKIE, refreshCookie))
                .andExpect(status().isOk()).andReturn();
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION,
                "Bearer " + body(rotated).path("accessToken").stringValue())).andExpect(status().isOk());
        mvc.perform(branch(adminBearer, branchKey, employee)).andExpect(status().isCreated());
        mvc.perform(get("/api/v1/manager/branches").header(HttpHeaders.AUTHORIZATION, freshBearer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.branches[0].branchId").isString());
        mvc.perform(get("/api/v1/manager/branches").header(HttpHeaders.AUTHORIZATION, oldBearer))
                .andExpect(status().isUnauthorized());
        mvc.perform(activation(adminBearer, key, employee, REASON, null)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING_CREDENTIALS"));
        mvc.perform(activation(adminBearer, key(), employee, REASON, proof)).andExpect(status().isConflict());
        verify(email).send(eq(target.email()), eq(INVITATION), anyString());
    }

    @Test
    void reissueSupersedesExpiredReenrollmentInvitationAndRetainedReplayDoesNotMail() throws Exception {
        var admin = create(UserRole.ADMIN);
        var target = create(UserRole.MANAGER);
        UUID employee = deactivate(target, bearer(admin));
        var original = requestInvitation(target, employee, bearer(admin));
        clock.advance(Duration.ofHours(24).toSeconds());
        mvc.perform(accept(original)).andExpect(status().isBadRequest());
        String bearer = bearer(admin);
        String key = key();
        String proof = authorizeReissue(bearer, key, employee);
        mvc.perform(reissue(bearer, key, employee, proof)).andExpect(status().isNoContent());
        var replacement = captured.get(target.email());
        assertThat(replacement.reference()).isNotEqualTo(original.reference());
        mvc.perform(accept(original)).andExpect(status().isBadRequest());
        mvc.perform(reissue(bearer, key, employee, null)).andExpect(status().isNoContent());
        mvc.perform(accept(replacement)).andExpect(status().isNoContent());
        assertThat(audit("MANAGER_REACTIVATED", employee)).isOne();
        assertThat(audit("EMPLOYEE_INVITATION_REISSUED", employee)).isOne();
        verify(email, times(2)).send(eq(target.email()), eq(INVITATION), anyString());
    }

    @Test
    void reissueAndAcceptanceSerializeOnThePendingInstance() throws Exception {
        var admin = create(UserRole.ADMIN);
        var target = create(UserRole.MANAGER);
        UUID employee = deactivate(target, bearer(admin));
        var original = requestInvitation(target, employee, bearer(admin));
        String adminBearer = bearer(admin);
        String key = key();
        String reissueProof = authorizeReissue(adminBearer, key, employee);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var acceptTask = workers.submit(() -> {
                await(start);
                return mvc.perform(accept(original)).andReturn().getResponse().getStatus();
            });
            var reissueTask = workers.submit(() -> {
                await(start);
                return mvc.perform(reissue(adminBearer, key, employee, reissueProof)).andReturn().getResponse().getStatus();
            });
            start.countDown();
            int acceptance = acceptTask.get(10, TimeUnit.SECONDS);
            int replacement = reissueTask.get(10, TimeUnit.SECONDS);
            assertThat(List.of(acceptance, replacement)).containsExactlyInAnyOrder(204, 400);
            if (replacement == 204) {
                mvc.perform(accept(captured.get(target.email()))).andExpect(status().isNoContent());
            }
        }
        mvc.perform(accept(original)).andExpect(status().isBadRequest());
        assertThat(audit("MANAGER_REACTIVATED", employee)).isOne();
    }

    @Test
    void concurrentMatchingRequestsCreateOneInvitationAndOneAudit() throws Exception {
        var admin = create(UserRole.ADMIN);
        var target = create(UserRole.MANAGER);
        UUID employee = deactivate(target, bearer(admin));
        String adminBearer = bearer(admin);
        String key = key();
        String proof = authorize(adminBearer, key, employee);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            java.util.concurrent.Callable<JsonNode> request = () -> {
                await(start);
                return body(mvc.perform(activation(adminBearer, key, employee, REASON, proof))
                        .andExpect(status().isOk()).andReturn());
            };
            var first = workers.submit(request);
            var second = workers.submit(request);
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
        }
        verify(email).send(eq(target.email()), eq(INVITATION), anyString());
        assertThat(audit("MANAGER_REACTIVATION_REQUESTED", employee)).isOne();
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0})
    void reassignmentRacingDueProcessingPreservesTheEligibleDeactivationMarker(long secondsFromDeadline) throws Exception {
        var admin = create(UserRole.ADMIN);
        var target = create(UserRole.MANAGER);
        var previous = create(UserRole.MANAGER);
        fund(bearer(admin));
        var branch = mvc.perform(branch(bearer(admin), key(), employeeId(previous))).andExpect(status().isCreated()).andReturn();
        String branchId = body(branch).path("branchId").stringValue();
        UUID employee = schedule(target, bearer(admin));
        var scheduled = managers.findManager(employee).orElseThrow();
        clock.set(scheduled.deactivationDeadline().plusSeconds(secondsFromDeadline));
        String adminBearer = bearer(admin);

        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var assignment = workers.submit(() -> {
                await(start);
                return mvc.perform(request("/api/v1/admin/branches/" + branchId + "/manager", adminBearer, null,
                        Map.of("managerId", employee.toString(), "reason", "Synthetic assignment")))
                        .andReturn().getResponse().getStatus();
            });
            var deactivation = workers.submit(() -> {
                await(start);
                return due.process(employee, scheduled.deactivationScheduleId(), scheduled.deactivationDeadline());
            });
            start.countDown();
            boolean expired = secondsFromDeadline == 0;
            assertThat(assignment.get(10, TimeUnit.SECONDS)).isEqualTo(expired ? 422 : 200);
            assertThat(deactivation.get(10, TimeUnit.SECONDS)).isEqualTo(expired);
            assertThat(jdbc.sql("SELECT count(*) FROM manager_reactivation_eligibility WHERE employee_id = :id")
                    .param("id", employee).query(Long.class).single()).isEqualTo(expired ? 1 : 0);
        }
    }

    @Test
    void auditFailuresRollBackRequestAndCompletionAndRetainUsableProofs() throws Exception {
        var admin = create(UserRole.ADMIN);
        var target = create(UserRole.MANAGER);
        UUID employee = deactivate(target, bearer(admin));
        String bearer = bearer(admin);
        String key = key();
        String proof = authorize(bearer, key, employee);
        long before = accounts.findById(target.id()).orElseThrow().getAuthRevision();
        AuditRecorder auditTarget = AopTestUtils.getUltimateTargetObject(auditRecorder);
        doThrow(new DataAccessResourceFailureException("Synthetic audit outage")).when(auditTarget)
                .recordActorEvent(eq(admin.id()), eq("ADMIN"), isNull(), eq("MANAGER_REACTIVATION_REQUESTED"),
                        eq("EMPLOYEE"), eq(employee.toString()), any(), any(), eq(REASON));
        mvc.perform(activation(bearer, key, employee, REASON, proof)).andExpect(status().isServiceUnavailable());
        assertThat(captured).isEmpty();
        assertThat(accounts.findById(target.id()).orElseThrow().getAuthRevision()).isEqualTo(before);
        assertThat(challenges.findByChallengeReference(UUID.fromString(proof)).orElseThrow().getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);
        doCallRealMethod().when(auditTarget).recordActorEvent(eq(admin.id()), eq("ADMIN"), isNull(),
                eq("MANAGER_REACTIVATION_REQUESTED"), eq("EMPLOYEE"), eq(employee.toString()), any(), any(), eq(REASON));
        mvc.perform(activation(bearer, key, employee, REASON, proof)).andExpect(status().isOk());
        var invitation = captured.get(target.email());
        long pendingRevision = accounts.findById(target.id()).orElseThrow().getAuthRevision();
        doThrow(new DataAccessResourceFailureException("Synthetic audit outage")).when(auditTarget)
                .recordActorEvent(eq(target.id()), eq("MANAGER"), isNull(), eq("MANAGER_REACTIVATED"),
                        eq("EMPLOYEE"), eq(employee.toString()), any(), any(), isNull());
        mvc.perform(accept(invitation)).andExpect(status().isServiceUnavailable());
        assertThat(accounts.findById(target.id()).orElseThrow().getAuthRevision()).isEqualTo(pendingRevision);
        assertThat(managers.findManager(employee).orElseThrow().employeeStatus().name()).isEqualTo("INACTIVE");
        doCallRealMethod().when(auditTarget).recordActorEvent(eq(target.id()), eq("MANAGER"), isNull(),
                eq("MANAGER_REACTIVATED"), eq("EMPLOYEE"), eq(employee.toString()), any(), any(), isNull());
        mvc.perform(accept(invitation)).andExpect(status().isNoContent());
        assertThat(audit("MANAGER_REACTIVATED", employee)).isOne();
    }

    @Test
    void requiresAuthorizationUnambiguousFramingAndMandatoryRedis() throws Exception {
        var admin = create(UserRole.ADMIN);
        var target = create(UserRole.MANAGER);
        UUID employee = deactivate(target, bearer(admin));
        String bearer = bearer(admin);
        String key = key();
        String proof = authorize(bearer, key, employee);
        mvc.perform(activation(null, key, employee, REASON, proof)).andExpect(status().isUnauthorized());
        mvc.perform(activation(bearer(create(UserRole.MANAGER)), key, employee, REASON, proof))
                .andExpect(status().isForbidden());
        mvc.perform(activation(bearer, key, employee, REASON, proof).header(HttpHeaders.ORIGIN, "https://foreign.example.test"))
                .andExpect(status().isForbidden()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        mvc.perform(activation(bearer, key, employee, REASON, proof).header("Idempotency-Key", key()))
                .andExpect(status().isBadRequest());
        try {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "5000", "ALL").getExitCode()).isZero();
            mvc.perform(activation(bearer, key, employee, REASON, proof)).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("OTP_RATE_LIMIT_UNAVAILABLE"));
        } finally {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        assertThat(captured).isEmpty();
        assertThat(challenges.findByChallengeReference(UUID.fromString(proof)).orElseThrow().getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);
    }

    private UUID employeeId(Fixture fixture) {
        return employees.findByUserAccountId(fixture.id()).orElseThrow().getId();
    }

    private UUID deactivate(Fixture fixture, String admin) throws Exception {
        UUID employee = schedule(fixture, admin);
        var scheduled = managers.findManager(employee).orElseThrow();
        clock.set(scheduled.deactivationDeadline());
        assertThat(due.process(employee, scheduled.deactivationScheduleId(), scheduled.deactivationDeadline())).isTrue();
        return employee;
    }

    private UUID schedule(Fixture fixture, String admin) throws Exception {
        UUID employee = employeeId(fixture);
        mvc.perform(request(MANAGERS + employee + "/deactivation", admin, null,
                Map.of("action", "SCHEDULE", "reason", "No current branch")))
                .andExpect(status().isOk());
        return employee;
    }

    private String authorize(String admin, String key, UUID employee) throws Exception {
        String proof = start(admin, key, employee, REASON);
        mvc.perform(verification(admin, proof, deliveredCode())).andExpect(status().isOk());
        return proof;
    }

    private Invitation requestInvitation(Fixture target, UUID employee, String admin) throws Exception {
        String key = key();
        String proof = authorize(admin, key, employee);
        mvc.perform(activation(admin, key, employee, REASON, proof)).andExpect(status().isOk());
        return captured.get(target.email());
    }

    private String authorizeReissue(String admin, String key, UUID employee) throws Exception {
        var result = mvc.perform(request(STEP_UP, admin, key, Map.of("operation", "REISSUE_INVITATION",
                "employeeId", employee.toString(), "currentPassword", PASSWORD))).andExpect(status().isAccepted()).andReturn();
        String proof = body(result).path("challengeId").stringValue();
        mvc.perform(verification(admin, proof, deliveredCode())).andExpect(status().isOk());
        return proof;
    }

    private MockHttpServletRequestBuilder reissue(String admin, String key, UUID employee, String proof) {
        return request("/api/v1/admin/employees/" + employee + "/invitation/reissue", admin, key,
                proof == null ? Map.of() : Map.of("verificationChallengeId", proof));
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private void fund(String adminBearer) throws Exception {
        mvc.perform(request("/api/v1/admin/ledger/central/injections", adminBearer, key(),
                Map.of("amount", 5, "reason", "Synthetic test funding"))).andExpect(status().isCreated());
    }

    private MockHttpServletRequestBuilder activation(String bearer, String key, UUID employee, String reason, String proof) {
        var fields = new LinkedHashMap<>(Map.of("reason", reason));
        if (proof != null) fields.put("verificationChallengeId", proof);
        return request(MANAGERS + employee + "/activation", bearer, key, fields);
    }

    private MockHttpServletRequestBuilder accept(Invitation invitation) {
        return request("/api/v1/auth/employee/accept-invitation", null, null, Map.of(
                "invitationReference", invitation.reference(), "invitationSecret", invitation.secret(),
                "newPassword", NEW_PASSWORD));
    }

    private MockHttpServletRequestBuilder login(Fixture fixture, String password) {
        return request("/api/v1/auth/employee/login", null, null, Map.of("loginId", fixture.loginId(), "password", password));
    }

    private MockHttpServletRequestBuilder branch(String admin, String key, UUID employee) {
        return post("/api/v1/admin/branches").with(servlet -> {
            servlet.setRemoteAddr(ip());
            return servlet;
        }).header(HttpHeaders.AUTHORIZATION, admin).header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("branchCode", "B-" + key.substring(0, 18),
                        "name", "Test Branch", "location", Map.of("address", "Test Road"), "managerId", employee)));
    }

    private record Invitation(String reference, String secret) {
        @Override public String toString() { return "Invitation[REDACTED]"; }
    }

    private String start(String admin, String key, UUID employee, String reason) throws Exception {
        var result = mvc.perform(request(STEP_UP, admin, key, requestFields(employee, reason)))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED"))
                .andReturn();
        return body(result).path("challengeId").stringValue();
    }

    private MockHttpServletRequestBuilder verification(String bearer, String reference, String code) {
        return request(STEP_UP + "/" + reference + "/verify", bearer, null, Map.of("code", code));
    }

    private static Map<String, String> requestFields(UUID employeeId, String reason) {
        return new LinkedHashMap<>(Map.of("operation", "REACTIVATE_MANAGER", "employeeId", employeeId.toString(),
                "reason", reason, "currentPassword", PASSWORD));
    }

    private String bearer(Fixture fixture) {
        return "Bearer " + tokens.issueAccessToken(fixture.id(), fixture.role()).tokenValue();
    }

    private MockHttpServletRequestBuilder request(String path, String bearer, String key, Map<String, ?> fields) {
        var request = post(path).with(servlet -> {
            servlet.setRemoteAddr(ip());
            return servlet;
        }).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(fields));
        if (bearer != null) request.header(HttpHeaders.AUTHORIZATION, bearer);
        if (key != null) request.header("Idempotency-Key", key);
        return request;
    }

    private JsonNode body(MvcResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }
}
