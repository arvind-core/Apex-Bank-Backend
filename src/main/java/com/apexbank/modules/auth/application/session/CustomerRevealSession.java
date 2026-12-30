package com.apexbank.modules.auth.application.session;

import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.time.DatabaseTime;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CustomerRevealSession {
    private final CurrentIdentityService identities;
    private final UserAccountRepository users;
    private final ObjectProvider<SessionSecurityStore> sessions;
    private final DatabaseTime time;

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID lock(AuthenticatedIdentity identity) {
        identities.lockEligibleCustomer(identity);
        if (!isCurrent(identity)) {
            throw new ApexBankException("CARD_REVEAL_AUTHENTICATION_REQUIRED", HttpStatus.UNAUTHORIZED,
                    "A current customer session is required.");
        }
        return identity.customerSessionId();
    }

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public boolean eligible(AuthenticatedIdentity identity) {
        try {
            return isCurrent(identity);
        } catch (ApexBankException unavailable) {
            return false;
        }
    }

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public void requireCurrentForPinStatus(AuthenticatedIdentity identity) {
        // Direct deployments without session management issue ordinary access tokens.
        if (sessions.getIfAvailable() == null && identity.customerSessionId() == null) {
            return;
        }
        if (!isCurrent(identity)) {
            throw new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED, "Authentication failed.");
        }
    }

    private boolean isCurrent(AuthenticatedIdentity identity) {
        if (!unexpired(identity, time.now()) || identity.customerSessionId() == null
                || users.findById(identity.userId())
                        .filter(user -> user.getAuthRevision() == identity.authenticationRevision()).isEmpty()) {
            return false;
        }
        var store = sessions.getIfAvailable();
        return store != null && !store.isBlocked(identity.customerSessionId());
    }

    public static boolean unexpired(AuthenticatedIdentity identity, Instant now) {
        return identity != null && identity.authenticationExpiresAt() != null && now.isBefore(identity.authenticationExpiresAt());
    }
}
