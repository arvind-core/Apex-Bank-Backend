package com.apexbank.modules.notification.application;

/** Sender supplied by the Telegram adapter. Return only after the provider accepts the message. */
@FunctionalInterface
public interface NotificationTelegramSender {
    void send(long chatId, String text);
}
