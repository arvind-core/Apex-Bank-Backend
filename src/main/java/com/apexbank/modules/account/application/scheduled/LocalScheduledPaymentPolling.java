package com.apexbank.modules.account.application.scheduled;

import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentReadStore;
import com.apexbank.shared.security.AuthHttpActivation;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.account.scheduled-payment-local-enabled", havingValue = "true")
@Profile("local & !test & !prod")
@EnableScheduling
@RequiredArgsConstructor
@Slf4j
class LocalScheduledPaymentPolling {
    private static final int BATCH_SIZE = 50;

    private final ScheduledPaymentReadStore reads;
    private final ExecuteScheduledPayment execution;
    private final Environment environment;

    @Scheduled(fixedDelay = 30_000)
    void process() {
        if (AuthHttpActivation.customerAccounts(environment)) {
            execute(reads.findMissed(BATCH_SIZE));
            execute(reads.findDue(BATCH_SIZE));
        }
    }

    private void execute(List<UUID> ids) {
        for (UUID id : ids) {
            try {
                execution.execute(id);
            } catch (RuntimeException failure) {
                log.warn("Local scheduled payment invocation for {} aborted ({})", id, failure.getClass().getSimpleName());
            }
        }
    }
}
