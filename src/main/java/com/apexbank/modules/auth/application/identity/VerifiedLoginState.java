package com.apexbank.modules.auth.application.identity;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import java.util.UUID;

/**
 * Process-local capability issued only by the credential verifier (ArchUnit enforced).
 * The durable LOGIN context contains only its revision and role, not this object.
 */
public interface VerifiedLoginState {
    UUID accountId();
    UserRole role();
    long revision();
    boolean matches(UserAccount lockedAccount);
}
