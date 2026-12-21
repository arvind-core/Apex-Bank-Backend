package com.apexbank.shared.telegram;

import java.time.Duration;
import java.util.List;

public interface TelegramBot {
    String username();

    List<Update> getUpdates(Long offset, Duration timeout);

    SendResult sendMessage(long chatId, String text);

    record Update(long id, String privateStartToken, Long privateChatId) {
        @Override public String toString() { return "TelegramUpdate[REDACTED]"; }
    }

    enum SendStatus { ACCEPTED, REJECTED, THROTTLED, UNAVAILABLE, UNKNOWN }
    record SendResult(SendStatus status, long retryAfterSeconds) {}

    final class Unavailable extends RuntimeException {
        public Unavailable() {
            super("Telegram polling is temporarily unavailable.");
        }
    }
}
