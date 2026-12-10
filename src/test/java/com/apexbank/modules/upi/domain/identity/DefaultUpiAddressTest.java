package com.apexbank.modules.upi.domain.identity;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DefaultUpiAddressTest {

    private static final Instant NOW =
            Instant.parse("2026-12-06T10:00:00Z");

    @ParameterizedTest
    @ValueSource(strings = {
            "6123456789",
            "7123456789",
            "8123456789",
            "9123456789"
    })
    void generatesCanonicalAddress(String phoneNumber) {

        assertThat(DefaultUpiAddress.generate(
                phoneNumber, "upi-test"
        )).isEqualTo(phoneNumber + "@upi-test");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "5123456789",
            "987654321",
            "98765432101",
            "+919876543210",
            " 9876543210",
            "9876543210 ",
            "98765 43210",
            "9876543210\n",
            "987654321a",
            "９８７６５４３２１０"
    })
    void rejectsInvalidPhoneNumber(String phoneNumber) {

        assertThatThrownBy(() ->
                DefaultUpiAddress.generate(
                        phoneNumber, "upi-test"
                )
        )
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid default UPI phone number");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "a",
            "upi",
            "upi-test",
            "upi.test",
            "upi123"
    })
    void acceptsCanonicalSuffix(String suffix) {

        assertThat(DefaultUpiAddress.isValidBankSuffix(suffix))
                .isTrue();

        assertThat(DefaultUpiAddress.generate(
                "9876543210", suffix
        )).isEqualTo("9876543210@" + suffix);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            " ",
            "UPI",
            "@upi",
            "upi@test",
            "upi test",
            "upi\t",
            "upi\n",
            "upi\r",
            "upi\u0000",
            "-upi",
            "upi-",
            ".upi",
            "upi.",
            "upi..test",
            "upi--test",
            "upi_test",
            "upi/test",
            "upi\u00A0test",
            "upi\u200Btest"
    })
    void rejectsMalformedSuffix(String suffix) {

        assertThat(DefaultUpiAddress.isValidBankSuffix(suffix))
                .isFalse();

        assertThatThrownBy(() ->
                DefaultUpiAddress.generate(
                        "9876543210", suffix
                )
        )
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid UPI bank suffix");
    }

    @Test
    void enforcesSuffixLengthBoundary() {

        assertThat(DefaultUpiAddress.isValidBankSuffix(
                "a".repeat(63)
        )).isTrue();

        assertThat(DefaultUpiAddress.isValidBankSuffix(
                "a".repeat(64)
        )).isFalse();
    }

    @Test
    void createsOnlyReservedDefaultIdentity() {

        UUID customerId = UUID.randomUUID();

        Upi upi = Upi.reserveDefault(
                customerId,
                "9876543210",
                "upi-test",
                NOW
        );

        assertThat(upi.getId()).isNull();
        assertThat(upi.getCustomerId()).isEqualTo(customerId);
        assertThat(upi.getUpiAddress())
                .isEqualTo("9876543210@upi-test");
        assertThat(upi.getType())
                .isEqualTo(UpiType.DEFAULT_PHONE);
        assertThat(upi.getStatus())
                .isEqualTo(UpiStatus.RESERVED);
        assertThat(upi.getAccountId()).isNull();
        assertThat(upi.getCreatedAt()).isEqualTo(NOW);
        assertThat(upi.getUpdatedAt()).isEqualTo(NOW);
    }

    @Test
    void rejectsMissingCustomerIdentifier() {

        assertThatThrownBy(() ->
                Upi.reserveDefault(
                        null,
                        "9876543210",
                        "upi-test",
                        NOW
                )
        ).isInstanceOf(NullPointerException.class);
    }

    @Test
    void rejectsMissingTimestamp() {

        assertThatThrownBy(() ->
                Upi.reserveDefault(
                        UUID.randomUUID(),
                        "9876543210",
                        "upi-test",
                        null
                )
        ).isInstanceOf(NullPointerException.class);
    }
}