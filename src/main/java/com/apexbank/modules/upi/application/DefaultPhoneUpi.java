package com.apexbank.modules.upi.application;

import com.apexbank.modules.upi.application.initialization.DefaultUpiReservationService;
import com.apexbank.modules.upi.domain.identity.Upi;
import com.apexbank.modules.upi.domain.identity.UpiStatus;
import com.apexbank.modules.upi.domain.identity.UpiType;
import com.apexbank.modules.upi.infrastructure.persistence.identity.UpiRepository;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class DefaultPhoneUpi {
    private final UpiRepository upis;
    private final Clock clock;
    private final DefaultUpiReservationService reservations;

    /** The caller holds the customer lock before checking account history and locking this reservation. */
    public Mapping lock(UUID customerId, String phoneNumber, boolean first) {
        var upi = upis.lockByCustomerAndType(customerId, UpiType.DEFAULT_PHONE)
                .orElseThrow(DefaultPhoneUpi::unavailable);
        if (!upi.getUpiAddress().startsWith(phoneNumber + "@") || first && upi.getStatus() != UpiStatus.RESERVED) {
            throw unavailable();
        }
        return new Mapping(upi.getId(), upi.getAccountId());
    }

    /** Activates the reservation locked by this account-opening transaction. */
    public void activate(UUID upiId, UUID accountId) {
        activateReservation(upiId, accountId);
    }

    private void activateReservation(UUID upiId, UUID accountId) {
        var upi = upis.findById(upiId).orElseThrow(DefaultPhoneUpi::unavailable);
        upi.activateDefaultForOpening(accountId, clock.instant().truncatedTo(ChronoUnit.MICROS));
    }

    /** The caller holds the closed account lock. An intervening default remap must be preserved. */
    public void clearClosedAccount(UUID customerId, UUID accountId, Instant now,
                                   Consumer<List<UUID>> beforeCustomDeletion) {
        var locked = upis.lockForAccountClosure(customerId, accountId);
        beforeCustomDeletion.accept(locked.stream().filter(upi -> upi.getType() == UpiType.CUSTOM)
                .map(Upi::getId).toList());
        locked.stream().filter(upi -> upi.getType() == UpiType.DEFAULT_PHONE)
                .forEach(upi -> upi.reserveAfterClosure(accountId, now));
        upis.deleteCustomForClosedAccount(accountId, customerId);
    }

    /** The caller holds the customer's eligible target account lock. */
    public Remap remap(UUID customerId, UUID accountId) {
        var upi = upis.lockByCustomerAndType(customerId, UpiType.DEFAULT_PHONE)
                .orElseThrow(() -> new ApexBankException("DEFAULT_PHONE_UPI_UNAVAILABLE", HttpStatus.CONFLICT,
                        "The default phone UPI is unavailable."));
        UUID previous = upi.getAccountId();
        boolean changed = upi.remapDefault(accountId, clock.instant().truncatedTo(ChronoUnit.MICROS));
        return new Remap(upi.getId(), upi.getUpiAddress(), previous, changed);
    }

    /** Observes the default without loading a managed entity before the affected accounts are locked. */
    public ReplacementMapping observeReplacement(UUID customer, String phone) {
        return upis.observeDefaultPhone(customer).filter(row -> row.getAddress().startsWith(phone + "@"))
                .map(row -> new ReplacementMapping(row.getUpiId(), row.getAccountId(), row.getUpdatedAt()))
                .orElseThrow(DefaultPhoneUpi::changed);
    }

    /** The caller holds the owning identity and affected account locks. */
    public void lockReplacement(UUID customer, String phone, ReplacementMapping expected) {
        var current = upis.lockByCustomerAndType(customer, UpiType.DEFAULT_PHONE).orElseThrow(DefaultPhoneUpi::changed);
        if (!current.getUpiAddress().startsWith(phone + "@")
                || !expected.equals(new ReplacementMapping(current.getId(), current.getAccountId(), current.getUpdatedAt()))) {
            throw changed();
        }
    }

    /** Retires the already locked default after scheduled source instructions have been removed. */
    public void retireForReplacement(UUID customer, UUID id) {
        var previous = upis.findByIdAndCustomerId(id, customer)
                .filter(upi -> upi.getType() == UpiType.DEFAULT_PHONE).orElseThrow(DefaultPhoneUpi::changed);
        upis.delete(previous);
        upis.flush();
    }

    /** Reserves a new identity from the customer's locked, updated number. */
    public UUID createReplacement(UUID customer, UUID eligibleAccount) {
        UUID replacement = reservations.reserve(customer);
        if (eligibleAccount != null) {
            activateReservation(replacement, eligibleAccount);
        }
        return replacement;
    }

    private static ApexBankException changed() {
        return new ApexBankException("CONCURRENT_PROFILE_CHANGE", HttpStatus.CONFLICT,
                "The default payment address changed. Start a fresh verification.");
    }

    public record ReplacementMapping(UUID upiId, UUID accountId, Instant updatedAt) {}

    private static ApexBankException unavailable() {
        return new ApexBankException("ACCOUNT_CREATION_NOT_ALLOWED", HttpStatus.CONFLICT,
                "The default phone UPI is unavailable for account opening.");
    }

    public record Mapping(UUID upiId, UUID accountId) {}

    public record Remap(UUID upiId, String upiAddress, UUID previousAccountId, boolean changed) {
        @Override
        public String toString() {
            return "DefaultPhoneUpiRemap[REDACTED]";
        }
    }
}
