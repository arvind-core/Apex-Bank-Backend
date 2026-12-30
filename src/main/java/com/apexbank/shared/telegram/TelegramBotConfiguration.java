package com.apexbank.shared.telegram;

import com.apexbank.shared.scheduling.ProviderCondition;
import com.apexbank.shared.scheduling.Production;
import org.springframework.context.annotation.Conditional;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@Conditional(ProviderCondition.class)
@ConditionalOnProperty(name = "apexbank.telegram.live-enabled", havingValue = "true")
class TelegramBotConfiguration {
    @Bean
    TelegramBot telegramBot(Environment environment) {
        if (System.getProperty("jdk.httpclient.HttpClient.log") != null
                || System.getProperty("jdk.internal.httpclient.debug") != null
                || System.getProperty("jdk.internal.httpclient.hpack.debug") != null) {
            throw new IllegalStateException("Telegram requires HTTP client diagnostics to be disabled");
        }
        String username = environment.getProperty("apexbank.telegram.bot-username", "");
        if (Production.enabled(environment)
                && !username.matches("(?i)[a-z][a-z0-9_]{1,28}bot")) {
            throw new IllegalStateException("Invalid production bot username");
        }
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1))
                .proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER).build();
        try {
            return new TelegramHttpBot(client, username,
                    environment.getProperty("apexbank.telegram.bot-token"));
        } catch (RuntimeException invalid) {
            client.shutdownNow();
            throw invalid;
        }
    }
}
