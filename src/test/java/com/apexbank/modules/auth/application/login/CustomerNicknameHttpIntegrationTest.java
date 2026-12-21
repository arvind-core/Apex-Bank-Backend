package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestPropertySource(properties = "apexbank.customer.profile.http-enabled=true")
class CustomerNicknameHttpIntegrationTest extends LoginCompletionFixture {
    private static final String PATH = "/api/v1/customers/me";

    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired MockMvc mvc;
    @Autowired TokenOperations tokens;
    @Autowired JsonMapper json;

    @Test
    void updatesOwnNicknameAndReturnsTheNormalizedValueThroughGet() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        var other = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        var before = state(owner.id());
        var otherBefore = state(other.id());
        String nickname = "Apex e\u0301 🔒";
        UUID ownerCustomerId = customers.findCustomerIdByUserAccountId(owner.id()).orElseThrow();

        clock.advance(1);
        mvc.perform(patch(PATH).contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
                        .queryParam("customerId", customers.findCustomerIdByUserAccountId(other.id()).orElseThrow().toString())
                        .content(body("  " + nickname + "  ")))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(jsonPath("$.customerId").value(ownerCustomerId.toString()))
                .andExpect(jsonPath("$.nickname").value(nickname))
                .andExpect(result -> assertThat(json.readTree(result.getResponse().getContentAsString()).propertyNames())
                        .containsExactlyInAnyOrder("customerId", "nickname"));

        var updated = state(owner.id());
        assertThat(updated.nickname()).isEqualTo(nickname);
        assertThat(updated.updatedAt().toInstant()).isEqualTo(clock.instant());
        assertThat(updated.authRevision()).isEqualTo(before.authRevision());
        assertThat(updated.otherProfileFields()).isEqualTo(before.otherProfileFields());
        assertThat(state(other.id())).isEqualTo(otherBefore);
        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").value(nickname));

        clock.advance(1);
        update(bearer, body(" " + nickname)).andExpect(status().isOk());
        assertThat(state(owner.id())).isEqualTo(updated);
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.PROFILE_CHANGED, ownerCustomerId, owner.id());
        assertThat(jdbc.sql("SELECT message FROM notification WHERE recipient_id = :user AND reference_id = :customer")
                .param("user", owner.id()).param("customer", ownerCustomerId).query(String.class).single()).doesNotContain(nickname);

        update(bearer, "{\"nickname\":null}").andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").value(nullValue()));
        var cleared = state(owner.id());
        assertThat(cleared.nickname()).isNull();
        assertThat(cleared.updatedAt().toInstant()).isEqualTo(clock.instant());
        assertThat(cleared.authRevision()).isEqualTo(before.authRevision());
        assertThat(cleared.otherProfileFields()).isEqualTo(before.otherProfileFields());
        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value(nullValue()));
    }

    @Test
    void measuresTheLengthOfTheNormalizedValue() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        String limit = "a".repeat(150);
        update(bearer, body("  " + limit + "  ")).andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").value(limit));
        assertValidationRejected(bearer, body(limit + "b"));
        assertThat(state(owner.id()).nickname()).isEqualTo(limit);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "{}", "null", "[]", "{\"nickname\":", "{\"nickname\":false}", "{\"nickname\":42}",
            "{\"nickname\":[]}", "{\"nickname\":{}}", "{\"nickname\":\"\"}", "{\"nickname\":\"  \"}",
            "{\"nickname\":\"\\u00a0\"}", "{\"nickname\":\"\\uD800\"}", "{\"nickname\":\"a\\u0000b\"}",
            "{\"nickName\":\"wrong\"}", "{\"nickname\":\"One\",\"extra\":true}",
            "{\"nickname\":\"One\",\"nickname\":null}", "{\"nickname\":\"One\"} {}"
    })
    void rejectsMalformedAndUnsupportedRequests(String request) throws Exception {
        var owner = create(UserRole.CUSTOMER);
        var before = state(owner.id());
        assertValidationRejected(access(owner, UserRole.CUSTOMER), request);
        assertThat(state(owner.id())).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "customerId", "userId", "userAccountId", "fullName", "dateOfBirth", "email", "mobileNumber",
            "address", "telegram", "profilePhotoObjectKey", "status", "roles"
    })
    void rejectsRecognizedReadOnlyFieldsWithoutApplyingNickname(String field) throws Exception {
        var owner = create(UserRole.CUSTOMER);
        var before = state(owner.id());
        String payload = json.writeValueAsString(Map.of("nickname", "New name", field, "disallowed value"));
        update(access(owner, UserRole.CUSTOMER), payload).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("FIELD_NOT_EDITABLE_DIRECTLY"));
        assertThat(state(owner.id())).isEqualTo(before);
    }

    @Test
    void requiresAnEligibleCustomerAccessToken() throws Exception {
        mvc.perform(patch(PATH).contentType(MediaType.APPLICATION_JSON).content(body("Nickname")))
                .andExpect(status().isUnauthorized());
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :owner")
                .param("owner", owner.id()).update();
        update(bearer, body("Nickname")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"));
        assertThat(state(owner.id()).nickname()).isNull();
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"MANAGER", "ADMIN"})
    void rejectsEmployees(UserRole role) throws Exception {
        update(access(create(role), role), body("Nickname")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
    }

    @Test
    void waitsForTheAccountLockAndPreservesAConcurrentProfileChange() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        var patchRequest = new AtomicReference<Future<ResultActions>>();
        try (var workers = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(manager).executeWithoutResult(tx -> {
                accounts.findByIdForUpdate(owner.id()).orElseThrow();
                patchRequest.set(workers.submit(() -> update(bearer, body("New nickname"))));
                assertBlockedByThisTransaction();
                jdbc.sql("UPDATE customer SET address_line2 = 'Concurrent address' WHERE user_account_id = :owner")
                        .param("owner", owner.id()).update();
            });
            patchRequest.get().get(10, TimeUnit.SECONDS).andExpect(status().isOk());
        }
        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value("New nickname"))
                .andExpect(jsonPath("$.address.line2").value("Concurrent address"));
    }

    @Test
    void persistenceFailureRollsBackAndReturnsASanitizedError() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        var before = state(owner.id());
        clock.advance(1);
        jdbc.sql("""
                ALTER TABLE customer ADD CONSTRAINT chk_test_nickname_rollback
                CHECK (nickname IS DISTINCT FROM 'Blocked nickname') NOT VALID
                """).update();
        try {
            update(access(owner, UserRole.CUSTOMER), body("Blocked nickname"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                    .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                            .doesNotContain("chk_test_nickname_rollback", "Blocked nickname"));
            assertThat(state(owner.id())).isEqualTo(before);
        } finally {
            jdbc.sql("ALTER TABLE customer DROP CONSTRAINT chk_test_nickname_rollback").update();
        }
    }

    private String body(String nickname) {
        return json.writeValueAsString(Map.of("nickname", nickname));
    }

    private void assertValidationRejected(String bearer, String request) throws Exception {
        update(bearer, request).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    private ResultActions update(String bearer, String request) throws Exception {
        return mvc.perform(patch(PATH).contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer).content(request));
    }

    private String access(Fixture fixture, UserRole role) {
        return tokens.issueAccessToken(fixture.id(), role).tokenValue();
    }

    private ProfileState state(UUID owner) {
        return jdbc.sql("""
                SELECT c.nickname, c.updated_at, u.auth_revision,
                       (to_jsonb(c) - ARRAY['nickname', 'updated_at'])::text AS other_profile_fields
                FROM customer c JOIN user_account u ON u.id = c.user_account_id
                WHERE c.user_account_id = :owner
                """).param("owner", owner).query((rs, rowNumber) -> new ProfileState(
                rs.getString("nickname"), rs.getObject("updated_at", OffsetDateTime.class),
                rs.getLong("auth_revision"), rs.getString("other_profile_fields"))).single();
    }

    private record ProfileState(String nickname, OffsetDateTime updatedAt, long authRevision,
                                String otherProfileFields) {}
}
