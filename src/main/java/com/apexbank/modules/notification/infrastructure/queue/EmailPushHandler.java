package com.apexbank.modules.notification.infrastructure.queue;

import com.apexbank.modules.notification.application.NotificationDelivery.Channel;

public final class EmailPushHandler extends NotificationPushHandler {
    public EmailPushHandler() {
        super(Channel.EMAIL);
    }
}
