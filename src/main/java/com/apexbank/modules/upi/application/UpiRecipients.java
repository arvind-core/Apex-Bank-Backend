package com.apexbank.modules.upi.application;

import com.apexbank.modules.upi.domain.identity.DefaultUpiAddress;
import com.apexbank.modules.upi.domain.identity.Upi;
import com.apexbank.modules.upi.domain.identity.UpiStatus;
import com.apexbank.modules.upi.domain.identity.UpiType;
import com.apexbank.modules.upi.infrastructure.config.UpiProperties;
import com.apexbank.modules.upi.infrastructure.persistence.identity.UpiRepository;
import com.apexbank.shared.exception.ApexBankException;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class UpiRecipients {
    private final UpiRepository upis;
    private final UpiProperties properties;

    public Address address(String input, Kind kind) {
        if (kind == Kind.PHONE) {
            try {
                return new Address(kind, input, DefaultUpiAddress.generate(input, properties.requireBankSuffix()));
            } catch (IllegalArgumentException invalid) {
                throw invalidAddress();
            } catch (IllegalStateException unavailable) {
                throw new ApexBankException("UPI_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                        "Phone payment addressing is temporarily unavailable.");
            }
        }
        if (input == null || input.length() > 94 || input.chars().anyMatch(c -> c > 127)) {
            throw invalidAddress();
        }
        String normalized = input.toLowerCase(Locale.ROOT);
        int at = normalized.indexOf('@');
        if (at < 0 || !Upi.isValidPrefix(normalized.substring(0, at))
                || !DefaultUpiAddress.isValidBankSuffix(normalized.substring(at + 1))) {
            throw invalidAddress();
        }
        return new Address(kind, normalized, normalized);
    }

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public Mapping resolve(Address address) {
        return upis.findPaymentMapping(address.lookup, address.kind == Kind.PHONE)
                .map(row -> new Mapping(row.getUpiId(), row.getAccountId())).orElseThrow(address::unavailable);
    }

    /** The caller locks both accounts before acquiring and revalidating the current UPI mapping. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockCurrent(Address address, Mapping expected) {
        upis.lockPaymentMapping(expected.upiId())
                .filter(row -> expected.accountId().equals(row.getAccountId()) && row.getStatus() == UpiStatus.ACTIVE
                        && address.lookup.equals(row.getUpiAddress())
                        && (address.kind != Kind.PHONE || row.getType() == UpiType.DEFAULT_PHONE))
                .orElseThrow(address::unavailable);
    }

    private static ApexBankException invalidAddress() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid payment address.");
    }

    public enum Kind { UPI, PHONE }

    public static final class Address {
        private final Kind kind;
        private final String input;
        private final String lookup;

        private Address(Kind kind, String input, String lookup) {
            this.kind = kind;
            this.input = input;
            this.lookup = lookup;
        }

        public Kind kind() {
            return kind;
        }

        public String input() {
            return input;
        }

        public ApexBankException unavailable() {
            String code = kind == Kind.PHONE ? "DESTINATION_PHONE_NOT_FOUND" : "DESTINATION_UPI_NOT_FOUND";
            return new ApexBankException(code, HttpStatus.NOT_FOUND, "Destination account is unavailable.");
        }
    }

    public record Mapping(UUID upiId, UUID accountId) {}
}
