package com.apexbank.modules.auth.application.registration;

import com.apexbank.modules.customer.application.identity.CustomerIdentityService;

public record RegistrationInput(
        String loginId,
        String password,
        CustomerIdentityService.Profile profile
) {

    @Override
    public String toString() {

        return "RegistrationInput[REDACTED]";
    }
}