package com.apexbank.modules.auth.application.registration.context;

import com.apexbank.modules.customer.application.identity.CustomerIdentityService;

public record NormalizedIdentity(
        String loginId,
        CustomerIdentityService.Profile profile
) {

    @Override
    public String toString() {

        return "NormalizedRegistrationIdentity[REDACTED]";
    }
}
