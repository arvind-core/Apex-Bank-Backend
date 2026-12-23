package com.apexbank.modules.auth.infrastructure.security.jwt;

import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.shared.security.AuthenticatedIdentity;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;

record JwtAuthenticatedIdentity(
        UUID userId,
        UserRole userRole,
        UUID managerAccessGeneration,
        long authenticationRevision,
        UUID customerSessionId,
        Instant authenticationExpiresAt
) implements AuthenticatedIdentity, OAuth2AuthenticatedPrincipal {

    JwtAuthenticatedIdentity(UUID userId, UserRole role) {
        this(userId, role, null, 0, null, null);
    }

    JwtAuthenticatedIdentity {

        if (!JwtTokenValidator.isValidUserId(userId)) {
            throw new IllegalArgumentException(
                    "Valid user account ID is required"
            );
        }

        Objects.requireNonNull(
                userRole,
                "User role is required"
        );
    }

    @Override
    public String getName() {

        return userId.toString();
    }

    @Override
    public String role() {

        return userRole.name();
    }

    @Override
    public Map<String, Object> getAttributes() {

        return Map.of(
                "sub", userId.toString(),
                "role", userRole.name()
        );
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {

        return List.of(
                new SimpleGrantedAuthority(
                        "ROLE_" + userRole.name()
                )
        );
    }

    @Override
    public String toString() {

        return "JwtAuthenticatedIdentity[REDACTED]";
    }
}
