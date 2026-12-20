package com.apexbank.modules.auth.application.identity;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.ManagerReactivationStore;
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
    private final ManagerReactivationStore reactivation;

    CurrentIdentityService(UserAccountRepository accounts, IdentityEligibilityService eligibility, ManagerReactivationStore reactivation) {
        this.accounts = accounts;
        this.eligibility = eligibility;
        this.reactivation = reactivation;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Identity current(AuthenticatedIdentity identity) {
        var account = requireEligibleAccount(identity, false);
        return new Identity(account.getId(), account.getRole(), account.getStatus());
    }

    @Override
    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public String requireEligibleCustomer(AuthenticatedIdentity identity) {
        return requireCustomer(identity, false).getLoginId();
    }

    @Override
    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public boolean isEligiblePhotoSubject(UUID userId) {
        return accounts.findById(userId).filter(account -> account.getRole() == UserRole.CUSTOMER)
                .filter(eligibility::isEligible).isPresent();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockEligibleCustomer(AuthenticatedIdentity identity) {
        requireCustomer(identity, true);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockEligibleReviewOwner(UUID userId) {
        return accounts.findByIdForUpdate(userId).filter(account -> account.getRole() == UserRole.CUSTOMER)
                .filter(eligibility::isEligible).isPresent();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID lockEligibleAdmin(AuthenticatedIdentity identity) {
        return requireAdmin(identity, true);
    }

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public void requireEligibleAdmin(AuthenticatedIdentity identity) {
        requireAdmin(identity, false);
    }

    /** Rechecks the persisted actor of accepted Admin work without creating an authenticated session. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockEligibleRecordedAdmin(UUID actor) {
        return accounts.findByIdForUpdate(actor).filter(account -> account.getRole() == UserRole.ADMIN)
                .filter(eligibility::isEligibleWithEmployeeLock).isPresent();
    }

    private UUID requireAdmin(AuthenticatedIdentity identity, boolean lock) {
        if (identity == null) {
            throw new ApexBankException("AUTHENTICATION_REQUIRED", HttpStatus.UNAUTHORIZED,
                    "Authentication is required.");
        }
        if (!UserRole.ADMIN.name().equals(identity.role())) {
            throw new ApexBankException("ACCESS_DENIED", HttpStatus.FORBIDDEN, "Access denied.");
        }
        return requireEligibleAccount(identity, lock, lock).getId();
    }

    private UserAccount requireCustomer(AuthenticatedIdentity identity, boolean lock) {
        var account = requireEligibleAccount(identity, lock);
        if (account.getRole() != UserRole.CUSTOMER) {
            throw new ApexBankException("ACCESS_DENIED", HttpStatus.FORBIDDEN, "Access denied.");
        }
        return account;
    }

    private UserAccount requireEligibleAccount(AuthenticatedIdentity identity, boolean lock) {
        return requireEligibleAccount(identity, lock, false);
    }

    private UserAccount requireEligibleAccount(AuthenticatedIdentity identity, boolean lock, boolean lockEmployee) {
        if (identity == null || identity.userId() == null) {
            throw rejected();
        }
        var account = (lock ? accounts.findByIdForUpdate(identity.userId()) : accounts.findById(identity.userId()))
                .orElseThrow(CurrentIdentityService::rejected);
        if (!account.getRole().name().equals(identity.role())
                || !reactivation.matchesAccessGeneration(account, identity.managerAccessGeneration())) {
            throw rejected();
        }
        boolean eligible = lockEmployee ? eligibility.isEligibleWithEmployeeLock(account) : eligibility.isEligible(account);
        if (!eligible) {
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
