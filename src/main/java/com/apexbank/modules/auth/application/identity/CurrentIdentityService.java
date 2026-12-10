package com.apexbank.modules.auth.application.identity;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.customer.application.profile.CustomerProfileIdentity;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CurrentIdentityService implements CustomerProfileIdentity {
    private final UserAccountRepository accounts;
    private final IdentityEligibilityService eligibility;

    CurrentIdentityService(UserAccountRepository accounts, IdentityEligibilityService eligibility) {
        this.accounts = accounts;
        this.eligibility = eligibility;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Identity current(AuthenticatedIdentity identity) {
        var account = requireEligibleAccount(identity);
        return new Identity(account.getId(), account.getRole(), account.getStatus());
    }

    @Override
    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public String requireLoginId(AuthenticatedIdentity identity) {
        var account = requireEligibleAccount(identity);
        if (account.getRole() != UserRole.CUSTOMER) {
            throw new ApexBankException("ACCESS_DENIED", HttpStatus.FORBIDDEN, "Access denied.");
        }
        return account.getLoginId();
    }

    private UserAccount requireEligibleAccount(AuthenticatedIdentity identity) {
        if (identity == null || identity.userId() == null) {
            throw rejected();
        }
        var account = accounts.findById(identity.userId()).orElseThrow(CurrentIdentityService::rejected);
        if (!account.getRole().name().equals(identity.role()) || !eligibility.isEligible(account)) {
            throw rejected();
        }
        return account;
    }

    private static ApexBankException rejected() {
        return new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED,
                "Authentication failed.");
    }

    public record Identity(UUID userId, UserRole role, UserAccountStatus status) {
        @Override public String toString() { return "CurrentIdentity[REDACTED]"; }
    }
}
