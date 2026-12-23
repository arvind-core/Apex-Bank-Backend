package com.apexbank.shared.security;

import java.security.Principal;
import java.util.UUID;
import java.time.Instant;

public interface AuthenticatedIdentity extends Principal {

    UUID userId();

    String role();

    default long authenticationRevision() {
        return 0;
    }

    default UUID customerSessionId() {
        return null;
    }

    default Instant authenticationExpiresAt() {
        return null;
    }

    default UUID managerAccessGeneration() {
        return null;
    }
}
