package com.apexbank.modules.finance.domain.transaction;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import java.util.UUID;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
public class LoanOrigination {
    @Id private UUID loanId;
    private UUID applicationId;
    private UUID financialTransactionId;
    private UUID customerId;
    private UUID lendingBranchId;
    private UUID destinationAccountId;

    protected LoanOrigination() {}

    public LoanOrigination(UUID loanId, UUID applicationId, UUID financialTransactionId, UUID customerId,
                           UUID lendingBranchId, UUID destinationAccountId) {
        this.loanId = loanId;
        this.applicationId = applicationId;
        this.financialTransactionId = financialTransactionId;
        this.customerId = customerId;
        this.lendingBranchId = lendingBranchId;
        this.destinationAccountId = destinationAccountId;
    }
}
