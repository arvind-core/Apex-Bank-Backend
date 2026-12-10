package com.apexbank.modules.customer.domain.identity;

import java.util.Locale;
import java.util.regex.Pattern;

final class CustomerProfileValues {

    private static final Pattern PHONE_NUMBER_PATTERN = Pattern.compile("[6789][0-9]{9}");

    private static final Pattern COUNTRY_PATTERN = Pattern.compile("[A-Z]{2}");

    private CustomerProfileValues() {
    }

    static String requiredText(
            String value,
            int maximumLength,
            String field
    ) {
        if (value == null
                || value.codePoints()
                .anyMatch(Character::isISOControl)) {
            throw invalid(field);
        }

        String normalized = value.trim();

        if (normalized.isBlank()
                || normalized.length() > maximumLength) {
            throw invalid(field);
        }

        return normalized;
    }

    static String optionalText(
            String value,
            int maximumLength,
            String field
    ) {
        return value == null
                ? null
                : requiredText(value, maximumLength, field);
    }

    static String normalizeEmail(String value) {
        String normalized = requiredText(
                value, 254, "email"
        ).toLowerCase(Locale.ROOT);

        int separator = normalized.indexOf('@');

        if (normalized.length() > 254
                || separator <= 0
                || separator == normalized.length() - 1
                || separator != normalized.lastIndexOf('@')
                || normalized.codePoints().anyMatch(
                character ->
                        Character.isWhitespace(character)
                                || Character.isSpaceChar(character)
                                || Character.isISOControl(character)
        )) {

            throw invalid("email");
        }

        return normalized;
    }

    static String validatePhoneNumber(String value) {
        if (value == null
                || !PHONE_NUMBER_PATTERN.matcher(value).matches()) {
            throw invalid("phoneNumber");
        }

        return value;
    }

    static String normalizeCountry(String value) {
        String normalized = requiredText(
                value, 2, "country"
        ).toUpperCase(Locale.ROOT);

        if (!COUNTRY_PATTERN.matcher(normalized).matches()) {
            throw invalid("country");
        }

        return normalized;
    }

    private static IllegalArgumentException invalid(String field) {
        return new IllegalArgumentException(
                "Invalid customer profile field: " + field
        );
    }
}