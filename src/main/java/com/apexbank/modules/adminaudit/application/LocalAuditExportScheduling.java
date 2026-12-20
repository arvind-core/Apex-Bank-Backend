package com.apexbank.modules.adminaudit.application;

import com.apexbank.shared.security.AuthHttpActivation;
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
@Profile("local & !test & !prod")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.audit.export-worker-enabled", havingValue = "true")
@EnableScheduling
@RequiredArgsConstructor
@Slf4j
class LocalAuditExportScheduling {
    private final AuditExportWorker worker;
    private final Environment environment;

    @Scheduled(fixedDelay = 5_000)
    void process() {
        if (AuthHttpActivation.organization(environment)) {
            try {
                worker.runBatch();
            } catch (RuntimeException failure) {
                log.warn("Audit export worker batch interrupted. Pending leases remain recoverable.");
            }
        }
    }
}
