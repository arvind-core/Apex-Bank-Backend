package com.apexbank.modules.account.application.branchtransfer;

import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.AccountClosureRequest;
import com.apexbank.modules.account.infrastructure.persistence.AccountClosureRequestRepository;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.finance.application.central.DepositRelocationPosting;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class RelocateAccount {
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

    public sealed interface Result permits Relocated, Ineligible {}
    public record Relocated(UUID relocationId, UUID eventId) implements Result {}
    public record Ineligible() implements Result {}
}
