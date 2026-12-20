package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.application.identity.ManagerIdentityService;
import com.apexbank.modules.auth.application.otp.ProvisioningStepUpOperations;
import com.apexbank.modules.auth.application.provisioning.ProvisioningIntent;
import com.apexbank.modules.auth.application.provisioning.ProvisioningIntent.Operation;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.AuthenticationPasswordHash;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.infrastructure.security.invitation.EmployeeInvitationSecrets;
import com.apexbank.modules.auth.infrastructure.security.invitation.EmployeeInvitationSecrets.Binding;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(OutputCaptureExtension.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class EmployeeProvisioningIntegrationTest extends LoginCompletionFixture {
    private static final String MANAGERS = "/api/v1/admin/managers";
    private static final String ADMINS = "/api/v1/admin/admins";

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired TokenOperations tokens;
    @Autowired ProvisioningStepUpOperations stepUp;
    @Autowired ProvisioningIntent intents;
    @Autowired ManagerIdentityService managers;
    @Autowired EmployeeInvitationSecrets secrets;

    @DynamicPropertySource
    static void activate(DynamicPropertyRegistry properties) {
        properties.add("apexbank.auth.employee-security.http-enabled", () -> true);
        properties.add("apexbank.auth.session.enabled", () -> true);
        properties.add("apexbank.auth.session.rate-limit.hmac-key",
                () -> "R0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0c=");
        properties.add("apexbank.auth.session.rate-limit.max-requests", () -> 30);
        properties.add("apexbank.auth.session.rate-limit.window", () -> "1m");
    }

    @BeforeEach
    void stubInvitationDeliverySeparatelyFromOtp() {
        doAnswer(call -> {
            assertOutsideTransaction();
            return null;
        }).when(email).send(anyString(), eq("Apex Bank employee invitation"), anyString());
    }

    @Test
    void createsInactiveManagerAndAdminAndEmailsOnlyTheBoundInvitationAfterCommit(CapturedOutput logs) throws Exception {
        var actor = create(UserRole.ADMIN);
        for (Operation operation : List.of(Operation.CREATE_MANAGER, Operation.CREATE_ADMIN)) {
            var fields = data();
            var proof = verifyProof(actor, operation, fields);
            var recipient = fields.get("email");
            var mail = new AtomicReference<String>();
            doAnswer(call -> {
                assertOutsideTransaction();
                assertThat(count("employee_invitation", "email", recipient)).isEqualTo(1);
                mail.set(call.getArgument(2));
                return null;
            }).when(email).send(eq(recipient), anyString(), anyString());

            var reply = mvc.perform(createRequest(actor, operation, fields, proof, true))
                    .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING_CREDENTIALS"))
                    .andExpect(jsonPath("$.role").value(operation.creationRole().name()))
                    .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE)).andReturn();
            var body = json.readTree(reply.getResponse().getContentAsByteArray());
            var employeeId = UUID.fromString(body.path("employeeId").stringValue());
            var accountId = UUID.fromString(body.path("userId").stringValue());
            var account = accounts.findById(accountId).orElseThrow();
            var employee = employees.findById(employeeId).orElseThrow();
            assertThat(account.getStatus().name()).isEqualTo("INACTIVE");
            assertThat(employee.getStatus().name()).isEqualTo("INACTIVE");
            assertThat(account.getRole()).isEqualTo(operation.creationRole());
            assertThat(account.getLastLoginAt()).isNull();
            assertThat(AuthenticationPasswordHash.supports(account.getPasswordHash())).isTrue();
            assertThat(encoder.matches(PASSWORD, account.getPasswordHash())).isFalse();
            assertThat(count("customer", "user_account_id", accountId)).isZero();
            assertThat(count("pending_employee_provisioning", "employee_id", employeeId)).isEqualTo(1);
            assertThat(audit(operation.creationRole() == UserRole.MANAGER ? "MANAGER_CREATED" : "ADMIN_CREATED",
                    employeeId)).isEqualTo(1);
            assertThat(challenges.findByChallengeReference(proof.reference()).orElseThrow().getStatus())
                    .isEqualTo(OtpChallengeStatus.CONSUMED);

            var row = jdbc.sql("SELECT * FROM employee_invitation WHERE employee_id = :employee")
                    .param("employee", employeeId).query().singleRow();
            var token = Pattern.compile("Setup credential: ([A-Za-z0-9_-]{43})").matcher(mail.get());
            assertThat(token.find()).isTrue();
            var reference = (UUID) row.get("reference");
            var binding = new Binding(reference, (UUID) row.get("pending_id"), employeeId, accountId, account.getRole(),
                    recipient, account.getAuthRevision(), 1);
            assertThat(secrets.matches(binding, token.group(1), row.get("secret_digest").toString())).isTrue();
            assertThat(secrets.matches(new Binding(reference, binding.pendingId(), employeeId, accountId,
                    account.getRole(), recipient, account.getAuthRevision() + 1, 1), token.group(1),
                    row.get("secret_digest").toString())).isFalse();
            assertThat(Duration.between(((java.sql.Timestamp) row.get("issued_at")).toInstant(),
                    ((java.sql.Timestamp) row.get("expires_at")).toInstant())).isEqualTo(Duration.ofHours(24));
            assertThat(row.toString()).doesNotContain(token.group(1));
            assertThat(body.toString()).doesNotContain(token.group(1), reference.toString(), "secret", "password", "digest");
            assertThat(logs.getAll()).doesNotContain(token.group(1));
            assertError("AUTHENTICATION_FAILED", () -> login.initiateEmployee(fields.get("loginId"), token.group(1), ip()));
            if (operation == Operation.CREATE_MANAGER) {
                assertThat(new TransactionTemplate(manager).execute(status ->
                        managers.lockAssignmentEligibleManager(employeeId)).isEmpty()).isTrue();
            }
        }
    }

    @Test
    void rejectsUnauthenticatedUsersAndNonAdminRolesAndProtectedJsonFields() throws Exception {
        var fields = data();
        var fake = new Proof(key(), UUID.randomUUID());
        mvc.perform(createRequest(null, Operation.CREATE_MANAGER, fields, fake, true)).andExpect(status().isUnauthorized());
        for (UserRole role : List.of(UserRole.CUSTOMER, UserRole.MANAGER)) {
            mvc.perform(createRequest(create(role), Operation.CREATE_ADMIN, fields, fake, true))
                    .andExpect(status().isForbidden());
        }
        var actor = create(UserRole.ADMIN);
        for (String field : List.of("role", "status", "password", "phoneNumber", "customerProfile")) {
            var bad = new HashMap<>(fields);
            bad.put(field, "unexpected");
            mvc.perform(createRequest(actor, Operation.CREATE_MANAGER, bad, fake, true)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST_BODY"));
        }
        mvc.perform(createRequest(actor, Operation.CREATE_MANAGER, fields, fake, true)
                .header("Origin", "https://other.example")).andExpect(status().isForbidden());
    }

    @Test
    void managerActivationRequiresItsSeparateOptIn() throws Exception {
        var actor = create(UserRole.ADMIN);
        mvc.perform(post(MANAGERS + "/" + UUID.randomUUID() + "/activation").contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issueAccessToken(actor.id(), actor.role()).tokenValue())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .content("""
                                {"reason":"Synthetic activation"}
                                """))
                .andExpect(status().isForbidden());
    }

    @Test
    void enforcesTheExactVerifiedPurposeAndCurrentAdminEligibility() throws Exception {
        var actor = create(UserRole.ADMIN);
        var fields = data();
        var proof = begin(actor, Operation.CREATE_MANAGER, fields);
        mvc.perform(createRequest(actor, Operation.CREATE_MANAGER, fields, proof, true))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        confirm(actor, proof);
        mvc.perform(createRequest(actor, Operation.CREATE_ADMIN, fields, proof, true))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", actor.id()).update();
        mvc.perform(createRequest(actor, Operation.CREATE_MANAGER, fields, proof, true)).andExpect(status().isForbidden());
        assertThat(count("user_account", "login_id", fields.get("loginId"))).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"loginId", "employeeNumber", "email"})
    void duplicateIdentityRollsBackProofAndLeavesNoIdempotencyOrInvitation(String field) throws Exception {
        var actor = create(UserRole.ADMIN);
        var existing = create(field.equals("loginId") ? UserRole.CUSTOMER : UserRole.MANAGER);
        var fields = new HashMap<>(data());
        String collision = switch (field) {
            case "loginId" -> existing.loginId();
            case "employeeNumber" -> employees.findByUserAccountId(existing.id()).orElseThrow().getEmployeeNumber();
            default -> existing.email().toUpperCase(java.util.Locale.ROOT);
        };
        fields.put(field, collision);
        var proof = verifyProof(actor, Operation.CREATE_ADMIN, fields);
        mvc.perform(createRequest(actor, Operation.CREATE_ADMIN, fields, proof, true))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("EMPLOYEE_IDENTITY_CONFLICT"));
        assertThat(challenges.findByChallengeReference(proof.reference()).orElseThrow().getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(count("idempotency_record", "user_account_id", actor.id())).isZero();
        assertThat(count("employee_invitation", "email", fields.get("email").toLowerCase(java.util.Locale.ROOT))).isZero();
        assertThat(accounts.findById(existing.id()).orElseThrow().getRole()).isEqualTo(existing.role());
    }

    @Test
    void replayReturnsOriginalResultWithoutResendingAndChangedRequestConflicts() throws Exception {
        var actor = create(UserRole.ADMIN);
        var fields = data();
        var proof = verifyProof(actor, Operation.CREATE_MANAGER, fields);
        var first = mvc.perform(createRequest(actor, Operation.CREATE_MANAGER, fields, proof, true))
                .andExpect(status().isCreated()).andReturn();
        var normalized = new HashMap<>(fields);
        normalized.put("email", " " + fields.get("email").toUpperCase(java.util.Locale.ROOT) + " ");
        var replay = mvc.perform(createRequest(actor, Operation.CREATE_MANAGER, normalized, proof, false))
                .andExpect(status().isCreated()).andReturn();
        assertThat(replay.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        normalized.put("fullName", "Changed Name");
        mvc.perform(createRequest(actor, Operation.CREATE_MANAGER, normalized, proof, false))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        verify(email, times(1)).send(eq(fields.get("email")), anyString(), anyString());
        assertThat(count("employee_invitation", "email", fields.get("email"))).isEqualTo(1);
    }

    @Test
    void concurrentRequestsWithTheSameProofHaveOneCommittedEffect() throws Exception {
        var actor = create(UserRole.ADMIN);
        var fields = data();
        var proof = verifyProof(actor, Operation.CREATE_ADMIN, fields);
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<String> submit = () -> {
                await(gate);
                return mvc.perform(createRequest(actor, Operation.CREATE_ADMIN, fields, proof, true))
                        .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
            };
            var one = pool.submit(submit);
            var two = pool.submit(submit);
            gate.countDown();
            assertThat(one.get(25, TimeUnit.SECONDS)).isEqualTo(two.get(25, TimeUnit.SECONDS));
        }
        assertThat(count("user_account", "login_id", fields.get("loginId"))).isEqualTo(1);
        assertThat(count("employee_invitation", "email", fields.get("email"))).isEqualTo(1);
        assertThat(audit("OTP_CHALLENGE_CONSUMED", challenges.findByChallengeReference(proof.reference()).orElseThrow().getId()))
                .isEqualTo(1);
        verify(email, times(1)).send(eq(fields.get("email")), anyString(), anyString());
    }

    @Test
    void concurrentAdminsCannotProvisionTheSameIdentityTwice() throws Exception {
        var firstAdmin = create(UserRole.ADMIN);
        var secondAdmin = create(UserRole.ADMIN);
        var fields = data();
        var firstProof = verifyProof(firstAdmin, Operation.CREATE_MANAGER, fields);
        var secondProof = verifyProof(secondAdmin, Operation.CREATE_MANAGER, fields);
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                await(gate);
                return mvc.perform(createRequest(firstAdmin, Operation.CREATE_MANAGER, fields, firstProof, true))
                        .andReturn().getResponse();
            });
            var second = pool.submit(() -> {
                await(gate);
                return mvc.perform(createRequest(secondAdmin, Operation.CREATE_MANAGER, fields, secondProof, true))
                        .andReturn().getResponse();
            });
            gate.countDown();
            var one = first.get(25, TimeUnit.SECONDS);
            var two = second.get(25, TimeUnit.SECONDS);
            assertThat(List.of(one.getStatus(), two.getStatus())).containsExactlyInAnyOrder(201, 409);
            var conflict = one.getStatus() == 409 ? one : two;
            var unusedProof = one.getStatus() == 409 ? firstProof : secondProof;
            assertThat(json.readTree(conflict.getContentAsByteArray()).path("code").asString())
                    .isEqualTo("EMPLOYEE_IDENTITY_CONFLICT");
            assertThat(challenges.findByChallengeReference(unusedProof.reference()).orElseThrow().getStatus())
                    .isEqualTo(OtpChallengeStatus.VERIFIED);
        }
        assertThat(count("user_account", "login_id", fields.get("loginId"))).isEqualTo(1);
        assertThat(count("employee_invitation", "email", fields.get("email"))).isEqualTo(1);
        verify(email, times(1)).send(eq(fields.get("email")), anyString(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"claim", "proof", "account", "employee", "pending", "invitation", "audit", "completion"})
    void persistenceFailureRollsBackAllWritesAndAllowsRetry(String failure) throws Exception {
        var actor = create(UserRole.ADMIN);
        var fields = data();
        var proof = verifyProof(actor, Operation.CREATE_MANAGER, fields);
        var boundary = switch (failure) {
            case "claim" -> new Boundary("idempotency_record", "status <> 'PROCESSING'");
            case "proof" -> new Boundary("otp_challenge", "status <> 'CONSUMED'");
            case "account" -> new Boundary("user_account", "status <> 'INACTIVE'");
            case "employee" -> new Boundary("employee", "status <> 'INACTIVE'");
            case "pending" -> new Boundary("pending_employee_provisioning", "generation <> 1");
            case "invitation" -> new Boundary("employee_invitation", "generation <> 1");
            case "audit" -> new Boundary("audit_log", "action <> 'MANAGER_CREATED'");
            case "completion" -> new Boundary("idempotency_record", "status <> 'COMPLETED'");
            default -> throw new IllegalArgumentException(failure);
        };
        jdbc.sql("ALTER TABLE " + boundary.table() + " ADD CONSTRAINT test_provisioning_failure CHECK ("
                + boundary.predicate() + ") NOT VALID").update();
        try {
            mvc.perform(createRequest(actor, Operation.CREATE_MANAGER, fields, proof, true))
                    .andExpect(status().isServiceUnavailable());
            assertThat(count("user_account", "login_id", fields.get("loginId"))).isZero();
            assertThat(count("employee", "employee_number", fields.get("employeeNumber"))).isZero();
            assertThat(count("employee_invitation", "email", fields.get("email"))).isZero();
            assertThat(count("idempotency_record", "user_account_id", actor.id())).isZero();
            assertThat(challenges.findByChallengeReference(proof.reference()).orElseThrow().getStatus())
                    .isEqualTo(OtpChallengeStatus.VERIFIED);
            verify(email, never()).send(eq(fields.get("email")), anyString(), anyString());
        } finally {
            jdbc.sql("ALTER TABLE " + boundary.table() + " DROP CONSTRAINT test_provisioning_failure").update();
        }
        mvc.perform(createRequest(actor, Operation.CREATE_MANAGER, fields, proof, true)).andExpect(status().isCreated());
    }

    @Test
    void ambiguousEmailOutcomeKeepsCommittedCreationAndReplayDoesNotRedeliver() throws Exception {
        var actor = create(UserRole.ADMIN);
        var fields = data();
        var proof = verifyProof(actor, Operation.CREATE_MANAGER, fields);
        doThrow(new EmailDeliveryException()).when(email).send(eq(fields.get("email")), anyString(), anyString());
        var first = mvc.perform(createRequest(actor, Operation.CREATE_MANAGER, fields, proof, true))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.delivery").doesNotExist()).andReturn();
        var replay = mvc.perform(createRequest(actor, Operation.CREATE_MANAGER, fields, proof, false))
                .andExpect(status().isCreated()).andReturn();
        assertThat(replay.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        assertThat(count("employee_invitation", "email", fields.get("email"))).isEqualTo(1);
        verify(email, times(1)).send(eq(fields.get("email")), anyString(), anyString());
    }

    @Test
    void submissionFailsClosedWhenRedisIsUnavailable() throws Exception {
        var actor = create(UserRole.ADMIN);
        var fields = data();
        var proof = verifyProof(actor, Operation.CREATE_MANAGER, fields);
        try {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "5000", "ALL").getExitCode()).isZero();
            mvc.perform(createRequest(actor, Operation.CREATE_MANAGER, fields, proof, true))
                    .andExpect(status().isServiceUnavailable());
        } finally {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        assertThat(count("user_account", "login_id", fields.get("loginId"))).isZero();
        assertThat(challenges.findByChallengeReference(proof.reference()).orElseThrow().getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);
    }

    private Proof verifyProof(Fixture actor, Operation operation, Map<String, String> fields) {
        var proof = begin(actor, operation, fields);
        confirm(actor, proof);
        return proof;
    }

    private Proof begin(Fixture actor, Operation operation, Map<String, String> fields) {
        var target = intents.normalize(operation, fields.get("loginId"), fields.get("employeeNumber"),
                fields.get("fullName"), fields.get("email"), null);
        String key = key();
        return new Proof(key, stepUp.start(principal(actor), PASSWORD, target, key, ip()).challengeId());
    }

    private void confirm(Fixture actor, Proof proof) {
        stepUp.verify(principal(actor), proof.reference(), deliveredCode(), ip());
    }

    private MockHttpServletRequestBuilder createRequest(Fixture actor, Operation operation, Map<String, String> fields,
                                                         Proof proof, boolean includeProof) {
        var body = new HashMap<>(fields);
        if (includeProof) body.put("verificationChallengeId", proof.reference().toString());
        var request = post(operation == Operation.CREATE_MANAGER ? MANAGERS : ADMINS)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))
                .header("Idempotency-Key", proof.key())
                .with(raw -> { raw.setRemoteAddr(ip()); return raw; });
        return actor == null ? request : request.header(HttpHeaders.AUTHORIZATION,
                "Bearer " + tokens.issueAccessToken(actor.id(), actor.role()).tokenValue());
    }

    private long count(String table, String field, Object value) {
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE " + field + " = :value")
                .param("value", value).query(Long.class).single();
    }

    private static Map<String, String> data() {
        String suffix = UUID.randomUUID().toString();
        return Map.of("loginId", "target-" + suffix, "employeeNumber", "EMP-" + suffix.substring(0, 20),
                "fullName", "Target Employee", "email", suffix + "@example.com");
    }

    private static String key() { return UUID.randomUUID().toString(); }
    private static AuthenticatedIdentity principal(Fixture account) {
        return new Actor(account.id(), account.role().name());
    }

    private record Boundary(String table, String predicate) { }
    private record Proof(String key, UUID reference) { }
    private record Actor(UUID userId, String role) implements AuthenticatedIdentity {
        @Override public String getName() { return userId.toString(); }
    }
}
