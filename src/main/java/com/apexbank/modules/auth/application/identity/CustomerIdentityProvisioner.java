package com.apexbank.modules.auth.application.identity;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CustomerIdentityProvisioner {

    private final UserAccountRepository userAccountRepository;

    private final CustomerIdentityService customerIdentityService;

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID provision(
            UUID userAccountId,
            CustomerIdentityService.Profile profile,
            boolean marketingEmailEnabled,
            boolean nonCriticalTelegramEnabled
    ) {
        Objects.requireNonNull(
                userAccountId,
                "userAccountId must not be null"
        );

        UserAccount account = userAccountRepository
                .findById(userAccountId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Customer user account does not exist"
                ));

        UUID customerAccountId = account.requireCustomerAccountId();
        userAccountRepository.flush();

        return customerIdentityService.create(
                customerAccountId,
                profile,
                marketingEmailEnabled,
                nonCriticalTelegramEnabled
        );
    }
}