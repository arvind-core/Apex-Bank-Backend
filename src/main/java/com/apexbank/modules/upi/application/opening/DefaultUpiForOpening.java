package com.apexbank.modules.upi.application.opening;

import com.apexbank.modules.upi.domain.identity.UpiStatus;
import com.apexbank.modules.upi.domain.identity.UpiType;
import com.apexbank.modules.upi.infrastructure.persistence.identity.UpiRepository;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class DefaultUpiForOpening {
    private final UpiRepository upis;
    private final Clock clock;

    /** The caller holds the customer lock before checking account history and locking this reservation. */
    public Mapping lock(UUID customerId, String phoneNumber, boolean first) {
        var upi = upis.lockByCustomerAndType(customerId, UpiType.DEFAULT_PHONE)
                .orElseThrow(DefaultUpiForOpening::unavailable);
        if (!upi.getUpiAddress().startsWith(phoneNumber + "@") || first && upi.getStatus() != UpiStatus.RESERVED) {
            throw unavailable();
        }
        return new Mapping(upi.getId(), upi.getAccountId());
    }

    /** Activates the reservation locked by this account-opening transaction. */
    public void activate(UUID upiId, UUID accountId) {
        var upi = upis.findById(upiId).orElseThrow(DefaultUpiForOpening::unavailable);
        upi.activateDefaultForOpening(accountId, clock.instant().truncatedTo(ChronoUnit.MICROS));
    }

    /** The caller holds the closed account lock. An intervening remap must be preserved. */
    public void clearClosedAccount(UUID customerId, UUID accountId, Instant now) {
        upis.lockByCustomerAndType(customerId, UpiType.DEFAULT_PHONE)
                .ifPresent(upi -> upi.reserveAfterClosure(accountId, now));
    }

    private static ApexBankException unavailable() {
        return new ApexBankException("ACCOUNT_CREATION_NOT_ALLOWED", HttpStatus.CONFLICT,
                "The default phone UPI is unavailable for account opening.");
    }

    public record Mapping(UUID upiId, UUID accountId) {}
}
