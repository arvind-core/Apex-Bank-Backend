package com.apexbank.shared.email;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "apexbank.email")
public record EmailProperties(String from) {

    public EmailProperties {
        if (!EmailAddressValidator.isValid(from)) {
            throw new IllegalArgumentException(
                    "Invalid email sender."
            );
        }
    }
}