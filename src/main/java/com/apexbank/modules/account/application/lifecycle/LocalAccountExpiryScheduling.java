package com.apexbank.modules.account.application.lifecycle;

import com.apexbank.modules.account.application.branchtransfer.BranchTransferExpiry;
import com.apexbank.modules.account.application.closure.AccountClosures;
import com.apexbank.modules.account.application.moneyrequest.MoneyRequests;
import com.apexbank.modules.account.application.quotation.PaymentQuotes;
import com.apexbank.shared.scheduling.RequestCleanupActivation;
import com.apexbank.shared.security.AuthHttpActivation;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.account.http-enabled", havingValue = "true")
@Profile("local & !test & !prod")
@EnableScheduling
@RequiredArgsConstructor
class LocalAccountExpiryScheduling {
    private final AccountExpiry expiry;
    private final AccountClosures closures;
    private final BranchTransferExpiry branchTransfers;
    private final MoneyRequests moneyRequests;
    private final PaymentQuotes paymentQuotes;
    private final Environment environment;

    @Scheduled(fixedDelay = 30_000)
    void process() {
        if (AuthHttpActivation.customerAccounts(environment)) {
            expiry.expireBatch();
            if (!RequestCleanupActivation.enabled(environment)) {
                closures.removeExpiredBatch();
                branchTransfers.removeExpiredBatch();
                moneyRequests.removeExpiredBatch(MoneyRequests.MAX_EXPIRY_BATCH_SIZE);
                paymentQuotes.removeExpiredBatch(expiry.now(), 100);
            }
        }
    }
}
