package com.apexbank.modules.notification.infrastructure.persistence;

import com.apexbank.modules.notification.application.NotificationDelivery;
import com.apexbank.modules.notification.application.NotificationDelivery.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@Profile("(local | test) & !prod")
@Conditional(LocalNotificationJobs.Enabled.class)
@EnableScheduling
@RequiredArgsConstructor
@Slf4j
class LocalNotificationJobs {
    private final NotificationDelivery delivery;
    private final NotificationCleanup cleanup;
    private final NotificationReconciliation reconciliation;
    private final Environment environment;

    @Scheduled(fixedDelay = 5_000, scheduler = "notificationScheduler")
    void emailDelivery() {
        if (enabled(environment, "delivery-enabled") && localMail()) {
            runDelivery(Channel.EMAIL);
        }
    }

    @Scheduled(fixedDelay = 5_000, scheduler = "notificationScheduler")
    void telegramDelivery() {
        if (enabled(environment, "delivery-enabled") && enabled(environment, "telegram-delivery-enabled")) {
            runDelivery(Channel.TELEGRAM);
        }
    }

    @Scheduled(fixedDelay = 5_000, scheduler = "notificationScheduler")
    void reconcile() {
        if (enabled(environment, "reconciliation-enabled")) {
            for (var source : NotificationReconciliation.Source.values()) {
                try {
                    reconciliation.runBatch(source);
                } catch (RuntimeException failure) {
                    log.warn("Notification reconciliation failed for {}. The source checkpoint was retained.", source);
                }
            }
        }
    }

    @Scheduled(fixedDelay = 60_000, scheduler = "notificationScheduler")
    void cleanup() {
        if (enabled(environment, "cleanup-enabled")) {
            try {
                cleanup.runDueBatch();
            } catch (RuntimeException failure) {
                log.warn("Notification cleanup failed. Expired notices remain eligible for cleanup.");
            }
        }
    }

    private void runDelivery(Channel channel) {
        try {
            delivery.sendLocal(channel);
        } catch (RuntimeException failure) {
            log.warn("Notification delivery interrupted for channel {}. Unfinished claims remain recoverable.", channel);
        }
    }

    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler notificationScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);
        scheduler.setThreadNamePrefix("notification-");
        return scheduler;
    }

    private boolean localMail() {
        String host = environment.getProperty("spring.mail.host", "");
        return ("127.0.0.1".equals(host) || "localhost".equals(host))
                && "".equals(environment.getProperty("spring.mail.username", ""))
                && "".equals(environment.getProperty("spring.mail.password", ""));
    }

    private static boolean enabled(Environment environment, String feature) {
        return environment.getProperty("apexbank.notification." + feature, boolean.class, false);
    }

    static class Enabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return enabled(context.getEnvironment(), "delivery-enabled") || enabled(context.getEnvironment(), "cleanup-enabled")
                    || enabled(context.getEnvironment(), "reconciliation-enabled");
        }
    }
}
