package com.apexbank.modules.upi.domain.identity;

import java.util.regex.Pattern;

public final class DefaultUpiAddress {

    private static final int MAX_SUFFIX_LENGTH = 63;

    private static final Pattern PHONE_NUMBER_PATTERN =
            Pattern.compile("[6789][0-9]{9}");

    private static final Pattern BANK_SUFFIX_PATTERN =
            Pattern.compile("[a-z0-9]+(?:[.-][a-z0-9]+)*");

    private DefaultUpiAddress() {
    }

    public static boolean isValidBankSuffix(String bankSuffix) {

        return bankSuffix != null
                && bankSuffix.length() <= MAX_SUFFIX_LENGTH
                && BANK_SUFFIX_PATTERN
                        .matcher(bankSuffix)
                        .matches();
    }

    public static String generate(
            String phoneNumber,
            String bankSuffix
    ) {

        if (phoneNumber == null
                || !PHONE_NUMBER_PATTERN
                        .matcher(phoneNumber)
                        .matches()) {

            throw new IllegalArgumentException(
                    "Invalid default UPI phone number"
            );
        }

        if (!isValidBankSuffix(bankSuffix)) {
            throw new IllegalArgumentException(
                    "Invalid UPI bank suffix"
            );
        }

        return phoneNumber + "@" + bankSuffix;
    }
}