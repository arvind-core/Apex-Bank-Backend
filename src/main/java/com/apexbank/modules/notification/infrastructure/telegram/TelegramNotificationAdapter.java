package com.apexbank.modules.notification.infrastructure.telegram;

import com.apexbank.shared.scheduling.ProviderCondition;
import org.springframework.context.annotation.Conditional;
import com.apexbank.modules.notification.application.NotificationTelegramSender;
import com.apexbank.modules.notification.application.TelegramDeliveryFailure;
import com.apexbank.shared.telegram.TelegramBot;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@Conditional(ProviderCondition.class)
@ConditionalOnProperty(name = "apexbank.telegram.live-enabled", havingValue = "true")
@RequiredArgsConstructor
class TelegramNotificationAdapter implements NotificationTelegramSender {
    private final TelegramBot bot;

    @Override
    public void send(long chatId, String text) {
        var result = bot.sendMessage(chatId, text);
        switch (result.status()) {
            case ACCEPTED -> { }
            case REJECTED -> throw new TelegramDeliveryFailure(true, 0);
            case THROTTLED -> throw new TelegramDeliveryFailure(false, result.retryAfterSeconds());
            case UNAVAILABLE, UNKNOWN -> throw new TelegramDeliveryFailure(false, 0);
        }
    }
}
