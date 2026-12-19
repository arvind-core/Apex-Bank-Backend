package com.apexbank.modules.organization.application.decommission;

import com.apexbank.shared.security.AuthHttpActivation;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@Profile("local & !test & !prod")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableScheduling
@RequiredArgsConstructor
class LocalBranchDecommissionScheduling {
    private final BranchDecommissionExecution worker;
    private final Environment environment;

    @Scheduled(fixedDelay = 30_000)
    void process() {
        if (AuthHttpActivation.organization(environment)) {
            worker.process(null, () -> Integer.MAX_VALUE);
        }
    }
}
