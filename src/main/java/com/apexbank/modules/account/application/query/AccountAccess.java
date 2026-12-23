package com.apexbank.modules.account.application.query;

import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.account.domain.AccountClosureRequest;
import com.apexbank.modules.account.infrastructure.persistence.AccountClosureRequestRepository;
import com.apexbank.modules.account.application.query.AccountViews.Details;
import com.apexbank.modules.account.domain.Account.Status;
import com.apexbank.modules.account.infrastructure.persistence.AccountReadStore;
import com.apexbank.modules.account.infrastructure.persistence.AccountRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.customer.application.profile.CustomerProfileIdentity;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
public class AccountAccess {
    private final CustomerProfileIdentity identities;
    private final CustomerIdentityService customers;
    private final AccountRepository accounts;
    private final AccountExpiry expiry;
    private final AccountReadStore reads;
    private final AccountClosureRequestRepository closures;

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public UUID requireReadableCustomer(AuthenticatedIdentity identity) {
        return readableCustomer(identity);
    }

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public Details requireReadableAccount(AuthenticatedIdentity identity, UUID accountId) {
        return reads.findOwned(readableCustomer(identity), accountId).orElseThrow(AccountAccess::notFound);
    }

    /** Authorizes and locks one source account in the caller's writable business transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public LockedAccount lockForFinancialActivity(AuthenticatedIdentity identity, UUID accountId) {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("Financial account authorization requires a writable transaction");
        }
        return lockEligibleAccount(lockCustomer(identity), accountId);
    }

    /** The caller holds the eligible customer lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public LockedAccount lockEligibleAccount(UUID customerId, UUID accountId) {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("Financial account authorization requires a writable transaction");
        }
        var account = lockOwnedAccount(customerId, accountId);
        expiry.reconcile(account);
        if (account.getStatus() != Status.ACTIVE) {
            throw new ApexBankException("ACCOUNT_NOT_ACTIVE", HttpStatus.CONFLICT,
                    "The account is unavailable for financial activity.");
        }
        return new LockedAccount(account.getId(), account.getCustomerId(), account.getBranchId(), account.balance());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID lockCustomer(AuthenticatedIdentity identity) {
        identities.lockEligibleCustomer(identity);
        return customers.lockAccountCustomer(identity.userId())
                .orElseThrow(AccountAccess::authenticationFailed).customerId();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Account lockOwnedAccount(AuthenticatedIdentity identity, UUID accountId) {
        return lockOwnedAccount(lockCustomer(identity), accountId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Account lockOwnedAccount(UUID customerId, UUID accountId) {
        return lockOwnedAccountIfPresent(customerId, accountId).orElseThrow(AccountAccess::notFound);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Account> lockOwnedAccountIfPresent(UUID customerId, UUID accountId) {
        return accounts.findOwnedForUpdate(accountId, customerId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Account lockAccountAtBranch(UUID branchId, UUID accountId) {
        return accounts.findAtBranchForUpdate(accountId, branchId).orElseThrow(AccountAccess::notFound);
    }

    /** The caller holds the customer and review branch locks. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockLoanDestination(UUID customerId, UUID branchId, UUID accountId) {
        var account = accounts.findOwnedForUpdate(accountId, customerId).orElse(null);
        if (account == null || !branchId.equals(account.getBranchId())) {
            return false;
        }
        Instant now = expiry.now();
        expiry.reconcile(account, now);
        return account.getStatus() == Status.ACTIVE
                && !closures.existsByAccountIdAndStatusAndValidTillAfter(accountId, AccountClosureRequest.Status.PENDING, now);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public long lockRoutingRevision(UUID owner, UUID account) {
        return lockOwnedAccount(owner, account).getBranchRoutingRevision();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public DebitCardAccount lockForDebitCard(UUID customerId, UUID accountId) {
        return debitCardAccount(lockOwnedAccount(customerId, accountId));
    }

    /** Checks effective eligibility under the account lock without triggering lifecycle writes. */
    @Transactional(propagation = Propagation.MANDATORY)
    public DebitCardAccount lockForDebitCardReveal(UUID customerId, UUID accountId) {
        var account = lockOwnedAccount(customerId, accountId);
        return debitCardAccount(account, account.eligibleForTransferAt(expiry.now()));
    }

    /** The caller holds Manager authorization for the selected branch. */
    @Transactional(propagation = Propagation.MANDATORY)
    public DebitCardAccount lockBranchDebitCardAccount(UUID branchId, UUID accountId) {
        return debitCardAccount(lockAccountAtBranch(branchId, accountId));
    }

    /** The caller holds the customer lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasActiveAccountInBranch(UUID customerId, UUID branchId) {
        for (Account account : accounts.lockPotentialPaymentAccountsAtBranch(customerId, branchId)) {
            expiry.reconcile(account);
            if (account.getStatus() == Status.ACTIVE) {
                return true;
            }
        }
        return false;
    }

    private DebitCardAccount debitCardAccount(Account account) {
        expiry.reconcile(account);
        return debitCardAccount(account, account.getStatus() == Status.ACTIVE);
    }

    private static DebitCardAccount debitCardAccount(Account account, boolean active) {
        return new DebitCardAccount(account.getAccountType(), active,
                account.getUpdatedAt(), account.getCustomerId(), account.getBranchId(), account.getAccountNumber(), account.balance());
    }

    public record DebitCardAccount(AccountType type, boolean active, Instant lastChangedAt,
                                   UUID customerId, UUID branchId, String number, Money balance) {
        @Override
        public String toString() {
            return "DebitCardAccount[REDACTED]";
        }
    }

    /** The caller holds this account's row lock from debit-card authorization. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void debitCardPurchase(UUID customerId, UUID accountId, Money amount, Instant postedAt) {
        lockOwnedAccount(customerId, accountId).debitCardPurchase(amount, postedAt);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentSource lockCreditCardPaymentSource(UUID owner, UUID id) {
        return lockPaymentSource(owner, id);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentSource lockLoanPaymentSource(UUID owner, UUID id) {
        return lockPaymentSource(owner, id);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean canReplaceLoanMandate(PaymentSource source, Instant servicedAt) {
        if (!source.active()) {
            return false;
        }
        // Closure deadlines use database time. The loan update guard also checks the servicing time.
        Instant accountNow = expiry.now();
        Instant closureCutoff = accountNow.isBefore(servicedAt) ? accountNow : servicedAt;
        return !closures.existsByAccountIdAndStatusAndValidTillAfter(
                source.id(), AccountClosureRequest.Status.PENDING, closureCutoff);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void debitLoanPayment(PaymentSource source, Money amount, Instant postedAt) {
        lockOwnedAccount(source.customerId(), source.id()).debitLoanPayment(amount, postedAt);
    }

    private PaymentSource lockPaymentSource(UUID owner, UUID id) {
        var account = lockOwnedAccount(owner, id);
        expiry.reconcile(account);
        return new PaymentSource(account.getId(), owner, account.getBranchId(), account.getAccountNumber(),
                account.getStatus() == Status.ACTIVE, account.balance());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void debitCreditCardPayment(PaymentSource source, Money amount, Instant postedAt) {
        lockOwnedAccount(source.customerId(), source.id()).debitCreditCardPayment(amount, postedAt);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void creditLoanProceeds(UUID customer, UUID account, Money amount, Instant postedAt) {
        lockOwnedAccount(customer, account).creditLoanProceeds(amount, postedAt);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void creditCardBalanceSettlement(PaymentSource destination, Money amount, Instant postedAt) {
        lockOwnedAccount(destination.customerId(), destination.id()).creditCardBalanceSettlement(amount, postedAt);
    }

    public record PaymentSource(UUID id, UUID customerId, UUID branchId, String number, boolean active, Money balance) {
        @Override
        public String toString() {
            return "PaymentSource[REDACTED]";
        }
    }

    private UUID readableCustomer(AuthenticatedIdentity identity) {
        Integer isolation = TransactionSynchronizationManager.getCurrentTransactionIsolationLevel();
        if (!TransactionSynchronizationManager.isCurrentTransactionReadOnly() || isolation == null
                || isolation < TransactionDefinition.ISOLATION_REPEATABLE_READ) {
            throw new IllegalTransactionStateException("Account reads require a repeatable read-only snapshot");
        }
        identities.requireEligibleCustomer(identity);
        return customers.findCustomerIdByUserAccountId(identity.userId()).orElseThrow(AccountAccess::authenticationFailed);
    }

    private static ApexBankException authenticationFailed() {
        return new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED, "Authentication failed.");
    }

    private static ApexBankException notFound() {
        return new ApexBankException("ACCOUNT_NOT_FOUND", HttpStatus.NOT_FOUND, "Account not found.");
    }

    public record LockedAccount(UUID accountId, UUID customerId, UUID branchId, Money balance) {
        @Override
        public String toString() {
            return "LockedAccount[REDACTED]";
        }
    }
}
