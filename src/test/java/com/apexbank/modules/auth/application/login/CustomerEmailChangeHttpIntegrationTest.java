package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.redis.RedisStringStore;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestPropertySource(properties = {
        "server.forward-headers-strategy=none",
        "apexbank.auth.email-change.http-enabled=true",
        "apexbank.customer.profile.http-enabled=true",
        "apexbank.auth.otp.http-enabled=true",
        "apexbank.auth.login.http-enabled=true",
        "apexbank.auth.password-change.http-enabled=true",
        "apexbank.auth.recovery.http-enabled=true",
        "apexbank.auth.recovery.worker-enabled=false",
        "apexbank.auth.session.enabled=true",
        "apexbank.auth.session.http-enabled=true",
        "apexbank.auth.session.rate-limit.hmac-key=R0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0c=",
        "apexbank.auth.session.rate-limit.max-requests=10",
        "apexbank.auth.session.rate-limit.window=1m",
        "apexbank.auth.registration.initial-marketing-email-enabled=false",
        "apexbank.auth.registration.initial-non-critical-telegram-enabled=true",
        "apexbank.auth.registration.idempotency-retention=10m",
        "apexbank.upi.bank-suffix=upi-test"
})
class CustomerEmailChangeHttpIntegrationTest extends LoginCompletionFixture {
    private static final String PROFILE = "/api/v1/customers/me";
    private static final String EMAIL = PROFILE + "/email";
    private static final String START = EMAIL + "/change";
    private static final String AUTH = "/api/v1/auth";
    private static final String CHALLENGES = AUTH + "/challenges";
    private static final String AUDIT = "CUSTOMER_PRIMARY_EMAIL_CHANGED";
    private static final AtomicInteger REGISTRATION_PHONES = new AtomicInteger(100_000_000);

    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired TokenOperations tokens;
    @Autowired RedisStringStore redis;
    @MockitoSpyBean AuditRecorder audits;
    @MockitoSpyBean CustomerIdentityService customerSpied;

    @Test
    void completesThroughRegistrationAndLoginAndAppliesTheSessionConsequences() throws Exception {
        var owner = register("original-" + UUID.randomUUID() + "@example.com");
        String target = newTarget();
        var session = login(owner);
        String bearer = session.bearer();
        var before = state(owner);
        assertThat(before.upi()).isNotBlank();

        clearInvocations(email);
        var first = initiate(bearer, " " + target.toUpperCase(Locale.ROOT) + " ");
        assertThat(first.propertyNames()).containsExactlyInAnyOrder("status", "challengeId", "expiresAt", "codeLength", "serverTime", "resendAvailableAt");
        assertThat(first.path("status").stringValue()).isEqualTo("VERIFICATION_REQUIRED");
        verify(email).send(eq(owner.email()), anyString(), anyString());
        var second = verifyCode(bearer, id(first), deliveredCode());
        assertThat(second.path("purpose").stringValue()).isEqualTo("CUSTOMER_EMAIL_CHANGE_NEW");
        assertThat(second.path("status").stringValue()).isEqualTo("NEW_EMAIL_VERIFICATION_REQUIRED");
        assertThat(second.path("expiresAt").isString()).isTrue();
        verify(email).send(eq(target), anyString(), anyString());
        redis.delete("apexbank:otp:active:" + id(second));
        assertThat(verifyCode(bearer, id(second), deliveredCode()).path("status").stringValue()).isEqualTo("VERIFIED");
        assertThat(state(owner)).isEqualTo(before);

        clock.advance(1);
        complete(bearer, " " + target.toUpperCase(Locale.ROOT) + " ", id(second))
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE)).andExpect(content().string(""));
        var after = state(owner);
        assertThat(after.email()).isEqualTo(target);
        assertThat(after.revision()).isEqualTo(before.revision() + 1);
        assertThat(after.otherProfile()).isEqualTo(before.otherProfile());
        assertThat(after.destinationRevision()).isNotEqualTo(before.destinationRevision());
        assertThat(after.preferences()).isEqualTo(before.preferences());
        assertThat(after.upi()).isEqualTo(before.upi());
        assertThat(after.updatedAt().toInstant()).isEqualTo(clock.instant());
        assertThat(audit(AUDIT, before.customerId())).isOne();
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.EMAIL_CHANGED, before.customerId(), owner.id());
        assertThat(stored(id(second))).isEqualTo(OtpChallengeStatus.CONSUMED);

        mvc.perform(get(PROFILE).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(target)).andExpect(jsonPath("$.userId").value(owner.loginId()));
        mvc.perform(post(AUTH + "/refresh").header("X-ApexBank-Session", "1")
                        .header(HttpHeaders.COOKIE, session.cookie()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_REFRESH_TOKEN"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));

        clearInvocations(email);
        login(owner);
        verify(email).send(eq(target), anyString(), anyString());
        clearInvocations(email);
        mvc.perform(jsonPost(AUTH + "/forgot-password", json.writeValueAsString(Map.of("loginId", owner.loginId()))))
                .andExpect(status().isAccepted());
        verify(email).send(eq(target), anyString(), anyString());
        var nextOwner = register(owner.email());
        assertThat(nextOwner.id()).isNotEqualTo(owner.id());
        assertThat(state(nextOwner).email()).isEqualTo(owner.email());

        clock.advance(299);
        mvc.perform(get(PROFILE).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isUnauthorized());
    }

    @Test
    void requiresTheExactAuthorizedTargetAndAVerifiedSecondStage() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        String target = newTarget();
        var before = state(owner);
        UUID first = id(initiate(bearer, target));
        complete(bearer, target, first).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));

        UUID second = id(verifyCode(bearer, first, deliveredCode()));
        complete(bearer, target, second).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EMAIL_VERIFICATION_REQUIRED"));

        verifyCode(bearer, second, deliveredCode());
        complete(bearer, newTarget(), second).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        var stranger = create(UserRole.CUSTOMER);
        complete(access(stranger, UserRole.CUSTOMER), target, second).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        assertThat(stored(second)).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(state(owner)).isEqualTo(before);

        complete(bearer, target, second).andExpect(status().isNoContent());
        complete(bearer, target, second).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHALLENGE_ALREADY_CONSUMED"));
        assertThat(state(owner).revision()).isEqualTo(before.revision() + 1);
        assertThat(audit(AUDIT, before.customerId())).isOne();
    }

    @Test
    void turnsAwayAnonymousAndCrossOriginChallengeRequestsEvenWithPublicOtpRoutesEnabled() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        UUID approved = verifiedChange(bearer, newTarget());
        String target = newTarget();
        String startBody = json.writeValueAsString(Map.of("newEmail", target));
        mvc.perform(jsonPost(START, startBody)).andExpect(status().isUnauthorized());
        mvc.perform(put(EMAIL).contentType(MediaType.APPLICATION_JSON).content(completionBody(target, approved)))
                .andExpect(status().isUnauthorized());
        mvc.perform(jsonPost(START, startBody).header(HttpHeaders.AUTHORIZATION, bearer)
                        .header(HttpHeaders.ORIGIN, "https://other.example"))
                .andExpect(status().isForbidden());
        mvc.perform(completionRequest(bearer, target, approved).header("Sec-Fetch-Site", "cross-site"))
                .andExpect(status().isForbidden());

        var other = create(UserRole.CUSTOMER);
        String otherBearer = access(other, UserRole.CUSTOMER);
        UUID pending = id(initiate(otherBearer, target));
        String code = deliveredCode();
        mvc.perform(verificationRequest(pending, code)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        mvc.perform(verificationRequest(pending, code).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        mvc.perform(verificationRequest(pending, code).header(HttpHeaders.AUTHORIZATION, otherBearer)
                        .header(HttpHeaders.ORIGIN, "https://other.example"))
                .andExpect(status().isForbidden());
        mvc.perform(post(CHALLENGES + "/" + pending + "/resend")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        mvc.perform(post(CHALLENGES + "/" + pending + "/resend").header(HttpHeaders.AUTHORIZATION, otherBearer)
                        .header("Sec-Fetch-Site", "cross-site"))
                .andExpect(status().isForbidden());
        mvc.perform(post(CHALLENGES + "/" + pending + "/resend").header(HttpHeaders.AUTHORIZATION, otherBearer)
                        .header(HttpHeaders.ORIGIN, "http://localhost"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.challengeId").value(pending.toString()));
        assertThat(stored(pending)).isEqualTo(OtpChallengeStatus.PENDING);
        assertThat(stored(approved)).isEqualTo(OtpChallengeStatus.VERIFIED);
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"MANAGER", "ADMIN"})
    void rejectsNonCustomerRoles(UserRole role) throws Exception {
        String bearer = access(create(role), role);
        mvc.perform(jsonPost(START, json.writeValueAsString(Map.of("newEmail", newTarget())))
                .header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isForbidden());
        complete(bearer, newTarget(), UUID.randomUUID()).andExpect(status().isForbidden());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "null", "{\"email\":null}", "{\"email\":42,\"verificationChallengeId\":\"x\"}",
            "{\"email\":\"next@example.com\",\"verificationChallengeId\":\"1-1-1-1-1\"}",
            "{\"email\":\"next@example.com\",\"email\":\"other@example.com\",\"verificationChallengeId\":\"x\"}",
            "{\"email\":\"next@example.com\",\"verificationChallengeId\":\"x\",\"customerId\":\"unexpected\"}"})
    void rejectsMalformedOrAmbiguousCompletionRequests(String payload) throws Exception {
        String bearer = access(create(UserRole.CUSTOMER), UserRole.CUSTOMER);
        mvc.perform(put(EMAIL).contentType(MediaType.APPLICATION_JSON).header(HttpHeaders.AUTHORIZATION, bearer)
                        .content(payload))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void rejectsInvalidInitiationPayloads() throws Exception {
        String bearer = access(create(UserRole.CUSTOMER), UserRole.CUSTOMER);
        for (String payload : List.of("{\"newEmail\":true}", "{\"newEmail\":null}",
                "{\"newEmail\":\"one@example.com\",\"newEmail\":\"two@example.com\"}",
                "{\"newEmail\":\"test@example.com\",\"userId\":\"forged\"}")) {
            mvc.perform(jsonPost(START, payload).header(HttpHeaders.AUTHORIZATION, bearer))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
    }

    @Test
    void rejectsExpiredConsumptionWindows() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        String target = newTarget();
        var before = state(owner);
        UUID second = verifiedChange(bearer, target);
        clock.advance(120);
        complete(bearer, target, second).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHALLENGE_EXPIRED"));
        assertThat(state(owner)).isEqualTo(before);
        assertThat(stored(second)).isEqualTo(OtpChallengeStatus.VERIFIED);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void serializesCompletionWithPasswordAndEligibilityChanges(boolean passwordChange) throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        String target = newTarget();
        UUID second = verifiedChange(bearer, target);
        var pending = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<MvcResult>>();
        try (var worker = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(manager).executeWithoutResult(tx -> {
                var account = accounts.findByIdForUpdate(owner.id()).orElseThrow();
                if (passwordChange) {
                    account.replaceCustomerPasswordHash(encoder.encode("Synthetic password after rotation"), clock.instant());
                    accounts.flush();
                } else {
                    jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :owner")
                            .param("owner", owner.id()).update();
                }
                pending.set(worker.submit(() -> complete(bearer, target, second).andReturn()));
                assertBlockedByThisTransaction();
            });
            var response = pending.get().get(10, TimeUnit.SECONDS);
            assertThat(response.getResponse().getStatus()).isEqualTo(passwordChange ? 409 : 403);
            assertThat(body(response).path("code").stringValue())
                    .isEqualTo(passwordChange ? "CONCURRENT_PROFILE_CHANGE" : "ACCESS_DENIED");
        }
        assertThat(stored(second)).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(state(owner).email()).isEqualTo(owner.email());
    }

    @Test
    void simultaneousCompletionsConsumeTheAuthorizationOnceAndPreserveConcurrentProfileEdits() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        String target = newTarget();
        UUID second = verifiedChange(bearer, target);
        var ready = new CountDownLatch(1);
        Callable<MvcResult> replace = () -> {
            await(ready);
            return complete(bearer, target, second).andReturn();
        };

        try (var workers = Executors.newFixedThreadPool(3)) {
            var left = workers.submit(replace);
            var right = workers.submit(replace);
            var profile = workers.submit(() -> {
                await(ready);
                mvc.perform(patch(PROFILE).contentType(MediaType.APPLICATION_JSON)
                                .header(HttpHeaders.AUTHORIZATION, bearer).content("{\"nickname\":\"Concurrent nickname\"}"))
                        .andExpect(status().isOk());
                mvc.perform(patch(PROFILE + "/preferences").contentType(MediaType.APPLICATION_JSON)
                                .header(HttpHeaders.AUTHORIZATION, bearer).content("{\"marketingEmailEnabled\":true}"))
                        .andExpect(status().isOk());
                return null;
            });
            ready.countDown();
            var responses = List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
            assertThat(responses.stream().map(result -> result.getResponse().getStatus()))
                    .containsExactlyInAnyOrder(204, 409);
            var duplicate = responses.stream().filter(result -> result.getResponse().getStatus() == 409)
                    .findFirst().orElseThrow();
            assertThat(body(duplicate).path("code").stringValue()).isEqualTo("CHALLENGE_ALREADY_CONSUMED");
            profile.get(10, TimeUnit.SECONDS);
        }
        var result = state(owner);
        assertThat(result.email()).isEqualTo(target);
        assertThat(result.otherProfile()).contains("Concurrent nickname");
        assertThat(json.readTree(result.preferences()).path("marketing_email_enabled").booleanValue()).isTrue();
        assertThat(audit(AUDIT, result.customerId())).isOne();
    }

    @Test
    void databaseUniquenessResolvesTwoConcurrentVerifiedClaims() throws Exception {
        var firstOwner = create(UserRole.CUSTOMER);
        var secondOwner = create(UserRole.CUSTOMER);
        String a = access(firstOwner, UserRole.CUSTOMER);
        String b = access(secondOwner, UserRole.CUSTOMER);
        String target = newTarget();
        UUID first = verifiedChange(a, target);
        UUID second = verifiedChange(b, target.toUpperCase(Locale.ROOT));
        var available = new CountDownLatch(2);
        CustomerIdentityService customerTarget = AopTestUtils.getUltimateTargetObject(customerSpied);
        doAnswer(call -> {
            boolean exists = (boolean) call.callRealMethod();
            assertThat(exists).isFalse();
            available.countDown();
            await(available);
            return exists;
        }).when(customerTarget).existsByEmail(target);

        try (var workers = Executors.newFixedThreadPool(2)) {
            var left = workers.submit(() -> complete(a, target, first).andReturn());
            var right = workers.submit(() -> complete(b, target.toUpperCase(Locale.ROOT), second).andReturn());
            var one = left.get(20, TimeUnit.SECONDS);
            var two = right.get(20, TimeUnit.SECONDS);
            assertThat(List.of(one.getResponse().getStatus(), two.getResponse().getStatus()))
                    .containsExactlyInAnyOrder(204, 409);
            var rejected = one.getResponse().getStatus() == 409 ? one : two;
            assertThat(body(rejected).path("code").stringValue()).isEqualTo("EMAIL_ALREADY_IN_USE");
            assertThat(List.of(stored(first), stored(second))).containsExactlyInAnyOrder(
                    OtpChallengeStatus.VERIFIED, OtpChallengeStatus.CONSUMED);
        }
        assertThat(List.of(state(firstOwner).email(), state(secondOwner).email())).contains(target);
    }

    @Test
    void invalidatesExistingPasswordChangeEvidenceAfterReplacement() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        String target = newTarget();
        String passwordChange = json.writeValueAsString(Map.of(
                "currentPassword", PASSWORD, "newPassword", "A different synthetic password!"));
        var old = mvc.perform(jsonPost(AUTH + "/change-password", passwordChange)
                        .header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isAccepted()).andReturn();
        UUID oldReference = id(body(old));
        String oldCode = deliveredCode();
        UUID second = verifiedChange(bearer, target);
        complete(bearer, target, second).andExpect(status().isNoContent());

        mvc.perform(verificationRequest(oldReference, oldCode).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
        clearInvocations(email);
        mvc.perform(jsonPost(AUTH + "/change-password", passwordChange).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isAccepted());
        verify(email).send(eq(target), anyString(), anyString());
    }

    @Test
    void auditFailureRollsBackEmailRevisionAndConsumption() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        String target = newTarget();
        UUID second = verifiedChange(bearer, target);
        var before = state(owner);
        AuditRecorder auditTarget = AopTestUtils.getUltimateTargetObject(audits);
        doThrow(new DataAccessResourceFailureException("test-only-audit-failure"))
                .when(auditTarget).recordActorOutcome(eq(owner.id()), eq("CUSTOMER"), isNull(), eq(AUDIT), eq("CUSTOMER"),
                        eq(before.customerId().toString()), org.mockito.ArgumentMatchers.any());
        assertCompletionFailedWithoutMutation(owner, bearer, target, second, before);
    }

    @Test
    void persistenceFailureRollsBackAllThreeEffects() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        String target = "constraint-target-" + UUID.randomUUID() + "@example.com";
        UUID second = verifiedChange(bearer, target);
        var before = state(owner);
        jdbc.sql("""
                ALTER TABLE customer ADD CONSTRAINT chk_test_email_completion
                CHECK (email NOT LIKE 'constraint-target-%') NOT VALID
                """).update();
        try {
            assertCompletionFailedWithoutMutation(owner, bearer, target, second, before);
        } finally {
            jdbc.sql("ALTER TABLE customer DROP CONSTRAINT chk_test_email_completion").update();
        }
    }

    @Test
    void mandatoryRedisFailureLeavesTheVerifiedChallengeAvailableForRetry() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        String target = newTarget();
        UUID second = verifiedChange(bearer, target);
        var before = state(owner);
        try {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "7000", "ALL").getExitCode()).isZero();
            complete(bearer, target, second).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("OTP_RATE_LIMIT_UNAVAILABLE"));
            assertThat(state(owner)).isEqualTo(before);
            assertThat(stored(second)).isEqualTo(OtpChallengeStatus.VERIFIED);
        } finally {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        complete(bearer, target, second).andExpect(status().isNoContent());
    }

    private void assertCompletionFailedWithoutMutation(Fixture owner, String bearer, String target, UUID second,
            ProfileState before) throws Exception {
        complete(bearer, target, second).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_UNAVAILABLE"))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .doesNotContain(target, "chk_test_email_completion", "test-only-audit-failure"));
        assertThat(state(owner)).isEqualTo(before);
        assertThat(stored(second)).isEqualTo(OtpChallengeStatus.VERIFIED);
        assertThat(audit(AUDIT, before.customerId())).isZero();
    }

    private Fixture register(String address) throws Exception {
        jdbc.sql("UPDATE bank_configuration SET initial_trust_score = 47 WHERE id = 1").update();
        String loginId = "registered-" + UUID.randomUUID();
        var request = json.createObjectNode().put("loginId", loginId).put("password", PASSWORD)
                .put("fullName", "Registered Customer").put("dateOfBirth", "1998-01-20")
                .put("email", address).put("phoneNumber", "8" + REGISTRATION_PHONES.incrementAndGet())
                .put("nickname", "Registered Nickname");
        request.putObject("address").put("line1", "Synthetic Test Road").put("city", "Bengaluru")
                .put("state", "Karnataka").put("postalCode", "560001").put("country", "IN");
        var pending = mvc.perform(jsonPost(AUTH + "/register", request.toString()))
                .andExpect(status().isAccepted()).andReturn();
        UUID challenge = id(body(pending));
        mvc.perform(verificationRequest(challenge, deliveredCode())).andExpect(status().isOk())
                .andExpect(jsonPath("$.purpose").value("REGISTER_CUSTOMER"));
        mvc.perform(jsonPost(AUTH + "/verify-registration",
                        json.writeValueAsString(Map.of("verificationChallengeId", challenge.toString())))
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isCreated());
        var account = accounts.findByLoginId(loginId).orElseThrow();
        return new Fixture(account.getId(), loginId, address, account.getRole());
    }

    private Session login(Fixture owner) throws Exception {
        var pending = mvc.perform(jsonPost(AUTH + "/login",
                        json.writeValueAsString(Map.of("loginId", owner.loginId(), "password", PASSWORD))))
                .andExpect(status().isOk()).andReturn();
        var authenticated = mvc.perform(jsonPost(AUTH + "/verify-second-factor",
                        json.writeValueAsString(Map.of("challengeId", id(body(pending)).toString(), "code", deliveredCode()))))
                .andExpect(status().isOk()).andReturn();
        String cookie = authenticated.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        return new Session("Bearer " + body(authenticated).path("accessToken").stringValue(), cookie.split(";", 2)[0]);
    }

    private UUID verifiedChange(String bearer, String target) throws Exception {
        var first = initiate(bearer, target);
        var next = verifyCode(bearer, id(first), deliveredCode());
        var verified = verifyCode(bearer, id(next), deliveredCode());
        assertThat(verified.path("status").stringValue()).isEqualTo("VERIFIED");
        return id(verified);
    }

    private JsonNode initiate(String bearer, String target) throws Exception {
        return body(mvc.perform(jsonPost(START, json.writeValueAsString(Map.of("newEmail", target)))
                        .header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isAccepted()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andReturn());
    }

    private JsonNode verifyCode(String bearer, UUID challenge, String code) throws Exception {
        return body(mvc.perform(verificationRequest(challenge, code).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk()).andReturn());
    }

    private MockHttpServletRequestBuilder verificationRequest(UUID challenge, String code) {
        return jsonPost(CHALLENGES + "/" + challenge + "/verify", json.writeValueAsString(Map.of("code", code)));
    }

    private ResultActions complete(String bearer, String target, UUID challenge) throws Exception {
        return mvc.perform(completionRequest(bearer, target, challenge));
    }

    private MockHttpServletRequestBuilder completionRequest(String bearer, String target, UUID challenge) {
        return put(EMAIL).contentType(MediaType.APPLICATION_JSON).header(HttpHeaders.AUTHORIZATION, bearer)
                .content(completionBody(target, challenge)).with(request -> {
                    request.setRemoteAddr(ip());
                    return request;
                });
    }

    private String completionBody(String target, UUID challenge) {
        return json.writeValueAsString(Map.of("email", target, "verificationChallengeId", challenge.toString()));
    }

    private static MockHttpServletRequestBuilder jsonPost(String path, String payload) {
        return post(path).contentType(MediaType.APPLICATION_JSON).content(payload).with(request -> {
            request.setRemoteAddr(ip());
            return request;
        });
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private static UUID id(JsonNode response) {
        return UUID.fromString(response.path("challengeId").stringValue());
    }

    private String access(Fixture owner, UserRole role) {
        return "Bearer " + tokens.issueAccessToken(owner.id(), role).tokenValue();
    }

    private String newTarget() {
        return "new-" + UUID.randomUUID() + "@example.com";
    }

    private OtpChallengeStatus stored(UUID reference) {
        return challenges.findByChallengeReference(reference).orElseThrow().getStatus();
    }

    private ProfileState state(Fixture owner) {
        return jdbc.sql("""
                SELECT c.id, c.email, c.updated_at, u.auth_revision, c.notification_email_revision,
                       (to_jsonb(c) - ARRAY['email', 'updated_at', 'notification_email_revision'])::text AS other_profile,
                       to_jsonb(p)::text AS preferences, to_jsonb(q)::text AS upi
                FROM customer c JOIN user_account u ON u.id = c.user_account_id
                JOIN customer_preferences p ON p.customer_id = c.id
                LEFT JOIN upi q ON q.customer_id = c.id
                WHERE u.id = :owner
                """).param("owner", owner.id()).query((rs, row) -> new ProfileState(
                rs.getObject("id", UUID.class), rs.getString("email"), rs.getLong("auth_revision"),
                rs.getObject("updated_at", OffsetDateTime.class), rs.getString("other_profile"),
                rs.getString("preferences"), rs.getString("upi"), rs.getObject("notification_email_revision", UUID.class))).single();
    }

    private record ProfileState(UUID customerId, String email, long revision, OffsetDateTime updatedAt,
                                String otherProfile, String preferences, String upi, UUID destinationRevision) {}

    private record Session(String bearer, String cookie) {
        @Override public String toString() { return "EmailChangeTestSession[REDACTED]"; }
    }
}
