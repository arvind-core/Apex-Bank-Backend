package com.apexbank.modules.auth.infrastructure.security.jwt;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "apexbank.auth.jwt")
record JwtCryptoProperties(
        boolean enabled,
        String accessSigningKey,
        String refreshSigningKey
) {

    @Override
    public String toString() {
        return "JwtCryptoProperties[enabled="
                + enabled
                + ", accessSigningKey=REDACTED"
                + ", refreshSigningKey=REDACTED]";
    }
}