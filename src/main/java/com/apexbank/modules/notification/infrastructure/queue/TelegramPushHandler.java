package com.apexbank.modules.notification.infrastructure.queue;

import com.apexbank.modules.notification.application.NotificationDelivery.Channel;

public final class TelegramPushHandler extends NotificationPushHandler {
    public TelegramPushHandler() {
        super(Channel.TELEGRAM);
    }
}
