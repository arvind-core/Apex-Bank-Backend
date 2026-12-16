package com.apexbank.modules.account.application.opening;

import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.account.infrastructure.persistence.AccountOpeningResults;
import com.apexbank.modules.account.infrastructure.persistence.AccountRepository;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.AccountCustomer;
import com.apexbank.modules.customer.application.profile.CustomerProfileIdentity;
import com.apexbank.modules.finance.application.central.FundAccountOpening;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.organization.application.branch.AccountOpeningBranches;
import com.apexbank.modules.upi.application.DefaultPhoneUpi;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@EnableConfigurationProperties(AccountOpeningProperties.class)
public class OpenCustomerAccount {
    private static final String OPERATION = "ACCOUNT_CREATION";

    private final CustomerProfileIdentity identities;
    private final CustomerIdentityService customers;
    private final AccountRepository accounts;
    private final AccountOpeningBranches branches;
    private final BankConfigurationService configuration;
    private final PrepareAccountOpening prepare;
    private final FundAccountOpening funding;
    private final DefaultPhoneUpi upi;
    private final AccountOpeningResults results;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final AccountOpeningProperties properties;
    private final TransactionTemplate transaction;

    OpenCustomerAccount(CustomerProfileIdentity identities, CustomerIdentityService customers, AccountRepository accounts,
                        AccountOpeningBranches branches, BankConfigurationService configuration,
                        PrepareAccountOpening prepare, FundAccountOpening funding, DefaultPhoneUpi upi,
                        AccountOpeningResults results, IdempotencyService idempotency, AuditRecorder audit,
                        AccountOpeningProperties properties, PlatformTransactionManager transactions) {
        this.identities = identities;
        this.customers = customers;
        this.accounts = accounts;
        this.branches = branches;
        this.configuration = configuration;
        this.prepare = prepare;
        this.funding = funding;
        this.upi = upi;
        this.results = results;
        this.idempotency = idempotency;
        this.audit = audit;
        this.properties = properties;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public CreatedAccount open(AuthenticatedIdentity identity, String key, AccountType type, UUID branchId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException("Account opening owns the transaction boundary");
        }
        var fingerprint = RequestFingerprint.builder(OPERATION).text("accountType", type.name())
                .uuid("branchId", branchId).build();
        var result = execute(identity, key, type, branchId, fingerprint);
        return switch (result) {
            case AccountOpeningResults.Success success -> success.account();
            case AccountOpeningResults.InsufficientFunds ignored ->
                throw new ApexBankException("INSUFFICIENT_CENTRAL_LEDGER_FUNDS", HttpStatus.CONFLICT,
                        "Central Ledger funds are insufficient for this account opening.");
        };
    }

    private AccountOpeningResults.Result execute(AuthenticatedIdentity identity, String key, AccountType type,
                                                 UUID branchId, RequestFingerprint fingerprint) {
        try {
            return transaction.execute(status -> {
                // Branch-scoped review and opening both lock the branch before the customer.
                var selectedBranch = branches.lockSelectableBranch(branchId);
                identities.lockEligibleCustomer(identity);
                UUID actor = identity.userId();
                AccountCustomer customer = customers.lockAccountCustomer(actor)
                        .orElseThrow(() -> new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED,
                                "Authentication failed."));
                var attempt = idempotency.execute(IdempotencyService.Scope.authenticated(actor, OPERATION), key,
                        fingerprint, retention(), () -> openAndFund(actor, customer, type, selectedBranch));
                return results.find(attempt.resultReference(), customer.customerId())
                        .orElseThrow(OpenCustomerAccount::unavailable);
            });
        } catch (TransientDataAccessException exception) {
            throw new ApexBankException("CONCURRENT_ACCOUNT_CREATION", HttpStatus.CONFLICT,
                    "Account opening was interrupted by a concurrent change.");
        } catch (DataAccessResourceFailureException | CannotCreateTransactionException exception) {
            throw unavailable();
        } catch (RuntimeException exception) {
            for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
                if (cause instanceof ConstraintViolationException violation
                        && "uk_account_one_non_closed_per_type".equals(violation.getConstraintName())) {
                    throw typeAlreadyExists();
                }
            }
            throw exception;
        }
    }

    private UUID openAndFund(UUID actor, AccountCustomer customer, AccountType type,
                             Optional<AccountOpeningBranches.SelectableBranch> selectedBranch) {
        UUID customerId = customer.customerId();
        if (accounts.findOccupiedTypes(customerId, Account.Status.CLOSED).contains(type)) {
            throw typeAlreadyExists();
        }
        var branch = selectedBranch.orElseThrow(() -> new ApexBankException("BRANCH_NOT_AVAILABLE", HttpStatus.CONFLICT,
                "The selected branch is unavailable for account opening."));
        UUID branchId = branch.branchId();
        var amount = AccountOpeningPolicy.amount(configuration.getAccountOpeningFunding(), type)
                .orElseThrow(() -> new ApexBankException("ACCOUNT_TYPE_UNAVAILABLE", HttpStatus.CONFLICT,
                        "The selected account type is unavailable."));
        boolean first = !accounts.existsByCustomerId(customerId);
        var mapping = upi.lock(customerId, customer.phoneNumber(), first);
        if (mapping.accountId() != null
                && !accounts.existsByIdAndCustomerIdAndStatusNot(mapping.accountId(), customerId, Account.Status.CLOSED)) {
            throw new ApexBankException("ACCOUNT_CREATION_NOT_ALLOWED", HttpStatus.CONFLICT,
                    "The default phone UPI is unavailable for account opening.");
        }
        var outcome = funding.fund(new FundAccountOpening.Instruction(customerId, branchId, branch.name(), amount),
                prepare.prepare(customerId, branchId, type));
        if (outcome instanceof FundAccountOpening.Funded funded) {
            UUID accountId = funded.account().accountId();
            if (first) {
                upi.activate(mapping.upiId(), accountId);
            }
            results.storePrimarySnapshot(funded.eventId(), first);
            audit.recordActorEvent(actor, "CUSTOMER", branchId, OPERATION, "ACCOUNT", accountId.toString(), null,
                    AuditState.accountOpened(funded.transactionReference(), type.name(), amount, first), null);
        }
        return outcome.eventId();
    }

    private Duration retention() {
        var configured = properties.openingRetention();
        if (configured == null || configured.compareTo(Duration.of(1, ChronoUnit.MICROS)) < 0) {
            throw unavailable();
        }
        return configured;
    }

    private static ApexBankException unavailable() {
        return new ApexBankException("ACCOUNT_CREATION_NOT_ALLOWED", HttpStatus.SERVICE_UNAVAILABLE,
                "Account opening is temporarily unavailable.");
    }

    private static ApexBankException typeAlreadyExists() {
        return new ApexBankException("ACCOUNT_TYPE_ALREADY_EXISTS", HttpStatus.CONFLICT,
                "You already have an account of this type.");
    }
}
