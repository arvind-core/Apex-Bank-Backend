package com.apexbank.modules.notification.infrastructure.queue;

import com.apexbank.modules.notification.application.NotificationDelivery;
import com.apexbank.modules.notification.application.NotificationDelivery.Channel;
import com.apexbank.shared.scheduling.LambdaPush;
import com.apexbank.shared.scheduling.MaintenanceRequested;
import com.apexbank.shared.scheduling.Production;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.services.lambda.LambdaClient;

@Configuration(proxyBeanMethods = false)
@Profile("prod")
class NotificationPushConfiguration {
    static final String PREFIX = "apexbank.notification.push.";

    @Bean
    @ConditionalOnProperty(name = PREFIX + "enabled", havingValue = "true")
    LambdaClient notificationPushClient() {
        throw new IllegalStateException("Live notification push requires a separately approved release");
    }

    @Bean
    @ConditionalOnProperty(name = PREFIX + "enabled", havingValue = "true")
    Publisher notificationPushPublisher(NotificationDelivery delivery, LambdaClient notificationPushClient, Environment env) {
        return new Publisher(delivery, notificationPushClient, Targets.load(env));
    }

    record Targets(String email, String telegram) {
        static Targets load(Environment env) {
            if (!Production.enabled(env) || !env.getProperty(PREFIX + "enabled", Boolean.class, false)
                    || !env.getProperty("apexbank.wake.enabled", Boolean.class, false)
                    || env.getProperty("apexbank.notification.aws.publisher-enabled", Boolean.class, false)
                    || env.getProperty("apexbank.notification.aws.consumer-enabled", Boolean.class, false)) {
                throw new IllegalStateException("Notification push is inactive or conflicts with polling");
            }

            String email = LambdaPush.requireAlias(env.getProperty(PREFIX + "email-function-arn", ""));
            String telegram = env.getProperty(PREFIX + "telegram-function-arn", "");
            if (!telegram.isEmpty() || env.getProperty("apexbank.notification.telegram-delivery-enabled", Boolean.class,
                    env.getProperty("NOTIFICATION_TELEGRAM_DELIVERY_ENABLED", Boolean.class, false))) {
                LambdaPush.requireAlias(telegram);
                var scope = email.split(":");
                if (!telegram.startsWith("arn:aws:lambda:" + scope[3] + ":" + scope[4] + ":function:")
                        || sameFunction(email, telegram)) {
                    throw new IllegalStateException("Notification functions must be separate within one account and region");
                }
            }
            String wake = LambdaPush.requireAlias(env.getProperty("apexbank.wake.function-arn", ""));
            var scope = wake.split(":");
            if (!email.startsWith("arn:aws:lambda:" + scope[3] + ":" + scope[4] + ":function:")) {
                throw new IllegalStateException("Wake and receipt functions must share an account and region");
            }
            for (var other : new String[]{wake,
                    env.getProperty("apexbank.scheduling.aws.lambda-arn",
                            env.getProperty("AWS_SCHEDULED_JOBS_LAMBDA_ARN", ""))}) {
                if (sameFunction(email, other) || !telegram.isEmpty() && sameFunction(telegram, other)) {
                    throw new IllegalStateException("Notification functions must be dedicated");
                }
            }
            return new Targets(email, telegram);
        }

        private static boolean sameFunction(String alias, String other) {
            String function = alias.substring(0, alias.lastIndexOf(':'));
            return other.equals(function) || other.startsWith(function + ":");
        }

        String forChannel(Channel channel) {
            return switch (channel) {
                case EMAIL -> email;
                case TELEGRAM -> LambdaPush.requireAlias(telegram);
            };
        }
    }

    static final class Publisher {
        private static final Logger LOG = LoggerFactory.getLogger(Publisher.class);
        private final NotificationDelivery delivery;
        private final LambdaClient lambda;
        private final Targets targets;

        Publisher(NotificationDelivery delivery, LambdaClient lambda, Targets targets) {
            this.delivery = delivery;
            this.lambda = lambda;
            this.targets = targets;
        }

        @EventListener
        public void onMaintenance(MaintenanceRequested event) {
            if (!event.canStart()) {
                return;
            }
            switch (event.kind()) {
                case NOTIFICATION_PUBLICATION -> publish(Channel.EMAIL);
                case TELEGRAM_PUBLICATION -> publish(Channel.TELEGRAM);
                default -> { }
            }
        }

        void publish(Channel channel) {
            String alias = targets.forChannel(channel);
            var reserved = delivery.reservePublication(channel);
            if (reserved.isEmpty()) {
                return;
            }
            var receipt = reserved.orElseThrow();
            boolean accepted = false;
            try {
                LambdaPush.invoke(lambda, alias, DeliveryEnvelope.encode(channel, receipt));
                accepted = true;
            } catch (RuntimeException failure) {
                LOG.warn("event=NOTIFICATION_PUSH_UNCONFIRMED channel={}", channel);
            }
            // The reservation commits before invocation. A consumer can claim
            // PUBLISHING immediately; a late completion cannot overwrite it.
            delivery.completePublication(channel, receipt, accepted);
        }
    }
}
