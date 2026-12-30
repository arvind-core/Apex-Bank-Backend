package com.apexbank.shared.telegram;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static com.apexbank.shared.telegram.TelegramBot.SendStatus.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TelegramHttpBotTest {
    private static final String TOKEN = "11111:synthetic_token_never_sent";
    private static final String USERNAME = "synthetic_bot";
    private final HttpClient http = mock(HttpClient.class);
    private final TelegramHttpBot bot = new TelegramHttpBot(http, USERNAME, TOKEN);

    @Test
    void onlyExtractsOriginalMessagesFromMatchingPrivateHumanChats() {
        stub(200, """
                {"ok":true,"result":[
                {"update_id":11,"message":{"chat":{"type":"private","id":100},"from":{"id":100,"is_bot":false},"text":"/start test"}},
                {"update_id":12,"message":{"chat":{"type":"group","id":100},"from":{"id":100,"is_bot":false},"text":"/start group"}},
                {"update_id":13,"message":{"chat":{"type":"private","id":100},"from":{"id":100,"is_bot":true},"text":"/start bot"}},
                {"update_id":14,"message":{"chat":{"type":"private","id":100},"from":{"id":100,"is_bot":false},"forward_origin":{},"text":"/start forward"}},
                {"update_id":15,"message":{"chat":{"type":"private","id":100},"from":{"id":200,"is_bot":false},"text":"/start foreign"}},
                {"update_id":16,"message":{"chat":{"type":"private","id":100},"from":{"id":100,"is_bot":false},"text":"hello"}},
                {"update_id":17}]}
                """);
        var updates = bot.getUpdates(null, Duration.ofSeconds(1));
        assertThat(updates).extracting(TelegramBot.Update::id).containsExactly(11L, 12L, 13L, 14L, 15L, 16L, 17L);
        assertThat(updates.getFirst().privateStartToken()).isEqualTo("test");
        assertThat(updates.subList(1, 7)).allMatch(update -> update.privateChatId() == null);
        var request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(request.capture(), any());
        assertThat(request.getValue().uri().getHost()).isEqualTo("api.telegram.org");
        assertThat(request.getValue().uri().getRawPath()).endsWith("/getUpdates");
        assertThat(request.getValue().uri().getQuery()).isNull();
    }

    @Test
    void requiresProviderAcceptanceAndClassifiesRejectThrottleAndServiceErrors() {
        stub(200, "{\"ok\":true,\"result\":{\"message_id\":1}}");
        assertThat(bot.sendMessage(1, "safe")).isEqualTo(new TelegramBot.SendResult(ACCEPTED, 0));
        stub(403, "{\"ok\":false,\"description\":\"synthetic provider text\"}");
        assertThat(bot.sendMessage(1, "safe").status()).isEqualTo(REJECTED);
        stub(429, "{\"ok\":false,\"parameters\":{\"retry_after\":95}}");
        assertThat(bot.sendMessage(1, "safe")).isEqualTo(new TelegramBot.SendResult(THROTTLED, 95));
        stub(502, "synthetic gateway page");
        assertThat(bot.sendMessage(1, "safe").status()).isEqualTo(UNAVAILABLE);
        stub(302, "{}");
        assertThat(bot.sendMessage(1, "safe").status()).isEqualTo(UNKNOWN);
    }

    @Test
    void cancelsAtDeadlineAndDoesNotExposeTheTokenInErrors() {
        var exchange = new CompletableFuture<HttpResponse<byte[]>>();
        doReturn(exchange).when(http).sendAsync(any(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any());
        assertThatThrownBy(() -> bot.getUpdates(null, Duration.ofMillis(2)))
                .isInstanceOf(TelegramBot.Unavailable.class).hasMessageNotContaining(TOKEN).hasNoCause();
        assertThat(exchange).isCancelled();
    }

    @Test
    void disabledOrMixedProfileDoesNotLoadBotAndEnabledRequiresConfig() {
        var runner = new ApplicationContextRunner().withUserConfiguration(TelegramBotConfiguration.class);
        runner.withPropertyValues("spring.profiles.active=local").run(context ->
                assertThat(context).doesNotHaveBean(TelegramBot.class));
        runner.withPropertyValues("spring.profiles.active=local,prod", "apexbank.telegram.live-enabled=true")
                .run(context -> assertThat(context).doesNotHaveBean(TelegramBot.class));
        runner.withPropertyValues("spring.profiles.active=test", "apexbank.telegram.live-enabled=true")
                .run(context -> assertThat(context).hasFailed());
    }

    @SuppressWarnings("unchecked")
    private void stub(int code, String body) {
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(code);
        when(response.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        doReturn(CompletableFuture.completedFuture(response))
                .when(http).sendAsync(any(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any());
    }

    @Test
    void productionBotRequiresExplicitActivationAndValidCredentials() {
        var runner = new ApplicationContextRunner().withUserConfiguration(TelegramBotConfiguration.class)
                .withPropertyValues("spring.profiles.active=prod", "apexbank.telegram.live-enabled=true",
                        "apexbank.telegram.bot-username=apex_test_bot");
        runner.run(context -> assertThat(context).doesNotHaveBean(TelegramBot.class));
        var enabled = runner.withPropertyValues("apexbank.production.enabled=true");
        enabled.withPropertyValues("apexbank.telegram.bot-token=invalid")
                .run(context -> assertThat(context).hasFailed());
        enabled.withPropertyValues("apexbank.telegram.bot-token=" + TOKEN)
                .run(context -> assertThat(context).hasSingleBean(TelegramBot.class));
        enabled.withPropertyValues("spring.profiles.active=test,prod", "apexbank.telegram.bot-token=" + TOKEN)
                .run(context -> assertThat(context).doesNotHaveBean(TelegramBot.class));
    }
}
