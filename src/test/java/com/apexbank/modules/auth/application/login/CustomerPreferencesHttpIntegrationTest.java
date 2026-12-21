package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestPropertySource(properties = "apexbank.customer.profile.http-enabled=true")
@ExtendWith(OutputCaptureExtension.class)
class CustomerPreferencesHttpIntegrationTest extends LoginCompletionFixture {
    private static final String PATH = "/api/v1/customers/me/preferences";

    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired MockMvc mvc;
    @Autowired TokenOperations tokens;
    @Autowired JsonMapper json;

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void patchesBothFieldsAndReturnsTheStoredRepresentation(boolean marketing, boolean telegram) throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        var before = state(owner.id());
        clock.advance(1);

        String payload = """
                {"marketingEmailEnabled":%s,"nonCriticalTelegramEnabled":%s}
                """.formatted(marketing, telegram);
        assertPreferences(update(bearer, payload), marketing, telegram);
        assertPreferences(read(bearer), marketing, telegram);

        var after = state(owner.id());
        assertThat(after.updatedAt().toInstant())
                .isEqualTo(marketing || telegram ? clock.instant() : before.updatedAt().toInstant());
        assertThat(after.authRevision()).isEqualTo(before.authRevision());
        assertThat(after.customer()).isEqualTo(before.customer());
    }

    @Test
    void preservesOmittedFieldsAndOwnsTheResourceIndependentlyOfQueryParameters() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        var other = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        UUID otherCustomerId = customerId(other);
        var otherBefore = state(other.id());

        assertPreferences(update(bearer, "{\"nonCriticalTelegramEnabled\":true}"), false, true);
        assertPreferences(mvc.perform(patch(PATH).queryParam("customerId", otherCustomerId.toString())
                        .contentType(MediaType.APPLICATION_JSON).header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
                        .content("{\"marketingEmailEnabled\":true}")), true, true);
        assertPreferences(mvc.perform(get(PATH).queryParam("customerId", otherCustomerId.toString())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)), true, true);
        assertThat(state(other.id())).isEqualTo(otherBefore);
        mvc.perform(get("/api/v1/customers/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.telegram.linked").value(false));

        jdbc.sql("UPDATE customer SET telegram_chat_id = 780123456 WHERE user_account_id = :owner")
                .param("owner", owner.id()).update();
        var linked = state(owner.id());
        clock.advance(1);
        assertPreferences(update(bearer, "{\"nonCriticalTelegramEnabled\":false}"), true, false);
        assertThat(state(owner.id()).customer()).isEqualTo(linked.customer());
        assertThat(state(owner.id()).authRevision()).isEqualTo(linked.authRevision());
        mvc.perform(get("/api/v1/customers/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.telegram.linked").value(true));
    }

    @Test
    void leavesTimestampUntouchedForEquivalentPartialUpdate() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        clock.advance(1);
        assertPreferences(update(bearer, "{\"marketingEmailEnabled\":true}"), true, false);
        var updated = state(owner.id());
        clock.advance(1);
        assertPreferences(update(bearer, "{\"marketingEmailEnabled\":true}"), true, false);
        assertThat(state(owner.id())).isEqualTo(updated);
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expect(jdbc, NotificationType.PROFILE_CHANGED, customerId(owner), owner.id());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "{}", "null", "[]", "{\"marketingEmailEnabled\":", "{\"marketingEmailEnabled\":\"true\"}",
            "{\"marketingEmailEnabled\":0}", "{\"marketingEmailEnabled\":[]}", "{\"marketingEmailEnabled\":{}}",
            "{\"marketingEmailEnabled\":null}", "{\"nonCriticalTelegramEnabled\":null}",
            "{\"marketingEmailEnabled\":true,\"nonCriticalTelegramEnabled\":null}",
            "{\"marketingEmailEnabled\":true,\"customerId\":\"not-editable\"}",
            "{\"marketingEmailEnabled\":true,\"marketingEmailEnabled\":false}",
            "{\"marketingEmailEnabled\":true} {}"
    })
    void rejectsMalformedOrUnsupportedUpdatesAtomically(String payload) throws Exception {
        var owner = create(UserRole.CUSTOMER);
        var before = state(owner.id());
        update(access(owner, UserRole.CUSTOMER), payload).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        assertThat(state(owner.id())).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"criticalNotificationsEnabled", "securityNotificationsEnabled", "financialNotificationsEnabled"})
    void rejectsAttemptsToDisableCriticalNotifications(String field) throws Exception {
        var owner = create(UserRole.CUSTOMER);
        var before = state(owner.id());
        String payload = "{\"marketingEmailEnabled\":true,\"" + field + "\":false}";
        update(access(owner, UserRole.CUSTOMER), payload).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PREFERENCE_NOT_EDITABLE"));
        assertThat(state(owner.id())).isEqualTo(before);
    }

    @Test
    void requiresAValidBearerAndCurrentCustomerEligibility() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(patch(PATH).contentType(MediaType.APPLICATION_JSON).content("{\"marketingEmailEnabled\":true}"))
                .andExpect(status().isUnauthorized());
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);

        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :owner").param("owner", owner.id()).update();
        read(bearer).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"));
        update(bearer, "{\"marketingEmailEnabled\":true}").andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"));
        assertThat(state(owner.id()).marketing()).isFalse();
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"MANAGER", "ADMIN"})
    void rejectsEmployeeRoles(UserRole role) throws Exception {
        String bearer = access(create(role), role);
        read(bearer).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        update(bearer, "{\"marketingEmailEnabled\":true}").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
    }

    @Test
    void concurrentPartialUpdatesMergeAgainstTheLatestPreferences() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        var before = state(owner.id());
        var start = new CountDownLatch(1);

        try (var workers = Executors.newFixedThreadPool(2)) {
            var marketing = workers.submit(() -> {
                await(start);
                return update(bearer, "{\"marketingEmailEnabled\":true}");
            });
            var telegram = workers.submit(() -> {
                await(start);
                return update(bearer, "{\"nonCriticalTelegramEnabled\":true}");
            });
            new TransactionTemplate(manager).executeWithoutResult(tx -> {
                accounts.findByIdForUpdate(owner.id()).orElseThrow();
                start.countDown();
                assertBlockedByThisTransaction();
            });
            marketing.get(10, TimeUnit.SECONDS).andExpect(status().isOk());
            telegram.get(10, TimeUnit.SECONDS).andExpect(status().isOk());
        }
        assertPreferences(read(bearer), true, true);
        var after = state(owner.id());
        assertThat(after.authRevision()).isEqualTo(before.authRevision());
        assertThat(after.customer()).isEqualTo(before.customer());
    }

    @Test
    void persistenceFailureRollsBackBothFlagsAndTimestamp() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner, UserRole.CUSTOMER);
        var before = state(owner.id());
        clock.advance(1);
        jdbc.sql("""
                ALTER TABLE customer_preferences ADD CONSTRAINT chk_test_preferences_rollback
                CHECK (NOT (marketing_email_enabled AND non_critical_telegram_enabled)) NOT VALID
                """).update();
        try {
            update(bearer, "{\"marketingEmailEnabled\":true,\"nonCriticalTelegramEnabled\":true}")
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                    .andExpect(content().string(org.hamcrest.Matchers.not(containsString("chk_test_preferences_rollback"))));
            assertThat(state(owner.id())).isEqualTo(before);
        } finally {
            jdbc.sql("ALTER TABLE customer_preferences DROP CONSTRAINT chk_test_preferences_rollback").update();
        }
    }

    @Test
    void missingPreferencesFailsSafelyOnReadAndWriteWithoutCreatingDefaults(CapturedOutput output) throws Exception {
        var owner = create(UserRole.CUSTOMER);
        UUID customerId = customerId(owner);
        String bearer = access(owner, UserRole.CUSTOMER);
        jdbc.sql("DELETE FROM customer_preferences WHERE customer_id = :customer")
                .param("customer", customerId).update();

        read(bearer).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR")).andExpect(jsonPath("$.details").isEmpty());
        update(bearer, "{\"marketingEmailEnabled\":true}").andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR")).andExpect(jsonPath("$.details").isEmpty());
        assertThat(jdbc.sql("SELECT count(*) FROM customer_preferences WHERE customer_id = :customer")
                .param("customer", customerId).query(Long.class).single()).isZero();
        assertThat(output.getAll()).contains("CUSTOMER_PREFERENCES_MISSING")
                .doesNotContain(owner.id().toString(), customerId.toString(), owner.email(), owner.loginId(), bearer);
    }

    private void assertPreferences(ResultActions actions, boolean marketing, boolean telegram) throws Exception {
        actions.andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(jsonPath("$.marketingEmailEnabled").value(marketing))
                .andExpect(jsonPath("$.nonCriticalTelegramEnabled").value(telegram))
                .andExpect(result -> assertThat(json.readTree(result.getResponse().getContentAsString()).propertyNames())
                        .containsExactlyInAnyOrder("marketingEmailEnabled", "nonCriticalTelegramEnabled"));
    }

    private ResultActions read(String bearer) throws Exception {
        return mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer));
    }

    private ResultActions update(String bearer, String payload) throws Exception {
        return mvc.perform(patch(PATH).contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer).content(payload));
    }

    private String access(Fixture owner, UserRole role) {
        return tokens.issueAccessToken(owner.id(), role).tokenValue();
    }

    private UUID customerId(Fixture owner) {
        return customers.findCustomerIdByUserAccountId(owner.id()).orElseThrow();
    }

    private PreferencesState state(UUID owner) {
        return jdbc.sql("""
                SELECT p.marketing_email_enabled, p.non_critical_telegram_enabled, p.updated_at, u.auth_revision,
                       to_jsonb(c)::text AS customer_profile
                FROM customer_preferences p JOIN customer c ON c.id = p.customer_id
                JOIN user_account u ON u.id = c.user_account_id
                WHERE u.id = :owner
                """).param("owner", owner).query((rs, rowNumber) -> new PreferencesState(
                rs.getBoolean("marketing_email_enabled"), rs.getBoolean("non_critical_telegram_enabled"),
                rs.getObject("updated_at", OffsetDateTime.class), rs.getLong("auth_revision"),
                rs.getString("customer_profile"))).single();
    }

    private record PreferencesState(boolean marketing, boolean telegram, OffsetDateTime updatedAt,
                                    long authRevision, String customer) {}
}
