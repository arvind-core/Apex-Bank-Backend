package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.ProvisioningStepUpOperations;
import com.apexbank.modules.auth.application.provisioning.ProvisioningIntent;
import com.apexbank.modules.auth.application.provisioning.ProvisioningIntent.Operation;
import com.apexbank.modules.auth.application.provisioning.ProvisioningIntent.Target;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(OutputCaptureExtension.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ProvisioningStepUpIntegrationTest extends LoginCompletionFixture {
    private static final String STEP_UP = "/api/v1/admin/employee-provisioning/step-up";
    private static final Duration RETENTION = Duration.ofHours(24);
    private static final String EFFECT = "TEST_PROVISIONING_APPLIED";

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired TokenOperations tokens;
    @Autowired ProvisioningStepUpOperations stepUp;
    @Autowired ProvisioningIntent intents;
    @Autowired AuditRecorder auditRecorder;
    @Autowired DataSource dataSource;

    @DynamicPropertySource
    static void activateProvisioningStepUp(DynamicPropertyRegistry properties) {
        properties.add("apexbank.auth.employee-security.http-enabled", () -> true);
        properties.add("apexbank.auth.session.enabled", () -> true);
        properties.add("apexbank.auth.session.rate-limit.hmac-key",
                () -> "R0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0c=");
        properties.add("apexbank.auth.session.rate-limit.max-requests", () -> 30);
        properties.add("apexbank.auth.session.rate-limit.window", () -> "1m");
    }

    @Test
    void requiresCurrentEligibleAdminAndTheirPassword() throws Exception {
        Map<String, Object> request = requestBody(Operation.CREATE_MANAGER, PASSWORD);
        mvc.perform(jsonRequest(STEP_UP, null, request).header("Idempotency-Key", key()))
                .andExpect(status().isUnauthorized());
        for (UserRole role : new UserRole[]{UserRole.MANAGER, UserRole.CUSTOMER}) {
            mvc.perform(jsonRequest(STEP_UP, create(role), request).header("Idempotency-Key", key()))
                    .andExpect(status().isForbidden());
        }
        var admin = create(UserRole.ADMIN);
        mvc.perform(jsonRequest(STEP_UP, admin, request)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(jsonRequest(STEP_UP, admin, request).header("Idempotency-Key", key())
                .header(HttpHeaders.ORIGIN, "https://elsewhere.example")).andExpect(status().isForbidden());
        mvc.perform(jsonRequest(STEP_UP, admin, requestBody(Operation.CREATE_MANAGER, "wrong"))
                        .header("Idempotency-Key", key()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CURRENT_PASSWORD_INVALID"));
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", admin.id()).update();
        mvc.perform(jsonRequest(STEP_UP, admin, request).header("Idempotency-Key", key()))
                .andExpect(status().isForbidden());
        verifyNoInteractions(email);
    }

    @Test
    void privilegedPasswordFailuresShareEmployeeAdmissionLimits() throws Exception {
        var admin = create(UserRole.ADMIN);
        for (int i = 0; i < 3; i++) {
            mvc.perform(jsonRequest(STEP_UP, admin, requestBody(Operation.CREATE_MANAGER, "wrong"))
                            .header("Idempotency-Key", key()))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CURRENT_PASSWORD_INVALID"));
        }
        mvc.perform(jsonRequest(STEP_UP, admin, requestBody(Operation.CREATE_MANAGER, PASSWORD))
                        .header("Idempotency-Key", key()))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_TEMPORARILY_BLOCKED"));
        assertError("AUTHENTICATION_TEMPORARILY_BLOCKED", () -> login.initiateEmployee(admin.loginId(), PASSWORD, ip()));
        verifyNoInteractions(email);
    }

    @Test
    void onlyAdminReceivesTheOtpAndNormalizedRetryReusesThePurposeBoundChallenge(CapturedOutput logs) throws Exception {
        var admin = create(UserRole.ADMIN);
        String key = key();
        UUID reference = start(admin, key, requestBody(Operation.CREATE_MANAGER, PASSWORD));
        String code = deliveredCode();
        assertThat(code).hasSize(8);
        var challenge = reload(reference);
        assertThat(challenge.getPurpose()).isEqualTo(OtpPurpose.ADMIN_CREATE_MANAGER);
        assertThat(challenge.getTargetEmail()).isEqualTo(admin.email());
        assertThat(challenge.getContextPayload()).containsOnlyKeys("version", "authRevision", "targetRole", "binding");
        assertThat(challenge.getContextPayload()).containsEntry("targetRole", "MANAGER");
        assertThat(challenge.getContextPayload().toString()).doesNotContain(code, PASSWORD, key, "target@example.com", "Target Name");
        assertThat(challenge.getIdempotencyKey()).isEqualTo(IdempotencyService.digestKey(key));

        var retry = new java.util.HashMap<>(requestBody(Operation.CREATE_MANAGER, PASSWORD));
        retry.put("email", " TARGET@EXAMPLE.COM ");
        retry.put("loginId", " target-login ");
        retry.put("fullName", " Target Name ");
        assertThat(start(admin, key, retry)).isEqualTo(reference);
        retry.put("fullName", "Another Name");
        mvc.perform(jsonRequest(STEP_UP, admin, retry).header("Idempotency-Key", key))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROVISIONING_CHALLENGE_IN_PROGRESS"));
        verify(email).send(eq(admin.email()), anyString(), anyString());
        verify(email, never()).send(eq("target@example.com"), anyString(), anyString());

        mvc.perform(jsonRequest("/api/v1/auth/employee/verify-second-factor", null,
                        Map.of("challengeId", reference, "code", code)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        verifyOtp(admin, reference, code);
        assertThat(reload(reference).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(logs.getAll()).doesNotContain(PASSWORD, key, code, "target@example.com", "Target Name");
    }

    @Test
    void transactionalConsumptionRejectsWrongOwnerPurposeTargetAndKeyAndHandlesReplay() throws Exception {
        var admin = create(UserRole.ADMIN);
        var stranger = create(UserRole.ADMIN);
        var intent = target(Operation.CREATE_MANAGER, "Target Name");
        String key = key();
        UUID reference = start(admin, key, requestBody(Operation.CREATE_MANAGER, PASSWORD));
        mvc.perform(proof(stranger, reference, deliveredCode())).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        verifyOtp(admin, reference, deliveredCode());

        assertError("INVALID_CHALLENGE", () -> execute(stranger, intent, key, reference, UUID.randomUUID()));
        assertError("INVALID_CHALLENGE",
                () -> execute(admin, target(Operation.CREATE_ADMIN, "Target Name"), key, reference, UUID.randomUUID()));
        assertError("INVALID_CHALLENGE",
                () -> execute(admin, target(Operation.CREATE_MANAGER, "Other Name"), key, reference, UUID.randomUUID()));
        assertError("INVALID_CHALLENGE", () -> execute(admin, intent, key(), reference, UUID.randomUUID()));
        assertThat(reload(reference).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);

        UUID effect = UUID.randomUUID();
        assertThat(execute(admin, intent, key, reference, effect).resultReference()).isEqualTo(effect);
        assertThat(reload(reference).getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
        assertThat(reload(reference).getContextPayload()).isNull();
        assertThat(execute(admin, intent, key, null, UUID.randomUUID()).resultReference()).isEqualTo(effect);
        assertThat(audit(EFFECT, effect)).isEqualTo(1);
        assertError("IDEMPOTENCY_CONFLICT",
                () -> execute(admin, target(Operation.CREATE_MANAGER, "Different Name"), key, reference, UUID.randomUUID()));
        assertError("INVALID_CHALLENGE", () -> execute(admin, intent, key(), reference, UUID.randomUUID()));
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", admin.id()).update();
        assertError("ACCESS_DENIED", () -> execute(admin, intent, key, null, UUID.randomUUID()));
    }

    @Test
    void failedVerificationAuditAndBusinessTransactionRollBackProofAndIdempotency() throws Exception {
        var admin = create(UserRole.ADMIN);
        var intent = target(Operation.CREATE_MANAGER, "Target Name");
        String key = key();
        UUID reference = start(admin, key, requestBody(Operation.CREATE_MANAGER, PASSWORD));
        jdbc.sql("""
                ALTER TABLE audit_log ADD CONSTRAINT chk_test_provisioning_verify
                CHECK (action <> 'OTP_CHALLENGE_VERIFIED') NOT VALID
                """).update();
        try {
            mvc.perform(proof(admin, reference, deliveredCode())).andExpect(status().isServiceUnavailable());
            assertThat(reload(reference).getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
            assertThat(audit("OTP_CHALLENGE_VERIFIED", reload(reference).getId())).isZero();
        } finally {
            jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT chk_test_provisioning_verify").update();
        }
        verifyOtp(admin, reference, deliveredCode());
        UUID effect = UUID.randomUUID();
        assertThatThrownBy(() -> new TransactionTemplate(manager).execute(status ->
                stepUp.executeAuthorized(principal(admin), intent, key, reference, RETENTION, authorizedTarget -> {
                    effect(admin, effect);
                    throw new IllegalStateException("test transaction failure");
                }))).isInstanceOf(IllegalStateException.class);
        assertThat(audit(EFFECT, effect)).isZero();
        assertThat(reload(reference).getStatus()).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(execute(admin, intent, key, reference, effect).resultReference()).isEqualTo(effect);
        assertThat(audit(EFFECT, effect)).isEqualTo(1);
    }

    @Test
    void concurrentVerificationSucceedsOnceAndVerificationCannotBeReplayed() throws Exception {
        var admin = create(UserRole.ADMIN);
        UUID reference = start(admin, key(), requestBody(Operation.CREATE_ADMIN, PASSWORD));
        String code = deliveredCode();
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Integer> operation = () -> {
                await(gate);
                return mvc.perform(proof(admin, reference, code)).andReturn().getResponse().getStatus();
            };
            var first = executor.submit(operation);
            var second = executor.submit(operation);
            gate.countDown();
            assertThat(java.util.List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 400);
        }
        mvc.perform(proof(admin, reference, code)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        assertThat(audit("OTP_CHALLENGE_VERIFIED", reload(reference).getId())).isEqualTo(1);
    }

    @Test
    void protectedOtpAttemptCeilingAndExpiryApplyWithoutIssuingCredentials() throws Exception {
        var admin = create(UserRole.ADMIN);
        UUID attempts = start(admin, key(), requestBody(Operation.CREATE_MANAGER, PASSWORD));
        String code = deliveredCode();
        for (int i = 0; i < 2; i++) {
            mvc.perform(proof(admin, attempts, wrongCode(code))).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_OTP"));
        }
        mvc.perform(proof(admin, attempts, code)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OTP_ATTEMPTS_EXCEEDED"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        assertThat(reload(attempts).getAttemptCount()).isEqualTo(2);
        UUID expired = start(admin, key(), requestBody(Operation.CREATE_ADMIN, PASSWORD));
        clock.advance(120);
        mvc.perform(proof(admin, expired, deliveredCode())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHALLENGE_EXPIRED"));
    }

    @Test
    void authoritativeEmailAndRevisionChangesInvalidatePreviouslyVerifiedProof() throws Exception {
        var admin = create(UserRole.ADMIN);
        String key = key();
        var body = requestBody(Operation.CREATE_MANAGER, PASSWORD);
        UUID reference = start(admin, key, body);
        verifyOtp(admin, reference, deliveredCode());
        jdbc.sql("UPDATE employee SET email = 'new-admin@example.com' WHERE user_account_id = :id")
                .param("id", admin.id()).update();
        assertError("INVALID_CHALLENGE",
                () -> execute(admin, target(Operation.CREATE_MANAGER, "Target Name"), key, reference, UUID.randomUUID()));
        UUID replacement = start(admin, key, body);
        assertThat(replacement).isNotEqualTo(reference);
        assertThat(challenges.findByChallengeReference(reference)).isEmpty();
        verify(email).send(eq("new-admin@example.com"), anyString(), anyString());
    }

    @Test
    void reissueRequiresAnInactivePendingIdentityAndBindsItsCurrentGeneration() throws Exception {
        var admin = create(UserRole.ADMIN);
        var employee = create(UserRole.MANAGER);
        UUID employeeId = employees.findByUserAccountId(employee.id()).orElseThrow().getId();
        var body = Map.<String, Object>of("operation", "REISSUE_INVITATION", "currentPassword", PASSWORD,
                "employeeId", employeeId);
        String key = key();
        mvc.perform(jsonRequest(STEP_UP, admin, body).header("Idempotency-Key", key))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        UUID instance = UUID.randomUUID();
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            accounts.findByIdForUpdate(employee.id()).orElseThrow();
            jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE id = :id").param("id", employeeId).update();
            jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :id").param("id", employee.id()).update();
            jdbc.sql("INSERT INTO pending_employee_provisioning (id, employee_id, generation) VALUES (:id, :employee, 1)")
                    .param("id", instance).param("employee", employeeId).update();
        });
        var target = intents.normalize(Operation.REISSUE_INVITATION, null, null, null, null, employeeId);
        UUID initial = start(admin, key, body);
        assertThat(reload(initial).getContextPayload()).containsEntry("employeeId", employeeId.toString())
                .containsEntry("targetRole", "MANAGER");
        verifyOtp(admin, initial, deliveredCode());
        jdbc.sql("UPDATE pending_employee_provisioning SET generation = 2 WHERE id = :id")
                .param("id", instance).update();
        assertError("INVALID_CHALLENGE", () -> execute(admin, target, key, initial, UUID.randomUUID()));
        UUID current = start(admin, key, body);
        assertThat(current).isNotEqualTo(initial);
        verifyOtp(admin, current, deliveredCode());
        UUID effect = UUID.randomUUID();
        assertThat(execute(admin, target, key, current, effect).resultReference()).isEqualTo(effect);
        jdbc.sql("DELETE FROM pending_employee_provisioning WHERE id = :id").param("id", instance).update();
        assertThat(execute(admin, target, key, null, UUID.randomUUID()).resultReference()).isEqualTo(effect);
    }

    @Test
    void deliveryFailureLeavesDurableStateAndResendPreservesExpiryAndAttempts() throws Exception {
        var admin = create(UserRole.ADMIN);
        String key = key();
        var to = new AtomicReference<String>();
        doThrow(new EmailDeliveryException()).doAnswer(call -> {
            assertOutsideTransaction();
            to.set(call.getArgument(0));
            return null;
        }).when(email).send(anyString(), anyString(), anyString());
        mvc.perform(jsonRequest(STEP_UP, admin, requestBody(Operation.CREATE_MANAGER, PASSWORD)).header("Idempotency-Key", key))
                .andExpect(status().isServiceUnavailable());
        UUID reference = jdbc.sql("SELECT challenge_reference FROM otp_challenge WHERE user_account_id = :id")
                .param("id", admin.id()).query(UUID.class).single();
        var before = reload(reference);
        assertThat(before.getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        clock.advance(61);
        mvc.perform(request(STEP_UP + "/" + reference + "/resend", admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.challengeId").value(reference.toString()));
        assertThat(to).hasValue(admin.email());
        var after = reload(reference);
        assertThat(after.getExpiresAt()).isEqualTo(before.getExpiresAt());
        assertThat(after.getAttemptCount()).isEqualTo(before.getAttemptCount());
        assertThat(after.getCodeHash()).isNotEqualTo(before.getCodeHash());
    }

    @Test
    void redisFailurePreventsVerificationAndResendWithoutChangingTheChallenge() throws Exception {
        var admin = create(UserRole.ADMIN);
        UUID reference = start(admin, key(), requestBody(Operation.CREATE_MANAGER, PASSWORD));
        String code = deliveredCode();
        var before = reload(reference);
        try {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "7000", "ALL").getExitCode()).isZero();
            mvc.perform(proof(admin, reference, code)).andExpect(status().isServiceUnavailable());
            mvc.perform(request(STEP_UP + "/" + reference + "/resend", admin)).andExpect(status().isServiceUnavailable());
        } finally {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        assertThat(reload(reference).getCodeHash()).isEqualTo(before.getCodeHash());
        assertThat(reload(reference).getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(reload(reference).getAttemptCount()).isZero();
        verifyOtp(admin, reference, code);
    }

    @Test
    void changingTheStoredFingerprintInvalidatesAnOtherwiseCorrectOtp() throws Exception {
        var admin = create(UserRole.ADMIN);
        UUID reference = start(admin, key(), requestBody(Operation.CREATE_MANAGER, PASSWORD));
        jdbc.sql("UPDATE otp_challenge SET request_fingerprint = :changed WHERE challenge_reference = :ref")
                .param("changed", "f".repeat(64)).param("ref", reference).update();
        mvc.perform(proof(admin, reference, deliveredCode())).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        assertThat(reload(reference).getAttemptCount()).isZero();
    }

    @Test
    void upgradesV26ToV29WithExistingCredentialsCustomerAndAuthenticationEvidence() {
        String schema = "provisioning_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        var configuration = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            configuration.target("26").load().migrate();
            String history = "SELECT version, checksum FROM " + schema
                    + ".flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank";
            var baseline = jdbc.sql(history).query().listOfRows();
            assertThat(baseline).hasSize(26);
            UUID admin = UUID.randomUUID();
            UUID customer = UUID.randomUUID();
            String oldPassword = "local fixture";
            var hash = encoder.encode(oldPassword);
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                jdbc.sql("SET LOCAL search_path TO " + schema).update();
                jdbc.sql("""
                        INSERT INTO user_account (id, login_id, password_hash, role, status, created_at, updated_at)
                        VALUES (:admin, 'upgrade-admin', :hash, 'ADMIN', 'ACTIVE', now(), now()),
                               (:customer, 'upgrade-customer', :hash, 'CUSTOMER', 'ACTIVE', now(), now())
                        """).param("admin", admin).param("customer", customer).param("hash", hash).update();
                jdbc.sql("""
                        INSERT INTO employee (id, user_account_id, user_account_role, employee_number,
                            full_name, email, status, created_at, updated_at)
                        VALUES (:id, :admin, 'ADMIN', 'UPGRADE-ADMIN', 'Upgrade Admin', 'admin@example.test', 'ACTIVE', now(), now())
                        """).param("id", UUID.randomUUID()).param("admin", admin).update();
                jdbc.sql("""
                        INSERT INTO customer (id, user_account_id, full_name, date_of_birth, email, phone_number,
                            address_line1, city, state, postal_code, country, created_at, updated_at)
                        VALUES (:id, :account, 'Upgrade Customer', DATE '1990-01-01', 'upgrade@example.test', '9876543000',
                            'Fixture Address', 'Pune', 'Maharashtra', '411001', 'IN', now(), now())
                        """).param("id", UUID.randomUUID()).param("account", customer).update();
                jdbc.sql("""
                        INSERT INTO otp_challenge (id, challenge_reference, user_account_id, purpose, target_email,
                            context_payload, code_hash, expires_at, status, attempt_count, created_at, updated_at, last_code_issued_at)
                        VALUES (:id, :ref, :account, 'CHANGE_PASSWORD', 'upgrade@example.test',
                            jsonb_build_object('passwordChangeBindingVersion', 1, 'authRevision', 2, 'passwordBinding', :digest),
                            :digest, now() + interval '5 minutes', 'PENDING', 0, now(), now(), now())
                        """).param("id", UUID.randomUUID()).param("ref", UUID.randomUUID()).param("account", customer)
                        .param("digest", "a".repeat(64)).update();
            });
            var originals = upgradeSnapshot(schema);

            var current = configuration.target("29").load();
            assertThat(current.migrate().migrationsExecuted).isEqualTo(3);
            current.validate();
            assertThat(current.info().current().getVersion().getVersion()).isEqualTo("29");
            assertThat(jdbc.sql(history).query().listOfRows().subList(0, 26)).isEqualTo(baseline);
            assertThat(upgradeSnapshot(schema)).isEqualTo(originals);
            String migrated = jdbc.sql("SELECT password_hash FROM " + schema + ".user_account WHERE id = :id")
                    .param("id", admin).query(String.class).single();
            assertThat(encoder.matches(oldPassword, migrated)).isTrue();
            for (String table : java.util.List.of("pending_employee_provisioning", "employee_invitation")) {
                assertThat(jdbc.sql("SELECT count(*) FROM " + schema + "." + table).query(Long.class).single()).isZero();
            }
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private java.util.List<java.util.List<Map<String, Object>>> upgradeSnapshot(String schema) {
        return java.util.List.of("employee", "user_account", "customer", "otp_challenge").stream()
                .map(table -> jdbc.sql("SELECT * FROM " + schema + "." + table + " ORDER BY id").query().listOfRows()).toList();
    }

    @Test
    void migrationRequiresStepUpFingerprintAndKeyDigestAndLeavesGenericOtpBindingIntact() throws Exception {
        var admin = create(UserRole.ADMIN);
        UUID reference = start(admin, key(), requestBody(Operation.CREATE_ADMIN, PASSWORD));
        assertThatThrownBy(() -> jdbc.sql("UPDATE otp_challenge SET idempotency_key = NULL WHERE challenge_reference = :ref")
                .param("ref", reference).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE otp_challenge SET request_fingerprint = 'invalid' WHERE challenge_reference = :ref")
                .param("ref", reference).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(reload(reference).getPurpose()).isEqualTo(OtpPurpose.ADMIN_CREATE_ADMIN);
    }

    private IdempotencyService.Result execute(Fixture admin, Target target, String key, UUID reference, UUID effect) {
        return new TransactionTemplate(manager).execute(status -> stepUp.executeAuthorized(principal(admin), target,
                key, reference, RETENTION, authorizedTarget -> {
                    assertThat(authorizedTarget).isSameAs(target);
                    return effect(admin, effect);
                }));
    }

    private UUID effect(Fixture admin, UUID id) {
        auditRecorder.recordActorEvent(admin.id(), "ADMIN", null, EFFECT, "USER_ACCOUNT", id.toString());
        return id;
    }

    private static AuthenticatedIdentity principal(Fixture owner) {
        return new Actor(owner.id(), owner.role().name());
    }

    private Target target(Operation operation, String name) {
        return intents.normalize(operation, "target-login", "EMP-TARGET", name, "target@example.com", null);
    }

    private UUID start(Fixture admin, String key, Map<String, Object> body) throws Exception {
        MvcResult result = mvc.perform(jsonRequest(STEP_UP, admin, body).header("Idempotency-Key", key))
                .andExpect(status().isAccepted()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.accessToken").doesNotExist()).andReturn();
        JsonNode response = json.readTree(result.getResponse().getContentAsByteArray());
        return UUID.fromString(response.path("challengeId").stringValue());
    }

    private void verifyOtp(Fixture admin, UUID reference, String code) throws Exception {
        mvc.perform(proof(admin, reference, code)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VERIFIED"))
                .andExpect(jsonPath("$.accessToken").doesNotExist())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    private MockHttpServletRequestBuilder proof(Fixture actor, UUID reference, String code) {
        return jsonRequest(STEP_UP + "/" + reference + "/verify", actor, Map.of("code", code));
    }

    private MockHttpServletRequestBuilder jsonRequest(String path, Fixture actor, Map<String, Object> body) {
        return request(path, actor).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
    }

    private MockHttpServletRequestBuilder request(String path, Fixture actor) {
        var request = post(path).with(value -> {
            value.setRemoteAddr(ip());
            return value;
        });
        if (actor != null) {
            request.header(HttpHeaders.AUTHORIZATION,
                    "Bearer " + tokens.issueAccessToken(actor.id(), actor.role()).tokenValue());
        }
        return request;
    }

    private OtpChallenge reload(UUID reference) {
        return challenges.findByChallengeReference(reference).orElseThrow();
    }

    private static Map<String, Object> requestBody(Operation operation, String password) {
        return Map.of("operation", operation.name(), "currentPassword", password, "loginId", "target-login",
                "employeeNumber", "EMP-TARGET", "fullName", "Target Name", "email", "target@example.com");
    }

    private static String key() { return UUID.randomUUID().toString(); }

    private record Actor(UUID userId, String role) implements AuthenticatedIdentity {
        @Override public String getName() { return userId.toString(); }
    }
}
