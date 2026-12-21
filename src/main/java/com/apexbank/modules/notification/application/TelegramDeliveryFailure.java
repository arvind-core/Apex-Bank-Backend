package com.apexbank.modules.notification.application;

public final class TelegramDeliveryFailure extends RuntimeException {
    private final boolean rejected;
    private final long retryAfterSeconds;

    public TelegramDeliveryFailure(boolean rejected, long retryAfterSeconds) {
        super("Telegram delivery was not accepted.");
        this.rejected = rejected;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    boolean rejected() {
        return rejected;
    }

    long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
