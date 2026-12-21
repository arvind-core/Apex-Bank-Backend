package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.cleanup.AuthenticationDataCleanup;
import com.apexbank.modules.auth.application.cleanup.ScheduledAuthenticationCleanup;
import com.apexbank.modules.auth.application.identity.ManagerIdentityService;
import com.apexbank.modules.auth.application.otp.ProvisioningStepUpOperations;
import com.apexbank.modules.auth.application.provisioning.ProvisioningIntent;
import com.apexbank.modules.auth.application.provisioning.ProvisioningIntent.Operation;
import com.apexbank.modules.auth.application.session.SessionService;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.EmployeeStatus;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class EmployeeCredentialLifecycleIntegrationTest extends LoginCompletionFixture {
    private static final String ACCEPT = "/api/v1/auth/employee/accept-invitation";
    private static final String CHANGE = "/api/v1/auth/employee/change-password";
    private static final String REPLACEMENT = "  Test-Only Main Credential 😀  ";
    private static final String DIFFERENT = "A different synthetic credential";
    private static final String INVITATION_SUBJECT = "Apex Bank employee invitation";
    private static final Pattern REF = Pattern.compile("Invitation reference: ([a-f0-9-]{36})");
    private static final Pattern SECRET = Pattern.compile("Setup credential: ([A-Za-z0-9_-]{43})");

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired TokenOperations tokens;
    @Autowired SessionService sessions;
    @Autowired ProvisioningIntent intents;
    @Autowired ProvisioningStepUpOperations stepUp;
    @Autowired ManagerIdentityService managers;
    @Autowired AuthenticationDataCleanup cleanup;
    @Autowired ScheduledAuthenticationCleanup scheduledCleanup;
    @MockitoSpyBean AuditRecorder auditRecorder;
    private final AtomicReference<String> mailedInvitation = new AtomicReference<>();

    @DynamicPropertySource
    static void activate(DynamicPropertyRegistry properties) {
        properties.add("apexbank.auth.employee-security.http-enabled", () -> true);
        properties.add("apexbank.auth.session.enabled", () -> true);
        properties.add("apexbank.auth.session.rate-limit.hmac-key",
                () -> "R0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0c=");
        properties.add("apexbank.auth.session.rate-limit.max-requests", () -> 30);
        properties.add("apexbank.auth.session.rate-limit.window", () -> "1m");
        properties.add("apexbank.auth.otp.http-enabled", () -> true);
        properties.add("apexbank.auth.cleanup-enabled", () -> true);
    }

    @BeforeEach
    void configureInvitationDelivery() {
        jdbc.sql("UPDATE bank_configuration SET manager_deactivation_grace_days = 30 WHERE id = 1").update();
        doAnswer(call -> {
            assertOutsideTransaction();
            mailedInvitation.set(call.getArgument(2));
            return null;
        }).when(email).send(anyString(), eq(INVITATION_SUBJECT), anyString());
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"MANAGER", "ADMIN"})
    void establishesCredentialAndRequiresFreshOrdinaryLogin(UserRole role, CapturedOutput logs) throws Exception {
        var created = provision(role);
        var invitation = invitation();
        long revision = account(created).getAuthRevision();
        assertNoSession(accept(invitation, REPLACEMENT));
        var account = account(created);
        var employee = employees.findById(created.employee()).orElseThrow();
        assertThat(account.getStatus()).isEqualTo(UserAccountStatus.ACTIVE);
        assertThat(account.getAuthRevision()).isGreaterThan(revision);
        assertThat(account.getLastLoginAt()).isNull();
        assertThat(encoder.matches(REPLACEMENT, account.getPasswordHash())).isTrue();
        assertThat(encoder.matches(REPLACEMENT.trim(), account.getPasswordHash())).isFalse();
        assertThat(count("pending_employee_provisioning", "employee_id", created.employee())).isZero();
        assertThat(audit("EMPLOYEE_INVITATION_ACCEPTED", created.employee())).isOne();
        assertThat(logs.getAll()).doesNotContain(REPLACEMENT, invitation.secret(), account.getPasswordHash());
        if (role == UserRole.MANAGER) {
            assertThat(employee.getStatus()).isEqualTo(EmployeeStatus.DEACTIVATION_SCHEDULED);
            assertThat(employee.getDeactivationScheduledAt()).isEqualTo(clock.instant().plus(Duration.ofDays(30)));
            assertThat(employees.findDeactivationScheduleId(employee.getId())).isPresent();
            new TransactionTemplate(manager).executeWithoutResult(status ->
                    assertThat(managers.lockAssignmentEligibleManager(employee.getId())).isPresent());
            assertThat(audit("MANAGER_DEACTIVATION_SCHEDULED", employee.getId())).isOne();
        } else {
            assertThat(employee.getStatus()).isEqualTo(EmployeeStatus.ACTIVE);
            assertThat(employee.getDeactivationScheduledAt()).isNull();
        }
        invalidInvitation(accept(invitation, DIFFERENT));
        var start = login.initiateEmployee(created.loginId(), REPLACEMENT, ip());
        assertThat(completion.completeEmployee(start.challengeId(), deliveredCode(), ip())).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"secret", "expiry", "generation", "revision", "email", "role", "locked", "revoked", "ordinary-inactive"})
    void rejectsStaleOrInvalidInvitationWithoutActivating(String scenario) throws Exception {
        var created = provision(UserRole.MANAGER);
        var invitation = invitation();
        switch (scenario) {
            case "secret" -> invitation = new Credential(invitation.reference(), "A".repeat(43));
            case "expiry" -> clock.set(clock.instant().plus(Duration.ofHours(24)));
            case "generation" -> update("UPDATE pending_employee_provisioning SET generation = 2 WHERE employee_id = :id",
                    created.employee());
            case "revision" -> update("UPDATE user_account SET login_id = login_id || '-changed' WHERE id = :id",
                    created.account());
            case "email" -> update("UPDATE employee SET email = 'changed-email@example.com' WHERE id = :id",
                    created.employee());
            case "role" -> assertThatThrownBy(() -> update(
                    "UPDATE employee_invitation SET employee_role = 'ADMIN' WHERE reference = :id",
                    invitation().reference())).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            case "locked" -> update("UPDATE user_account SET status = 'LOCKED' WHERE id = :id", created.account());
            case "revoked" -> update("UPDATE employee_invitation SET revoked_at = issued_at WHERE reference = :id",
                    invitation.reference());
            // Model an inactive identity without a pending marker. Both credential and expiry remain valid.
            case "ordinary-inactive" -> update("DELETE FROM pending_employee_provisioning WHERE employee_id = :id",
                    created.employee());
            default -> throw new IllegalArgumentException(scenario);
        }
        if (scenario.equals("role")) {
            // The composite FK enforces role at rest. A digest from another role is unusable as well.
            var other = provision(UserRole.ADMIN);
            var adminInvitation = invitation();
            jdbc.sql("""
                    UPDATE employee_invitation SET secret_digest =
                        (SELECT secret_digest FROM employee_invitation WHERE employee_id = :other)
                    WHERE reference = :reference
                    """).param("other", other.employee()).param("reference", invitation.reference()).update();
            invitation = new Credential(invitation.reference(), adminInvitation.secret());
        }
        invalidInvitation(accept(invitation, REPLACEMENT));
        assertThat(account(created).getStatus()).isNotEqualTo(UserAccountStatus.ACTIVE);
        assertThat(audit("EMPLOYEE_INVITATION_ACCEPTED", created.employee())).isZero();
    }

    @Test
    void validatesPasswordAndRollsBackWhenPolicyOrAuditIsUnavailable() throws Exception {
        var created = provision(UserRole.MANAGER);
        var invitation = invitation();
        accept(invitation, "too short").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PASSWORD_POLICY_VIOLATION"));
        jdbc.sql("UPDATE bank_configuration SET manager_deactivation_grace_days = NULL WHERE id = 1").update();
        accept(invitation, REPLACEMENT).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("MANAGER_DEACTIVATION_POLICY_UNAVAILABLE"));
        jdbc.sql("UPDATE bank_configuration SET manager_deactivation_grace_days = 15 WHERE id = 1").update();

        jdbc.sql("""
                ALTER TABLE audit_log ADD CONSTRAINT test_activation_failure
                CHECK (action <> 'EMPLOYEE_INVITATION_ACCEPTED') NOT VALID
                """).update();
        try {
            accept(invitation, REPLACEMENT).andExpect(status().isServiceUnavailable());
        } finally {
            jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT test_activation_failure").update();
        }
        assertThat(account(created).getStatus()).isEqualTo(UserAccountStatus.INACTIVE);
        assertThat(count("pending_employee_provisioning", "employee_id", created.employee())).isOne();
        assertThat(audit("EMPLOYEE_INVITATION_ACCEPTED", created.employee())).isZero();
        assertNoSession(accept(invitation, REPLACEMENT));
    }

    @Test
    void singleUseHoldsForConcurrentAcceptance() throws Exception {
        var created = provision(UserRole.ADMIN);
        var invitation = invitation();
        var outcomes = race(() -> response(accept(invitation, REPLACEMENT)),
                () -> response(accept(invitation, DIFFERENT)));
        assertThat(outcomes.stream().map(MockHttpServletResponse::getStatus)).containsExactlyInAnyOrder(204, 400);
        assertThat(audit("EMPLOYEE_INVITATION_ACCEPTED", created.employee())).isOne();
        assertThat(count("pending_employee_provisioning", "employee_id", created.employee())).isZero();
    }

    @Test
    void reissueUsesExactProofAndKeyAndRevokesPreviousCredential() throws Exception {
        var created = provision(UserRole.MANAGER);
        var old = invitation();
        var admin = create(UserRole.ADMIN);
        var proof = reissueProof(admin, created.employee());
        reissue(null, created.employee(), proof, true).andExpect(status().isUnauthorized());
        reissue(create(UserRole.MANAGER), created.employee(), proof, true).andExpect(status().isForbidden());
        reissue(create(UserRole.ADMIN), created.employee(), proof, true).andExpect(status().isBadRequest());
        reissue(admin, created.employee(), new Proof(key(), proof.reference()), true).andExpect(status().isBadRequest());
        assertNoSession(reissue(admin, created.employee(), proof, true));
        var fresh = invitation();
        assertThat(fresh.reference()).isNotEqualTo(old.reference());
        assertNoSession(reissue(admin, created.employee(), proof, false));
        verify(email, times(2)).send(eq(created.email()), eq(INVITATION_SUBJECT), anyString());
        assertThat(audit("EMPLOYEE_INVITATION_REISSUED", created.employee())).isOne();
        assertThat(count("employee_invitation", "employee_id", created.employee())).isEqualTo(2);
        invalidInvitation(accept(old, REPLACEMENT));
        assertNoSession(accept(fresh, REPLACEMENT));
        reissue(admin, created.employee(), new Proof(key(), proof.reference()), true)
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
    }

    @Test
    void reissueCanCommitWithUncertainMailWithoutSendingAgainOnReplay() throws Exception {
        var created = provision(UserRole.ADMIN);
        var previous = invitation();
        var admin = create(UserRole.ADMIN);
        var proof = reissueProof(admin, created.employee());
        doThrow(new EmailDeliveryException()).when(email).send(eq(created.email()), eq(INVITATION_SUBJECT), anyString());
        assertNoSession(reissue(admin, created.employee(), proof, true));
        assertNoSession(reissue(admin, created.employee(), proof, false));
        invalidInvitation(accept(previous, REPLACEMENT));
        verify(email, times(2)).send(eq(created.email()), eq(INVITATION_SUBJECT), anyString());
    }

    @Test
    void reissueAndAcceptanceRaceHasExactlyOneWinner() throws Exception {
        var created = provision(UserRole.ADMIN);
        var old = invitation();
        var admin = create(UserRole.ADMIN);
        var proof = reissueProof(admin, created.employee());
        var outcomes = race(() -> response(accept(old, REPLACEMENT)),
                () -> response(reissue(admin, created.employee(), proof, true)));
        assertThat(outcomes.stream().map(MockHttpServletResponse::getStatus)).containsExactlyInAnyOrder(204, 400);
        if (outcomes.getFirst().getStatus() == 204) {
            assertThat(account(created).getStatus()).isEqualTo(UserAccountStatus.ACTIVE);
            assertThat(count("employee_invitation", "employee_id", created.employee())).isOne();
        } else {
            assertThat(account(created).getStatus()).isEqualTo(UserAccountStatus.INACTIVE);
            invalidInvitation(accept(old, REPLACEMENT));
            assertNoSession(accept(invitation(), REPLACEMENT));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cleanupSkipsLockedInvitationThenClearsExpiryWithoutDeletingPendingIdentity(boolean scheduled) throws Exception {
        if (scheduled) {
            jdbc.sql("UPDATE bank_configuration SET authentication_cleanup_hour_ist = 0 WHERE id = 1").update();
        }
        var created = provision(UserRole.ADMIN);
        var old = invitation();
        clock.set(clock.instant().plus(Duration.ofHours(24)));
        try (var pool = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                jdbc.sql("SELECT reference FROM employee_invitation WHERE reference = :ref FOR UPDATE")
                        .param("ref", old.reference()).query(UUID.class).single();
                var job = pool.submit(() -> cleanupBatch(scheduled));
                try {
                    job.get(5, TimeUnit.SECONDS);
                } catch (Exception failure) {
                    throw new AssertionError("Cleanup waited on an invitation lock", failure);
                }
                assertThat(count("employee_invitation", "employee_id", created.employee())).isOne();
            });
        }
        invalidInvitation(accept(old, REPLACEMENT));
        if (scheduled) {
            assertThat(scheduledCleanup.runDueBatch()).isEmpty();
            clock.set(clock.instant().plus(Duration.ofDays(1)));
        }
        assertThat(cleanupBatch(scheduled).employeeInvitations()).isPositive();
        assertThat(count("employee_invitation", "employee_id", created.employee())).isZero();
        assertThat(count("pending_employee_provisioning", "employee_id", created.employee())).isOne();
        assertThat(account(created).getStatus()).isEqualTo(UserAccountStatus.INACTIVE);
        var admin = create(UserRole.ADMIN);
        assertNoSession(reissue(admin, created.employee(), reissueProof(admin, created.employee()), true));
        assertNoSession(accept(invitation(), REPLACEMENT));
    }

    private AuthenticationDataCleanup.Result cleanupBatch(boolean scheduled) {
        return scheduled ? scheduledCleanup.runDueBatch().orElseThrow() : cleanup.runBatch(100);
    }

    @Test
    void passwordChangeUsesDedicatedBoundProofAndInvalidatesRefresh(CapturedOutput logs) throws Exception {
        var employee = create(UserRole.MANAGER);
        var unrelated = create(UserRole.ADMIN);
        var loginProof = start(employee);
        var loginResult = complete(loginProof);
        var previous = accounts.findById(employee.id()).orElseThrow();
        String refresh = loginResult.refreshToken();
        change(create(UserRole.CUSTOMER), PASSWORD, REPLACEMENT, null).andExpect(status().isForbidden());
        change(employee, "incorrect", REPLACEMENT, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CURRENT_PASSWORD_INVALID"));
        change(employee, PASSWORD, "short", null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PASSWORD_POLICY_VIOLATION"));
        var change = issueChange(employee, REPLACEMENT);
        var code = deliveredCode();
        var pending = challenges.findByChallengeReference(change).orElseThrow();
        assertThat(pending.getPurpose()).isEqualTo(OtpPurpose.EMPLOYEE_CHANGE_PASSWORD);
        assertThat(pending.getContextPayload().toString()).doesNotContain(REPLACEMENT, PASSWORD);
        assertThat(code).matches("[0-9]{8}");
        verifyChange(employee, loginProof.reference(), loginProof.code()).andExpect(status().isBadRequest());
        verifyChange(unrelated, change, code).andExpect(status().isBadRequest());
        authPost("/api/v1/auth/challenges/" + change + "/verify", employee, Map.of("code", code), null)
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        verifyChange(employee, change, wrongCode(code)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OTP"));
        verifyChange(employee, change, code).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"));
        change(employee, PASSWORD, DIFFERENT, change).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        assertNoSession(change(employee, PASSWORD, REPLACEMENT, change));
        var account = accounts.findById(employee.id()).orElseThrow();
        assertThat(account.getAuthRevision()).isGreaterThan(previous.getAuthRevision());
        assertThat(account.getLastLoginAt()).isEqualTo(previous.getLastLoginAt());
        assertThat(encoder.matches(REPLACEMENT, account.getPasswordHash())).isTrue();
        var consumed = challenges.findByChallengeReference(change).orElseThrow();
        assertThat(consumed.getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
        assertThat(consumed.getContextPayload()).isNull();
        assertThat(audit("EMPLOYEE_PASSWORD_CHANGED", employee.id())).isOne();
        assertError("INVALID_REFRESH_TOKEN", () -> sessions.rotateEmployee(refresh, null, ip()));
        assertThat(logs.getAll()).doesNotContain(PASSWORD, REPLACEMENT, DIFFERENT, refresh, account.getPasswordHash());
    }

    @Test
    void differentRequestedPasswordSupersedesEarlierProof() throws Exception {
        var employee = create(UserRole.ADMIN);
        var first = issueChange(employee, REPLACEMENT);
        verifyChange(employee, first, deliveredCode()).andExpect(status().isOk());
        var second = issueChange(employee, DIFFERENT);
        assertThat(second).isNotEqualTo(first);
        change(employee, PASSWORD, REPLACEMENT, first).andExpect(status().isBadRequest());
        verifyChange(employee, second, deliveredCode()).andExpect(status().isOk());
        assertNoSession(change(employee, PASSWORD, DIFFERENT, second));
    }

    @Test
    void expiredPasswordChallengeCanBeReplacedAndNewProofHasOneConcurrentConsumer() throws Exception {
        var employee = create(UserRole.ADMIN);
        var expired = issueChange(employee, REPLACEMENT);
        clock.set(clock.instant().plus(Duration.ofMinutes(3)));
        var fresh = issueChange(employee, REPLACEMENT);
        assertThat(fresh).isNotEqualTo(expired);
        verifyChange(employee, fresh, deliveredCode()).andExpect(status().isOk());
        var outcomes = race(() -> response(change(employee, PASSWORD, REPLACEMENT, fresh)),
                () -> response(change(employee, PASSWORD, REPLACEMENT, fresh)));
        assertThat(outcomes.stream().map(MockHttpServletResponse::getStatus)).containsExactlyInAnyOrder(204, 400);
        assertThat(audit("EMPLOYEE_PASSWORD_CHANGED", employee.id())).isOne();
    }

    @Test
    void auditFailureRollsBackEmployeePasswordAndVerifiedProof() throws Exception {
        var employee = create(UserRole.ADMIN);
        var proof = issueChange(employee, REPLACEMENT);
        verifyChange(employee, proof, deliveredCode()).andExpect(status().isOk());
        var before = accounts.findById(employee.id()).orElseThrow();
        jdbc.sql("""
                ALTER TABLE audit_log ADD CONSTRAINT test_password_audit_failure
                CHECK (action <> 'EMPLOYEE_PASSWORD_CHANGED') NOT VALID
                """).update();
        try {
            change(employee, PASSWORD, REPLACEMENT, proof).andExpect(status().isServiceUnavailable());
        } finally {
            jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT test_password_audit_failure").update();
        }
        var after = accounts.findById(employee.id()).orElseThrow();
        assertThat(after.getPasswordHash()).isEqualTo(before.getPasswordHash());
        assertThat(after.getAuthRevision()).isEqualTo(before.getAuthRevision());
        assertThat(challenges.findByChallengeReference(proof).orElseThrow().getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertNoSession(change(employee, PASSWORD, REPLACEMENT, proof));
    }

    @Test
    void invitationAcceptanceChargesReferenceAcrossIpsAndFailsClosedWithoutRedis() throws Exception {
        var created = provision(UserRole.ADMIN);
        var invitation = invitation();
        try {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "5000", "ALL").getExitCode()).isZero();
            accept(invitation, REPLACEMENT).andExpect(status().isServiceUnavailable());
        } finally {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        var wrong = new Credential(invitation.reference(), "A".repeat(43));
        for (int i = 0; i < 4; i++) invalidInvitation(accept(wrong, REPLACEMENT));
        // A timed-out Redis command can still be applied, so the first 429 may arrive on attempt five.
        var next = response(accept(wrong, REPLACEMENT));
        assertThat(next.getStatus()).isIn(400, 429);
        accept(invitation, REPLACEMENT).andExpect(status().isTooManyRequests());
        assertThat(account(created).getStatus()).isEqualTo(UserAccountStatus.INACTIVE);
    }

    @Test
    void loginAndRefreshWaitingOnPasswordChangeRejectThePreviousRevision() throws Exception {
        var employee = create(UserRole.ADMIN);
        String refresh = complete(start(employee)).refreshToken();
        var pendingLogin = start(employee);
        var changeProof = issueChange(employee, REPLACEMENT);
        verifyChange(employee, changeProof, deliveredCode()).andExpect(status().isOk());

        var writerPid = new AtomicInteger();
        var beforeCommit = new CountDownLatch(1);
        var releaseCommit = new CountDownLatch(1);
        AuditRecorder auditTarget = AopTestUtils.getUltimateTargetObject(auditRecorder);
        doAnswer(call -> {
            call.callRealMethod();
            writerPid.set(jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single());
            beforeCommit.countDown();
            await(releaseCommit);
            return null;
        }).when(auditTarget).recordActorOutcome(eq(employee.id()), eq("ADMIN"), isNull(), eq("EMPLOYEE_PASSWORD_CHANGED"),
                eq("USER_ACCOUNT"), eq(employee.id().toString()), org.mockito.ArgumentMatchers.any());

        try (var pool = Executors.newFixedThreadPool(3)) {
            var change = pool.submit(() -> {
                assertNoSession(change(employee, PASSWORD, REPLACEMENT, changeProof));
                return null;
            });
            try {
                await(beforeCommit);
                var login = pool.submit(() -> assertError("INVALID_CHALLENGE", () -> complete(pendingLogin)));
                var rotate = pool.submit(() -> assertError("INVALID_REFRESH_TOKEN", () -> sessions.rotateEmployee(refresh, null, ip())));
                awaitBlockedReaders(writerPid.get(), 2);
                releaseCommit.countDown();
                login.get(15, TimeUnit.SECONDS);
                rotate.get(15, TimeUnit.SECONDS);
            } finally {
                releaseCommit.countDown();
            }
            change.get(15, TimeUnit.SECONDS);
        }
        assertThat(reload(pendingLogin).getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(reload(pendingLogin).getAttemptCount()).isZero();
        assertThat(audit("LOGIN_SUCCEEDED", employee.id())).isOne();
        assertThat(audit("EMPLOYEE_PASSWORD_CHANGED", employee.id())).isOne();
    }

    @Test
    void cleanupOfExpiredInvitationWinsAgainstAcceptanceWaitingOnTheAccount() throws Exception {
        var created = provision(UserRole.ADMIN);
        var invitation = invitation();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var acceptance = new TransactionTemplate(manager).execute(status -> {
                accounts.findByIdForUpdate(created.account()).orElseThrow();
                var waiting = pool.submit(() -> response(accept(invitation, REPLACEMENT)));
                assertBlockedByThisTransaction();
                clock.advance(Duration.ofHours(24).toSeconds());
                var cleanupJob = pool.submit(() -> cleanup.runBatch(100));
                try {
                    assertThat(cleanupJob.get(5, TimeUnit.SECONDS).employeeInvitations()).isPositive();
                    assertThat(count("employee_invitation", "employee_id", created.employee())).isZero();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
                    throw new AssertionError("Invitation cleanup did not complete while acceptance waited", failure);
                }
                return waiting;
            });
            var result = acceptance.get(15, TimeUnit.SECONDS);
            assertThat(result.getStatus()).isEqualTo(400);
            assertThat(json.readTree(result.getContentAsByteArray()).path("code").asString())
                    .isEqualTo("INVALID_EMPLOYEE_INVITATION");
        }
        assertThat(account(created).getStatus()).isEqualTo(UserAccountStatus.INACTIVE);
        assertThat(count("pending_employee_provisioning", "employee_id", created.employee())).isOne();
        assertThat(audit("EMPLOYEE_INVITATION_ACCEPTED", created.employee())).isZero();
    }

    @Test
    void employeePasswordOtpRequiresContextAndAllowsOnlyOneUnconsumedChallengePerAccount() throws Exception {
        var employee = create(UserRole.MANAGER);
        var proof = issueChange(employee, REPLACEMENT);
        assertThatThrownBy(() -> update("UPDATE otp_challenge SET context_payload = NULL WHERE challenge_reference = :id", proof))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .hasMessageContaining("chk_otp_employee_password_change_binding");
        assertThatThrownBy(() -> update("""
                INSERT INTO otp_challenge (id, challenge_reference, user_account_id, purpose, target_email,
                    context_payload, code_hash, expires_at, status, attempt_count, created_at, updated_at, last_code_issued_at)
                SELECT gen_random_uuid(), gen_random_uuid(), user_account_id, purpose, target_email, context_payload, code_hash,
                    expires_at, status, attempt_count, created_at, updated_at, last_code_issued_at
                FROM otp_challenge WHERE challenge_reference = :id
                """, proof)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .hasMessageContaining("uk_otp_employee_password_change_active");
        verifyChange(employee, proof, deliveredCode()).andExpect(status().isOk());
        assertNoSession(change(employee, PASSWORD, REPLACEMENT, proof));
    }

    private void awaitBlockedReaders(int writerPid, int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        do {
            int blocked = jdbc.sql("""
                    WITH RECURSIVE waiting(pid) AS (
                        SELECT pid FROM pg_locks
                        WHERE NOT granted AND :writer = ANY(pg_blocking_pids(pid))
                        UNION
                        SELECT blocker.pid FROM pg_locks blocker
                        JOIN waiting ON waiting.pid = ANY(pg_blocking_pids(blocker.pid))
                        WHERE NOT blocker.granted
                    )
                    SELECT count(*) FROM waiting
                    """).param("writer", writerPid).query(Integer.class).single();
            if (blocked == expected) return;
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Login and refresh did not both reach the account lock");
    }

    private UUID issueChange(Fixture actor, String replacement) throws Exception {
        var result = change(actor, PASSWORD, replacement, null).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED")).andReturn();
        return UUID.fromString(json.readTree(result.getResponse().getContentAsByteArray()).path("challengeId").asString());
    }

    private Provisioned provision(UserRole role) throws Exception {
        var admin = create(UserRole.ADMIN);
        String suffix = UUID.randomUUID().toString();
        var fields = Map.of("loginId", "invite-" + suffix, "employeeNumber", suffix.substring(0, 20),
                "fullName", "Invitation Fixture", "email", suffix + "@example.com");
        Operation operation = role == UserRole.MANAGER ? Operation.CREATE_MANAGER : Operation.CREATE_ADMIN;
        var proof = verifyStepUp(admin, intents.normalize(operation, fields.get("loginId"), fields.get("employeeNumber"),
                fields.get("fullName"), fields.get("email"), null));
        var payload = new HashMap<>(fields);
        payload.put("verificationChallengeId", proof.reference().toString());
        var result = authPost(role == UserRole.MANAGER ? "/api/v1/admin/managers" : "/api/v1/admin/admins",
                admin, payload, proof.key()).andExpect(status().isCreated()).andReturn();
        var body = json.readTree(result.getResponse().getContentAsByteArray());
        return new Provisioned(UUID.fromString(body.path("employeeId").asString()), UUID.fromString(body.path("userId").asString()),
                fields.get("loginId"), fields.get("email"));
    }

    private Proof reissueProof(Fixture admin, UUID employeeId) {
        return verifyStepUp(admin, intents.normalize(Operation.REISSUE_INVITATION, null, null, null, null, employeeId));
    }

    private Proof verifyStepUp(Fixture admin, ProvisioningIntent.Target target) {
        var actor = new Principal(admin.id(), admin.role().name());
        String key = key();
        var challenge = stepUp.start(actor, PASSWORD, target, key, ip());
        stepUp.verify(actor, challenge.challengeId(), deliveredCode(), ip());
        return new Proof(key, challenge.challengeId());
    }

    private ResultActions accept(Credential invitation, String password) throws Exception {
        return authPost(ACCEPT, null, Map.of("invitationReference", invitation.reference().toString(),
                "invitationSecret", invitation.secret(), "newPassword", password), null);
    }

    private ResultActions reissue(Fixture actor, UUID employee, Proof proof, boolean sendProof) throws Exception {
        return authPost("/api/v1/admin/employees/" + employee + "/invitation/reissue", actor,
                sendProof ? Map.of("verificationChallengeId", proof.reference().toString()) : Map.of(), proof.key());
    }

    private ResultActions change(Fixture actor, String current, String replacement, UUID proof) throws Exception {
        var body = new HashMap<>(Map.of("currentPassword", current, "newPassword", replacement));
        if (proof != null) body.put("verificationChallengeId", proof.toString());
        return authPost(CHANGE, actor, body, null);
    }

    private ResultActions verifyChange(Fixture actor, UUID proof, String code) throws Exception {
        return authPost(CHANGE + "/" + proof + "/verify", actor, Map.of("code", code), null);
    }

    private ResultActions authPost(String path, Fixture actor, Map<String, String> payload, String key) throws Exception {
        var request = post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(payload))
                .with(raw -> { raw.setRemoteAddr(ip()); return raw; });
        if (actor != null) request.header(HttpHeaders.AUTHORIZATION,
                "Bearer " + tokens.issueAccessToken(actor.id(), actor.role()).tokenValue());
        if (key != null) request.header("Idempotency-Key", key);
        return mvc.perform(request);
    }

    private Credential invitation() {
        var reference = REF.matcher(mailedInvitation.get());
        var secret = SECRET.matcher(mailedInvitation.get());
        assertThat(reference.find() && secret.find()).isTrue();
        return new Credential(UUID.fromString(reference.group(1)), secret.group(1));
    }

    private static void assertNoSession(ResultActions result) throws Exception {
        result.andExpect(status().isNoContent()).andExpect(content().string(""))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
    }

    private static void invalidInvitation(ResultActions result) throws Exception {
        result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_EMPLOYEE_INVITATION"));
    }

    private static MockHttpServletResponse response(ResultActions result) {
        return result.andReturn().getResponse();
    }

    private static <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> { await(gate); return first.call(); });
            var two = pool.submit(() -> { await(gate); return second.call(); });
            gate.countDown();
            return List.of(one.get(25, TimeUnit.SECONDS), two.get(25, TimeUnit.SECONDS));
        }
    }

    private long count(String table, String column, UUID value) {
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE " + column + " = :id").param("id", value)
                .query(Long.class).single();
    }

    private void update(String sql, UUID id) {
        jdbc.sql(sql).param("id", id).update();
    }

    private UserAccount account(Provisioned created) {
        return accounts.findById(created.account()).orElseThrow();
    }

    private static String key() { return UUID.randomUUID().toString(); }
    private record Credential(UUID reference, String secret) {
        @Override public String toString() { return "Credential[REDACTED]"; }
    }
    private record Proof(String key, UUID reference) { }
    private record Provisioned(UUID employee, UUID account, String loginId, String email) { }
    private record Principal(UUID userId, String role) implements AuthenticatedIdentity {
        @Override public String getName() { return userId.toString(); }
    }
}
