package com.apexbank.modules.auth.application.session;

import java.time.Instant;
import java.util.UUID;

/** Mandatory distributed admission and single-use refresh enforcement. */
public interface SessionSecurityStore {
    void admit(String trustedClientIp);

    boolean claimRotation(UUID tokenId, Instant expiresAt);

    boolean revoke(UUID tokenId, Instant expiresAt);

    boolean isBlocked(UUID tokenId);
}
