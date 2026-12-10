package com.apexbank.modules.auth.api.registration;

import com.apexbank.modules.auth.application.registration.RegistrationInput;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.exception.ApexBankException;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

import org.springframework.http.HttpStatus;

import tools.jackson.databind.JsonNode;

record RegistrationRequest(

        @NotNull(message = "Login ID is required.")
        JsonNode loginId,

        @NotNull(message = "Password is required.")
        JsonNode password,

        @NotNull(message = "Full name is required.")
        JsonNode fullName,

        @NotNull(message = "Date of birth is required.")
        JsonNode dateOfBirth,

        @NotNull(message = "Email is required.")
        JsonNode email,

        @NotNull(message = "Phone number is required.")
        JsonNode phoneNumber,

        @Valid
        @NotNull(message = "Address is required.")
        AddressRequest address,

        JsonNode nickname

) {

    RegistrationInput toInput() {

        if (address == null) {
            throw invalidField("address");
        }

        String submittedLoginId =
                requiredText(loginId, "loginId");

        // Password content must remain exactly as submitted.
        // The application service enforces the authoritative
        // Unicode code-point password policy.
        String submittedPassword =
                requiredString(password, "password");

        CustomerIdentityService.Profile profile =
                new CustomerIdentityService.Profile(
                        requiredText(fullName, "fullName"),
                        parseDateOfBirth(dateOfBirth),
                        requiredText(email, "email"),
                        requiredText(phoneNumber, "phoneNumber"),
                        address.toAddress(),
                        optionalString(nickname, "nickname")
                );

        return new RegistrationInput(
                submittedLoginId,
                submittedPassword,
                profile
        );
    }

    private static LocalDate parseDateOfBirth(
            JsonNode value
    ) {

        String date =
                requiredString(value, "dateOfBirth");

        if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw invalidDateOfBirth();
        }

        try {
            return LocalDate.parse(date);

        } catch (DateTimeParseException exception) {
            throw invalidDateOfBirth();
        }
    }

    private static String requiredString(
            JsonNode value,
            String field
    ) {

        if (value == null || !value.isString()) {
            throw invalidField(field);
        }

        return value.stringValue();
    }

    private static String requiredText(
            JsonNode value,
            String field
    ) {

        String text = requiredString(value, field);

        if (text.isBlank()) {
            throw invalidField(field);
        }

        return text;
    }

    private static String optionalString(
            JsonNode value,
            String field
    ) {

        if (value == null || value.isNull()) {
            return null;
        }

        return requiredString(value, field);
    }

    private static ApexBankException invalidField(
            String field
    ) {

        return new ApexBankException(
                "VALIDATION_FAILED",
                HttpStatus.BAD_REQUEST,
                "Invalid registration field: " + field + "."
        );
    }

    private static ApexBankException invalidDateOfBirth() {

        return new ApexBankException(
                "VALIDATION_FAILED",
                HttpStatus.BAD_REQUEST,
                "Date of birth must be a valid YYYY-MM-DD date."
        );
    }

    @Override
    public String toString() {
        return "RegistrationRequest[REDACTED]";
    }

    record AddressRequest(

            @NotNull(message = "Address line 1 is required.")
            JsonNode line1,

            JsonNode line2,

            @NotNull(message = "City is required.")
            JsonNode city,

            @NotNull(message = "State is required.")
            JsonNode state,

            @NotNull(message = "Postal code is required.")
            JsonNode postalCode,

            @NotNull(message = "Country is required.")
            JsonNode country

    ) {

        CustomerIdentityService.Address toAddress() {

            return new CustomerIdentityService.Address(
                    requiredText(line1, "address.line1"),
                    optionalString(line2, "address.line2"),
                    requiredText(city, "address.city"),
                    requiredText(state, "address.state"),
                    requiredText(postalCode, "address.postalCode"),
                    requiredText(country, "address.country")
            );
        }

        @Override
        public String toString() {
            return "AddressRequest[REDACTED]";
        }
    }
}
