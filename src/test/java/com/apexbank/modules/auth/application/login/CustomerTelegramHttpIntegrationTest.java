package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.application.NotificationDelivery;
import com.apexbank.modules.notification.application.NotificationTelegramSender;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.shared.redis.RedisStringStore;
import com.apexbank.shared.telegram.TelegramBot;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestPropertySource(properties = {
        "server.forward-headers-strategy=none",
        "apexbank.auth.telegram.http-enabled=true",
        "apexbank.customer.profile.http-enabled=true"
})
class CustomerTelegramHttpIntegrationTest extends LoginCompletionFixture {
    private static final String LINK = "/api/v1/customers/me/telegram-link";
    private static final String CHALLENGES = "/api/v1/auth/challenges/";
    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private RedisStringStore redis;
    @Autowired private NotificationReconciliation reconciliation;
    @Autowired private NotificationDelivery delivery;
    @MockitoBean private NotificationTelegramSender telegramSender;
    @MockitoBean private TelegramBot bot;

    @BeforeEach
    void resetBotCheckpoint() {
        jdbc.sql("""
                UPDATE telegram_update_checkpoint SET next_offset = NULL, last_nonempty_at = NULL,
                    lease_owner = NULL, lease_expires_at = NULL
                """).update();
    }

    @Test
    void requiresDistinctEmailProofsAndLinksThenUnlinksWithNoProviderOnUnlink() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = bearer(owner);
        when(bot.username()).thenReturn("synthetic_test_bot");
        jdbc.sql("UPDATE customer_preferences SET non_critical_telegram_enabled = true WHERE customer_id = :customer")
                .param("customer", customer(owner)).update();

        clearInvocations(email);
        String proof = factor(bearer, LINK);
        assertThat(factor(bearer, LINK)).isEqualTo(proof);
        verify(email, times(1)).send(eq(owner.email()), anyString(), anyString());
        postJson(bearer, CHALLENGES + proof + "/resend", null).andExpect(status().isOk());
        verify(email, times(1)).send(eq(owner.email()), anyString(), anyString());
        verifyCode(bearer, proof).andExpect(status().isOk()).andExpect(jsonPath("$.purpose").value("TELEGRAM_LINK"));

        String link = pending(bearer, proof);
        assertThat(pending(bearer, proof).equals(link)).isTrue();
        assertThat(link.startsWith("https://t.me/synthetic_test_bot?start=")).isTrue();
        when(bot.getUpdates(isNull(), any())).thenReturn(List.of(new TelegramBot.Update(10, raw(link), 8_101L)));
        postJson(bearer, LINK + "/verify", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("LINKED")).andExpect(jsonPath("$.telegram.linked").value(true));
        postJson(bearer, LINK, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TELEGRAM_ACCOUNT_ALREADY_LINKED"));
        postJson(bearer, LINK + "/unlink", Map.of("verificationChallengeId", proof)).andExpect(status().isBadRequest());

        String unlink = factor(bearer, LINK + "/unlink");
        verifyCode(bearer, unlink).andExpect(status().isOk()).andExpect(jsonPath("$.purpose").value("TELEGRAM_UNLINK"));
        while (reconciliation.runBatch(NotificationReconciliation.Source.AUDIT) > 0) {
            // The reconciliation cursor advances one bounded transaction at a time.
        }
        assertThat(jdbc.sql("""
                SELECT d.channel FROM notification n JOIN notification_delivery d ON d.notification_id = n.id
                WHERE n.recipient_id = :owner AND n.type = 'TELEGRAM_LINKED'
                """).param("owner", owner.id()).query(String.class).list()).containsExactlyInAnyOrder("EMAIL", "TELEGRAM");

        clearInvocations(bot);
        postJson(bearer, LINK + "/unlink", Map.of("verificationChallengeId", unlink)).andExpect(status().isNoContent());
        verifyNoInteractions(bot);
        NotificationAssertions.reconcile(reconciliation, NotificationReconciliation.Source.AUDIT);
        UUID revision = jdbc.sql("SELECT notification_telegram_revision FROM customer WHERE id = :customer")
                .param("customer", customer(owner)).query(UUID.class).single();
        NotificationAssertions.expectAuditEmail(jdbc, "TELEGRAM_UNLINKED", NotificationType.TELEGRAM_UNLINKED,
                revision, owner.id());
        var receipt = delivery.reservePublication(NotificationDelivery.Channel.TELEGRAM).orElseThrow();
        delivery.completePublication(NotificationDelivery.Channel.TELEGRAM, receipt, true);
        assertThat(delivery.receive(NotificationDelivery.Channel.TELEGRAM, receipt)).isTrue();
        assertThat(jdbc.sql("""
                SELECT d.status FROM notification_delivery d JOIN notification n ON n.id = d.notification_id
                WHERE n.recipient_id = :owner AND n.type = 'TELEGRAM_LINKED' AND d.channel = 'TELEGRAM'
                """).param("owner", owner.id()).query(String.class).single()).isEqualTo("SUPPRESSED");
        verifyNoInteractions(telegramSender);
        postJson(bearer, LINK + "/unlink", Map.of("verificationChallengeId", unlink)).andExpect(status().isBadRequest());
        NotificationAssertions.reconcile(reconciliation, NotificationReconciliation.Source.AUDIT);
        NotificationAssertions.expectAuditEmail(jdbc, "TELEGRAM_UNLINKED", NotificationType.TELEGRAM_UNLINKED,
                revision, owner.id());
        mvc.perform(get("/api/v1/customers/me").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.telegram.linked").value(false));
    }

    @Test
    void cacheLossRotatesOnlyUnmatchedTokensAndOneBatchMatchesTwoCustomers() throws Exception {
        var first = create(UserRole.CUSTOMER);
        var second = create(UserRole.CUSTOMER);
        String one = bearer(first);
        String two = bearer(second);
        when(bot.username()).thenReturn("synthetic_test_bot");
        String proofOne = factor(one, LINK);
        verifyCode(two, proofOne).andExpect(status().isBadRequest());
        verifyCode(one, proofOne).andExpect(status().isOk());
        String old = pending(one, proofOne);
        deleteRaw(first);
        String refreshed = pending(one, proofOne);
        assertThat(refreshed.equals(old)).isFalse();
        String proofTwo = factor(two, LINK);
        verifyCode(two, proofTwo).andExpect(status().isOk());
        String linkTwo = pending(two, proofTwo);
        UUID firstChallenge = activeChallenge(first);
        UUID secondChallenge = activeChallenge(second);
        when(bot.getUpdates(any(), any())).thenReturn(List.of(
                new TelegramBot.Update(22, raw(refreshed), 8_202L),
                new TelegramBot.Update(19, raw(old), 99L),
                new TelegramBot.Update(20, raw(refreshed), 8_201L),
                new TelegramBot.Update(21, raw(linkTwo), 8_203L)));
        postJson(one, LINK + "/verify", null).andExpect(status().isOk());
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(redis.get(matchKey(firstChallenge))).contains("MATCHED");
            assertThat(redis.get(matchKey(secondChallenge))).contains("MATCHED");
        });
        redis.set(matchKey(secondChallenge), "stale", Duration.ofMinutes(1));
        redis.delete("apexbank:telegram:{poll}:checkpoint");
        deleteRaw(second);
        postJson(two, LINK, Map.of("verificationChallengeId", proofTwo)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TELEGRAM_LINK_ALREADY_MATCHED"));
        postJson(two, LINK + "/verify", null).andExpect(status().isOk());
        verify(bot, times(1)).getUpdates(any(), any());
        assertThat(java.util.Objects.equals(chat(first), 8_201L)).isTrue();
        assertThat(java.util.Objects.equals(chat(second), 8_203L)).isTrue();
    }

    @Test
    void validatesBodiesJwtAndCustomerAuthority() throws Exception {
        String bearer = bearer(create(UserRole.CUSTOMER));
        mvc.perform(post(LINK)).andExpect(status().isUnauthorized());
        postJson(bearer, LINK, Map.of("chatId", 123)).andExpect(status().isBadRequest());
        postJson(bearer, LINK + "/verify", Map.of()).andExpect(status().isBadRequest());
        postJson(bearer, LINK + "?userId=123", null).andExpect(status().isBadRequest());
        postJson(bearer, LINK + "/verify", null).andExpect(status().isNotFound());
        verifyNoInteractions(bot);
    }

    @Test
    void concurrentAuthorizedStartsReuseOneChallengeAndOneRawToken() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = bearer(owner);
        when(bot.username()).thenReturn("synthetic_test_bot");
        String proof = factor(bearer, LINK);
        verifyCode(bearer, proof).andExpect(status().isOk());
        var ready = new CountDownLatch(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> {
                ready.countDown();
                await(ready);
                return pending(bearer, proof);
            });
            var second = pool.submit(() -> {
                ready.countDown();
                await(ready);
                return pending(bearer, proof);
            });
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
        }
        assertThat(jdbc.sql("""
                SELECT count(*) FROM telegram_link_challenge WHERE customer_id = :customer
                """).param("customer", customer(owner)).query(Long.class).single()).isOne();
    }

    @Test
    void expiredLinkAndStaleEmailProofAreRejectedBeforeAnyProviderCall() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = bearer(owner);
        when(bot.username()).thenReturn("synthetic_test_bot");
        String proof = factor(bearer, LINK);
        verifyCode(bearer, proof).andExpect(status().isOk());
        pending(bearer, proof);
        jdbc.sql("""
                UPDATE telegram_link_challenge SET created_at = statement_timestamp() - interval '31 minutes',
                    expires_at = statement_timestamp() - interval '1 minute' WHERE customer_id = :customer
                """).param("customer", customer(owner)).update();
        postJson(bearer, LINK + "/verify", null).andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("TELEGRAM_LINK_EXPIRED"));
        postJson(bearer, LINK, Map.of("verificationChallengeId", proof)).andExpect(status().isBadRequest());
        verify(bot, never()).getUpdates(any(), any());
    }

    @Test
    void refusesToReassignAnAlreadyLinkedChat() throws Exception {
        var linked = create(UserRole.CUSTOMER);
        jdbc.sql("UPDATE customer SET telegram_chat_id = 8204 WHERE id = :id")
                .param("id", customer(linked)).update();
        var replacement = create(UserRole.CUSTOMER);
        String bearer = bearer(replacement);
        when(bot.username()).thenReturn("synthetic_test_bot");
        String proof = factor(bearer, LINK);
        verifyCode(bearer, proof).andExpect(status().isOk());
        String token = raw(pending(bearer, proof));
        when(bot.getUpdates(isNull(), any())).thenReturn(List.of(new TelegramBot.Update(80, token, 8_204L)));
        postJson(bearer, LINK + "/verify", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TELEGRAM_CHAT_ALREADY_LINKED"));
        assertThat(chat(linked)).isEqualTo(8_204L);
        assertThat(jdbc.sql("SELECT telegram_chat_id IS NULL FROM customer WHERE id = :id")
                .param("id", customer(replacement)).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("SELECT status FROM telegram_link_challenge WHERE customer_id = :id")
                .param("id", customer(replacement)).query(String.class).single()).isEqualTo("MATCHED");
    }

    private String factor(String bearer, String route) throws Exception {
        return response(postJson(bearer, route, null).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("SECOND_FACTOR_REQUIRED"))).path("challengeId").asText();
    }

    private ResultActions verifyCode(String bearer, String id) throws Exception {
        return postJson(bearer, CHALLENGES + id + "/verify", Map.of("code", deliveredCode()));
    }

    private String pending(String bearer, String proof) throws Exception {
        return response(postJson(bearer, LINK, Map.of("verificationChallengeId", proof))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING"))).path("botLink").asText();
    }

    private ResultActions postJson(String bearer, String route, Map<String, ?> body) throws Exception {
        var request = post(route).header(HttpHeaders.AUTHORIZATION, bearer).with(req -> {
            req.setRemoteAddr("127.0.0.1");
            return req;
        });
        if (body != null) {
            request.contentType("application/json").content(json.writeValueAsBytes(body));
        }
        return mvc.perform(request);
    }

    private JsonNode response(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    private String bearer(Fixture owner) {
        return "Bearer " + complete(start(owner)).accessToken();
    }

    private UUID customer(Fixture owner) {
        return jdbc.sql("SELECT id FROM customer WHERE user_account_id = :owner").param("owner", owner.id())
                .query(UUID.class).single();
    }

    private Long chat(Fixture owner) {
        return jdbc.sql("SELECT telegram_chat_id FROM customer WHERE user_account_id = :owner")
                .param("owner", owner.id()).query(Long.class).single();
    }

    private void deleteRaw(Fixture owner) {
        redis.delete("apexbank:telegram:link:raw:" + activeChallenge(owner));
    }

    private UUID activeChallenge(Fixture owner) {
        return jdbc.sql("""
                SELECT id FROM telegram_link_challenge WHERE customer_id = :customer AND status IN ('PENDING', 'MATCHED')
                """).param("customer", customer(owner)).query(UUID.class).single();
    }

    private static String matchKey(UUID challenge) {
        return "apexbank:telegram:{poll}:match:" + challenge;
    }

    private static String raw(String link) {
        return URI.create(link).getQuery().substring("start=".length());
    }
}
