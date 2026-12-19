package com.apexbank.modules.customer.domain.profile;

import com.apexbank.modules.customer.domain.identity.Customer;
import com.apexbank.modules.customer.domain.identity.CustomerAddress;
import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ProfileChanges(String fullName, Address address) {
    public ProfileChanges normalized() {
        if (fullName == null && address == null) {
            throw new IllegalArgumentException("Provide a name or address.");
        }
        return new ProfileChanges(fullName == null ? null : checkedText(Customer.normalizeFullName(fullName)),
                address == null ? null : Address.from(address.toCustomerAddress()));
    }

    public ProfileChanges currentValuesOf(Customer customer) {
        return new ProfileChanges(fullName == null ? null : customer.getFullName(),
                address == null ? null : Address.from(customer.getAddress()));
    }

    public static String checkedText(String value) {
        if (value != null && (value.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))
                || value.codePoints().anyMatch(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE))) {
            throw new IllegalArgumentException("Invalid profile text.");
        }
        return value;
    }

    public record Address(String line1, String line2, String city, String state, String postalCode, String country) {
        public CustomerAddress toCustomerAddress() {
            return CustomerAddress.create(checkedText(line1), checkedText(line2), checkedText(city), checkedText(state),
                    checkedText(postalCode), checkedText(country));
        }

        public static Address from(CustomerAddress address) {
            return new Address(address.getLine1(), address.getLine2(), address.getCity(), address.getState(),
                    address.getPostalCode(), address.getCountry());
        }

        @Override
        public String toString() {
            return "Address[REDACTED]";
        }
    }

    @Override
    public String toString() {
        return "ProfileChanges[REDACTED]";
    }
}
