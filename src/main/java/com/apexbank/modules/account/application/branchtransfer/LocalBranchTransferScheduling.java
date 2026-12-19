package com.apexbank.modules.account.application.branchtransfer;

import com.apexbank.shared.security.AuthHttpActivation;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Profile("local & !test & !prod")
@EnableScheduling
@RequiredArgsConstructor
class LocalBranchTransferScheduling {
    private final BranchTransferExecution transfers;
    private final Environment environment;

    @Scheduled(fixedDelay = 30_000)
    void process() {
        if (AuthHttpActivation.customerAccounts(environment) && AuthHttpActivation.organization(environment)) {
            transfers.process(null, () -> Integer.MAX_VALUE);
        }
    }
}
