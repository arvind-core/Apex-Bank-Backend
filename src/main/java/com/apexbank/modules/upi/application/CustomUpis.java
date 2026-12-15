package com.apexbank.modules.upi.application;

import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.upi.domain.identity.Upi;
import com.apexbank.modules.upi.domain.identity.UpiStatus;
import com.apexbank.modules.upi.domain.identity.UpiType;
import com.apexbank.modules.upi.infrastructure.config.UpiProperties;
import com.apexbank.modules.upi.infrastructure.persistence.identity.UpiRepository;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class CustomUpis {
    private static final Pattern RESERVED_PREFIX = Pattern.compile("[0-9]{8,12}");

    private final UpiRepository upis;
    private final BankConfigurationService configuration;
    private final UpiProperties properties;
    private final Clock clock;

    public static String normalizePrefix(String prefix) {
        if (!Upi.isValidPrefix(prefix) || RESERVED_PREFIX.matcher(prefix).matches()) {
            throw new ApexBankException("INVALID_UPI_PREFIX", HttpStatus.BAD_REQUEST, "Invalid custom UPI prefix.");
        }
        return prefix.toLowerCase(Locale.ROOT);
    }

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public List<Details> list(UUID customer) {
        return upis.findByCustomerIdOrderByTypeDescCreatedAtAscIdAsc(customer).stream().map(Details::from).toList();
    }

    public Optional<Details> find(UUID customer, UUID upiId) {
        return upis.findByIdAndCustomerId(upiId, customer).map(Details::from);
    }

    public Details requireOwnedCustom(UUID customer, UUID upiId) {
        return Details.from(ownedCustom(customer, upiId));
    }

    /** The caller holds the customer and eligible account locks. */
    public UUID create(UUID customer, UUID accountId, String prefix) {
        if (upis.countByAccountIdAndType(accountId, UpiType.CUSTOM) >= configuration.getMaxCustomUpisPerAccount()) {
            throw new ApexBankException("CUSTOM_UPI_LIMIT_REACHED", HttpStatus.CONFLICT,
                    "The account has reached its custom UPI limit.");
        }
        String address;
        try {
            address = normalizePrefix(prefix) + "@" + properties.requireBankSuffix();
        } catch (IllegalStateException unavailable) {
            throw new ApexBankException("UPI_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "The UPI policy is temporarily unavailable.");
        }
        var upi = Upi.createCustom(customer, accountId, address, now());
        try {
            upis.saveAndFlush(upi);
        } catch (DataIntegrityViolationException failure) {
            if (failure.getCause() instanceof ConstraintViolationException constraint
                    && "uk_upi_address".equals(constraint.getConstraintName())) {
                throw new ApexBankException("UPI_ADDRESS_UNAVAILABLE", HttpStatus.CONFLICT, "The UPI address is unavailable.");
            }
            throw failure;
        }
        return upi.getId();
    }

    /** The caller holds the customer and eligible account locks. */
    public Details setPrimary(UUID customer, UUID upiId) {
        var upi = ownedCustom(customer, upiId);
        if (!upi.isCustomPrimary()) {
            Instant now = now();
            // Flush the old selection first to satisfy the partial unique index.
            upis.findByAccountIdAndCustomPrimaryTrue(upi.getAccountId()).ifPresent(previous -> {
                previous.setCustomPrimary(false, now);
                upis.saveAndFlush(previous);
            });
            upi.setCustomPrimary(true, now);
        }
        return Details.from(upi);
    }

    /** The caller holds the eligible customer lock and the account lock, regardless of account status. */
    public void lockForDeletion(UUID customer, UUID upiId, UUID account) {
        upis.lockPaymentMapping(upiId).filter(row -> customer.equals(row.getCustomerId())
                && row.getType() == UpiType.CUSTOM && account.equals(row.getAccountId()))
                .orElseThrow(CustomUpis::notFound);
    }

    /** The caller holds the eligible customer lock. */
    public void delete(UUID customer, UUID upiId) {
        ownedCustom(customer, upiId);
        if (upis.deleteCustom(upiId, customer) != 1) {
            throw notFound();
        }
    }

    private Upi ownedCustom(UUID customer, UUID id) {
        var upi = upis.findByIdAndCustomerId(id, customer).orElseThrow(CustomUpis::notFound);
        if (upi.getType() != UpiType.CUSTOM) {
            throw new ApexBankException("DEFAULT_UPI_MANAGED_BY_BANK", HttpStatus.CONFLICT,
                    "This operation requires a custom UPI.");
        }
        return upi;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApexBankException notFound() {
        return new ApexBankException("UPI_NOT_FOUND", HttpStatus.NOT_FOUND, "UPI identity not found.");
    }

    public record Details(UUID upiId, String upiAddress, UpiType type, UUID accountId, UpiStatus status, boolean isPrimary) {
        private static Details from(Upi upi) {
            return new Details(upi.getId(), upi.getUpiAddress(), upi.getType(), upi.getAccountId(),
                    upi.getStatus(), upi.isCustomPrimary());
        }

        @Override
        public String toString() {
            return "UpiDetails[REDACTED]";
        }
    }
}
