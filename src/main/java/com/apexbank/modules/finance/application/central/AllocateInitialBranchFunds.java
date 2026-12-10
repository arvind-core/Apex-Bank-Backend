package com.apexbank.modules.finance.application.central;

import com.apexbank.shared.money.Money;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AllocateInitialBranchFunds {
    private final CentralLedgerPosting posting;

    AllocateInitialBranchFunds(CentralLedgerPosting posting) {
        this.posting = posting;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Allocation allocate(UUID branchId, String branchName, Money amount, Instant openedAt) {
        return posting.allocate(branchId, branchName, Money.positive(amount.value()), openedAt);
    }

    public record Allocation(UUID eventId, String transactionReference, Money centralBalance) {
    }
}
