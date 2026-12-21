package com.apexbank.modules.auth.application.cleanup;

import com.apexbank.shared.scheduling.AuthenticationCleanupRequested;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionException;

@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(LocalAuthenticationCleanupScheduling.Enabled.class)
@EnableScheduling
@RequiredArgsConstructor
class LocalAuthenticationCleanupScheduling {
    private final ScheduledAuthenticationCleanup cleanup;

    @Scheduled(initialDelay = 60_000, fixedDelay = 60_000)
    void tick() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(55);
        try {
            cleanup.process(new AuthenticationCleanupRequested(() ->
                    (int) Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))));
        } catch (DataAccessException | TransactionException failure) {
            log.warn("Scheduled authentication cleanup failed. The batch remains eligible for retry.");
        }
    }

    static final class Enabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var environment = context.getEnvironment();
            return ScheduledAuthenticationCleanup.enabled(environment) && environment.matchesProfiles("local & !test");
        }
    }
}
