package com.apexbank.modules.account.application.branchtransfer;

import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.AccountClosureRequest;
import com.apexbank.modules.account.infrastructure.persistence.AccountClosureRequestRepository;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.finance.application.central.DepositRelocationPosting;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.modules.organization.application.decommission.BranchAccountsSettlement;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.time.Clock;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class RelocateAccount implements BranchAccountsSettlement {
    private static final int MAX_ACCOUNTS = 200;
    private final AccountAccess accounts;
    private final ManagerBranchAccess branches;
    private final AccountClosureRequestRepository closures;
    private final DepositRelocationPosting posting;
    private final EntityManager records;
    private final AuditRecorder audit;
    private final Clock clock;

    /**
     * The caller owns the transaction. A caller relocating several accounts must acquire the complete
     * set of branch and account locks in order before applying the first posting.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Result relocate(UUID requestId, UUID customer, UUID accountId, UUID source, UUID destination) {
        var managed = branches.lockActiveBranches(source, destination);
        if (managed.size() != 2) {
            return new Ineligible();
        }
        var account = accounts.lockOwnedAccountIfPresent(customer, accountId).orElse(null);
        if (account == null || account.getStatus() != Account.Status.ACTIVE || !source.equals(account.getBranchId())
                || closures.existsByAccountIdAndStatusAndValidTillAfter(accountId, AccountClosureRequest.Status.PENDING,
                        clock.instant())) {
            return new Ineligible();
        }
        var sourceBranch = managed.stream().filter(branch -> branch.branchId().equals(source)).findFirst().orElseThrow();
        var destinationBranch = managed.stream().filter(branch -> branch.branchId().equals(destination)).findFirst().orElseThrow();
        var instruction = new DepositRelocationPosting.Instruction(requestId, accountId, customer, account.getAccountNumber(),
                new DepositRelocationPosting.Branch(source, sourceBranch.name()),
                new DepositRelocationPosting.Branch(destination, destinationBranch.name()), account.balance());
        return switch (posting.post(instruction)) {
            case DepositRelocationPosting.PositionConflict ignored -> new Ineligible();
            case DepositRelocationPosting.Posted posted -> {
                account.relocateTo(destination);
                records.flush();
                audit.recordSystemEvent("ACCOUNT_BRANCH_RELOCATED", "ACCOUNT_BRANCH_RELOCATION", posted.relocationId().toString());
                yield new Relocated(posted.relocationId(), posted.eventId());
            }
        };
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public LockedAccounts lockForConsolidation(UUID source) {
        var accounts = lockLiveAccounts(source);
        return (operation, sourceName, destination, destinationName) -> {
            var posted = consolidate(operation, accounts, sourceName, destination, destinationName);
            return new Posted(posted.fundsEventId(), posted.depositsEventId());
        };
    }

    /** Both branches are already locked for change by the caller. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Cohort lockLiveAccounts(UUID source) {
        var live = records.createQuery("""
                SELECT a FROM Account a WHERE a.branchId = :source AND a.status <> :closed ORDER BY a.id
                """, Account.class).setParameter("source", source).setParameter("closed", Account.Status.CLOSED)
                .setMaxResults(MAX_ACCOUNTS + 1).setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
        if (live.size() > MAX_ACCOUNTS) {
            throw new ApexBankException("BRANCH_DECOMMISSION_CAPACITY", HttpStatus.CONFLICT,
                    "The branch exceeds the account limit for automated decommissioning.");
        }
        return new Cohort(source, List.copyOf(live));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public DepositRelocationPosting.Consolidated consolidate(UUID operation, Cohort cohort, String sourceName,
                                                            UUID destination, String destinationName) {
        Money deposits;
        try {
            deposits = cohort.accounts.stream().map(Account::balance).reduce(Money.ZERO, Money::add);
        } catch (IllegalArgumentException overflow) {
            throw new ApexBankException("BRANCH_POSITIONS_UNAVAILABLE", HttpStatus.CONFLICT,
                    "The branch account balances cannot be reconciled.");
        }
        var settlement = posting.consolidate(operation, new DepositRelocationPosting.Branch(cohort.source, sourceName),
                new DepositRelocationPosting.Branch(destination, destinationName), deposits,
                cohort.accounts.stream().map(Account::getId).toList());
        cohort.accounts.forEach(account -> account.relocateTo(destination));
        records.flush();
        audit.recordSystemEvent("BRANCH_ACCOUNTS_RELOCATED", "BRANCH_DECOMMISSION", operation.toString());
        return settlement;
    }

    public static final class Cohort {
        private final UUID source;
        private final List<Account> accounts;

        private Cohort(UUID source, List<Account> accounts) {
            this.source = source;
            this.accounts = accounts;
        }
    }

    public sealed interface Result permits Relocated, Ineligible {}
    public record Relocated(UUID relocationId, UUID eventId) implements Result {}
    public record Ineligible() implements Result {}
}
