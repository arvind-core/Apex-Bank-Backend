package com.apexbank.modules.notification.infrastructure.queue;

import com.apexbank.modules.notification.application.NotificationDelivery.Channel;
import com.apexbank.modules.notification.application.NotificationDelivery.Receipt;
import java.util.function.BiPredicate;

public final class TelegramNotificationHandler extends SqsNotificationHandler {
    public TelegramNotificationHandler() {
        super(Channel.TELEGRAM);
    }

    TelegramNotificationHandler(String queue, BiPredicate<Channel, Receipt> receiver) {
        super(Channel.TELEGRAM, queue, receiver);
    }
}
