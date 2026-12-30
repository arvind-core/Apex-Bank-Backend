package com.apexbank.modules.notification.infrastructure.queue;

import com.apexbank.shared.scheduling.ProviderCondition;
import org.springframework.context.annotation.Profile;
import org.springframework.context.annotation.Conditional;
import com.apexbank.shared.scheduling.MaintenanceRequested;
import org.springframework.context.event.EventListener;
import com.apexbank.modules.notification.application.NotificationDelivery;
import com.apexbank.modules.notification.application.NotificationDelivery.Channel;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.MessageAttributeValue;
import software.amazon.awssdk.services.sns.model.PublishRequest;

final class SnsNotificationPublisher {
    private static final Logger LOG = LoggerFactory.getLogger(SnsNotificationPublisher.class);
    private final NotificationDelivery delivery;
    private final SnsClient sns;
    private final String topicArn;

    SnsNotificationPublisher(NotificationDelivery delivery, SnsClient sns, String topicArn) {
        this.delivery = delivery;
        this.sns = sns;
        this.topicArn = requireTopicArn(topicArn);
    }

    private static String requireTopicArn(String arn) {
        if (arn == null || !arn.matches("arn:aws(?:-[a-z]+)*:sns:[a-z0-9-]+:[0-9]{12}:[A-Za-z0-9_-]{1,256}")) {
            throw new IllegalStateException("A standard notification SNS topic ARN is required");
        }
        return arn;
    }

    @Scheduled(fixedDelay = 5_000, scheduler = "notificationSnsScheduler")
    void publishEmail() {
        publishSafely(Channel.EMAIL);
    }

    @Scheduled(fixedDelay = 5_000, scheduler = "notificationSnsScheduler")
    void publishTelegram() {
        publishSafely(Channel.TELEGRAM);
    }

    private void publishSafely(Channel channel) {
        try {
            publish(channel);
        } catch (RuntimeException failure) {
            LOG.warn("Notification publication interrupted for {}. Its database lease remains recoverable.", channel);
        }
    }

    void publish(Channel channel) {
        var reserved = delivery.reservePublication(channel);
        if (reserved.isEmpty()) {
            return;
        }
        var receipt = reserved.get();
        boolean accepted = false;
        try {
            var response = sns.publish(PublishRequest.builder().topicArn(topicArn)
                    .message(DeliveryEnvelope.encode(channel, receipt))
                    .messageAttributes(Map.of("channel", MessageAttributeValue.builder()
                            .dataType("String").stringValue(channel.name()).build()))
                    .build());
            accepted = response.messageId() != null && !response.messageId().isBlank();
        } catch (RuntimeException failure) {
            LOG.warn("Notification publication was unconfirmed for {}.", channel);
        }
        delivery.completePublication(channel, receipt, accepted);
    }

    @Configuration(proxyBeanMethods = false)
    @Conditional(ProviderCondition.class)
    @ConditionalOnProperty(name = "apexbank.notification.aws.publisher-enabled", havingValue = "true")
    static class Activation {
        @Bean(defaultCandidate = false)
        SnsClient notificationSnsClient(Environment environment) {
            String arn = requireTopicArn(environment.getProperty("apexbank.notification.aws.topic-arn"));
            return SnsClient.builder().region(Region.of(arn.split(":")[3]))
                    .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(2))
                            .socketTimeout(Duration.ofSeconds(3)))
                    .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(5))
                            .apiCallAttemptTimeout(Duration.ofSeconds(4)).retryStrategy(retry -> retry.maxAttempts(1)))
                    .build();
        }

        @Bean
        SnsNotificationPublisher notificationSnsPublisher(NotificationDelivery delivery,
                @Qualifier("notificationSnsClient") SnsClient sns,
                Environment environment) {
            return new SnsNotificationPublisher(delivery, sns,
                    environment.getProperty("apexbank.notification.aws.topic-arn"));
        }

        @Configuration(proxyBeanMethods = false)
        @Profile("(local | test) & !prod")
        @ConditionalOnProperty(name = "apexbank.notification.aws.publisher-enabled", havingValue = "true")
        @EnableScheduling
        static class LocalScheduling {}

        @Profile("(local | test) & !prod")
        @Bean(defaultCandidate = false)
        ThreadPoolTaskScheduler notificationSnsScheduler() {
            var scheduler = new ThreadPoolTaskScheduler();
            scheduler.setPoolSize(2);
            scheduler.setThreadNamePrefix("notification-sns-");
            return scheduler;
        }
    }

    @EventListener
    public void onMaintenance(MaintenanceRequested event) {
        if ((event.kind() != MaintenanceRequested.Kind.NOTIFICATION_PUBLICATION
                && event.kind() != MaintenanceRequested.Kind.TELEGRAM_PUBLICATION) || !event.canStart()) {
            return;
        }
        publish(event.kind() == MaintenanceRequested.Kind.NOTIFICATION_PUBLICATION ? Channel.EMAIL : Channel.TELEGRAM);
    }
}
