package com.apexbank.shared.security;

import java.security.Principal;
import java.util.UUID;

public interface AuthenticatedIdentity extends Principal {

    UUID userId();

    String role();

    default UUID managerAccessGeneration() {
        return null;
    }
}
