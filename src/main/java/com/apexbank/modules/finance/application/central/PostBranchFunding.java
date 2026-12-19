package com.apexbank.modules.finance.application.central;

import com.apexbank.shared.money.Money;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PostBranchFunding {
    private final CentralLedgerPosting posting;

    /** The caller owns the branch and pending request locks until commit. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Result post(UUID branchId, String branchName, Money amount, Instant requestedAt) {
        return posting.fundBranch(branchId, branchName, Money.positive(amount.value()), requestedAt);
    }

    public record Result(UUID eventId, String reference, Instant postedAt, boolean funded) {}
}
