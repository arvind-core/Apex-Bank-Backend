package com.apexbank.modules.notification.infrastructure.queue;

import com.apexbank.modules.notification.application.NotificationDelivery.Channel;
import com.apexbank.modules.notification.application.NotificationDelivery.Receipt;
import java.util.function.BiPredicate;

public final class EmailNotificationHandler extends SqsNotificationHandler {
    public EmailNotificationHandler() {
        super(Channel.EMAIL);
    }

    EmailNotificationHandler(String queue, BiPredicate<Channel, Receipt> receiver) {
        super(Channel.EMAIL, queue, receiver);
    }
}
