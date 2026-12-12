package com.apexbank.modules.account.application.metadata;

import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.account.infrastructure.persistence.AccountRepository;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.customer.application.profile.CustomerProfileIdentity;
import com.apexbank.modules.organization.application.branch.AccountOpeningBranches;
import com.apexbank.modules.organization.application.branch.AccountOpeningBranches.SelectableBranch;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.Arrays;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ReadAccountMetadata {
    private final CustomerProfileIdentity identities;
    private final CustomerIdentityService customers;
    private final BankConfigurationService configuration;
    private final AccountRepository accounts;
    private final AccountOpeningBranches branches;

    public AccountTypes accountTypes(AuthenticatedIdentity identity) {
        identities.requireEligibleCustomer(identity);
        var customerId = customers.findCustomerIdByUserAccountId(identity.userId())
                .orElseThrow(() -> new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED,
                        "Authentication failed."));
        var occupied = accounts.findOccupiedTypes(customerId, Account.Status.CLOSED);
        var funding = configuration.getAccountOpeningFunding();
        var items = Arrays.stream(AccountType.values()).map(type -> {
            boolean configured = switch (type) {
                case SAVINGS -> funding.savings().isPresent();
                case CURRENT -> funding.current().isPresent();
            };
            return new AccountTypeOption(type, type.displayName(), configured && !occupied.contains(type));
        }).toList();
        return new AccountTypes(items);
    }

    public BranchOptions activeBranches(AuthenticatedIdentity identity) {
        identities.requireEligibleCustomer(identity);
        return new BranchOptions(branches.selectableBranches());
    }

    public record AccountTypes(List<AccountTypeOption> items) {}

    public record AccountTypeOption(AccountType code, String name, boolean available) {}

    public record BranchOptions(List<SelectableBranch> items) {}
}
