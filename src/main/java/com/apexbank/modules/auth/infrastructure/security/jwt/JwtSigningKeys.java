package com.apexbank.modules.auth.infrastructure.security.jwt;

import java.util.Objects;
import javax.crypto.SecretKey;

record JwtSigningKeys(
        SecretKey accessKey,
        SecretKey refreshKey
) {

    JwtSigningKeys {
        Objects.requireNonNull(
                accessKey,
                "Access signing key is required"
        );

        Objects.requireNonNull(
                refreshKey,
                "Refresh signing key is required"
        );
    }

    @Override
    public String toString() {
        return "JwtSigningKeys[REDACTED]";
    }
}