package com.apexbank.modules.auth.infrastructure.security.jwt;

import java.time.Duration;
import java.util.Set;

enum JwtTokenType {

    ACCESS(
            "access",
            "apexbank-api",
            Duration.ofMinutes(5),
            Set.of(
                    "iss",
                    "aud",
                    "sub",
                    "iat",
                    "exp",
                    "token_use",
                    "role"
            )
    ),

    REFRESH(
            "refresh",
            "apexbank-session-renewal",
            Duration.ofHours(2),
            Set.of(
                    "iss",
                    "aud",
                    "sub",
                    "iat",
                    "exp",
                    "token_use",
                    "userId",
                    "tokenId",
                    "authRevision"
            )
    );

    static final String ISSUER = "apexbank";
    static final String MANAGER_ACCESS_GENERATION = "managerAccessGeneration";

    private final String purpose;
    private final String audience;
    private final Duration lifetime;
    private final Set<String> requiredClaims;

    JwtTokenType(
            String purpose,
            String audience,
            Duration lifetime,
            Set<String> requiredClaims
    ) {
        this.purpose = purpose;
        this.audience = audience;
        this.lifetime = lifetime;
        this.requiredClaims = requiredClaims;
    }

    String purpose() {
        return purpose;
    }

    String audience() {
        return audience;
    }

    Duration lifetime() {
        return lifetime;
    }

    Set<String> requiredClaims() {
        return requiredClaims;
    }
}
