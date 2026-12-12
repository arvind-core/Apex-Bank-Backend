package com.apexbank.modules.finance.domain.transaction;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Table(name = "account_opening_funding")
public class AccountOpeningFunding {
    @Id
    private UUID financialTransactionId;

    @Column(unique = true)
    private UUID accountId;

    @Column(nullable = false)
    private UUID customerId;

    @Column(nullable = false)
    private UUID branchId;

    protected AccountOpeningFunding() {}

    public AccountOpeningFunding(UUID eventId, UUID accountId, UUID customerId, UUID branchId) {
        this.financialTransactionId = Objects.requireNonNull(eventId);
        this.accountId = accountId;
        this.customerId = Objects.requireNonNull(customerId);
        this.branchId = Objects.requireNonNull(branchId);
    }
}
