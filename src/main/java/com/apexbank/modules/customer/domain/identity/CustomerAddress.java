package com.apexbank.modules.customer.domain.identity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Embeddable
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class CustomerAddress {

    @Column(
            name = "address_line1",
            nullable = false,
            length = 255
    )
    private String line1;

    @Column(name = "address_line2", length = 255)
    private String line2;

    @Column(name = "city", nullable = false, length = 100)
    private String city;

    @Column(name = "state", nullable = false, length = 100)
    private String state;

    @Column(
            name = "postal_code",
            nullable = false,
            length = 32
    )
    private String postalCode;

    @Column(name = "country", nullable = false, length = 2)
    private String country;

    private CustomerAddress(
            String line1,
            String line2,
            String city,
            String state,
            String postalCode,
            String country
    ) {
        this.line1 = CustomerProfileValues.requiredText(
                line1, 255, "address.line1"
        );

        this.line2 = CustomerProfileValues.optionalText(
                line2, 255, "address.line2"
        );

        this.city = CustomerProfileValues.requiredText(
                city, 100, "address.city"
        );

        this.state = CustomerProfileValues.requiredText(
                state, 100, "address.state"
        );

        this.postalCode = CustomerProfileValues.requiredText(
                postalCode, 32, "address.postalCode"
        );

        this.country =
                CustomerProfileValues.normalizeCountry(country);
    }

    public static CustomerAddress create(
            String line1,
            String line2,
            String city,
            String state,
            String postalCode,
            String country
    ) {
        return new CustomerAddress(
                line1,
                line2,
                city,
                state,
                postalCode,
                country
        );
    }
}