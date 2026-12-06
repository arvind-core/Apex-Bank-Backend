package com.apexbank.modules.upi.application.initialization;

import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.upi.domain.identity.Upi;
import com.apexbank.modules.upi.domain.identity.UpiType;
import com.apexbank.modules.upi.infrastructure.config.UpiProperties;
import com.apexbank.modules.upi.infrastructure.persistence.identity.UpiRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
public class DefaultUpiReservationService {

    private final CustomerIdentityService customerIdentityService;

    private final UpiProperties upiProperties;

    private final UpiRepository upiRepository;

    private final Clock clock;

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID reserve(UUID customerId) {

        if (TransactionSynchronizationManager
                .isCurrentTransactionReadOnly()) {

            throw new IllegalTransactionStateException(
                    "Default UPI reservation requires "
                            + "a writable transaction"
            );
        }

        Objects.requireNonNull(
                customerId,
                "customerId must not be null"
        );

        String phoneNumber = customerIdentityService
                .requirePhoneNumberForUpdate(customerId);

        String bankSuffix =
                upiProperties.requireBankSuffix();

        if (upiRepository.existsByCustomerIdAndType(
                customerId,
                UpiType.DEFAULT_PHONE
        )) {

            throw new IllegalStateException(
                    "Default UPI is already reserved for customer"
            );
        }

        Instant now = clock.instant()
                .truncatedTo(ChronoUnit.MICROS);

        Upi upi = Upi.reserveDefault(
                customerId,
                phoneNumber,
                bankSuffix,
                now
        );

        Upi savedUpi = upiRepository.saveAndFlush(upi);

        return savedUpi.getId();
    }
}