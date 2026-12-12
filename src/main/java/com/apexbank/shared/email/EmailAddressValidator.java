package com.apexbank.shared.email;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

public final class EmailAddressValidator {

    private EmailAddressValidator() {
    }

    public static boolean isValid(String address) {
        if (address == null
                || address.isBlank()
                || containsControlCharacters(address)) {
            return false;
        }

        try {
            InternetAddress[] addresses =
                    InternetAddress.parse(address, true);

            if (addresses.length != 1
                    || addresses[0].isGroup()
                    || addresses[0].getPersonal() != null
                    || !address.equals(addresses[0].getAddress())) {
                return false;
            }

            addresses[0].validate();

            return true;

        } catch (AddressException exception) {
            return false;
        }
    }

    static boolean containsControlCharacters(String value) {
        return value.codePoints()
                .anyMatch(Character::isISOControl);
    }
}