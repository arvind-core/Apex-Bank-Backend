package com.apexbank.modules.finance.domain.transaction;

import java.util.Objects;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Table(name = "transaction_party")
public class TransactionParty {
    public enum Type { ACCOUNT, BRANCH, CENTRAL_LEDGER, EXTERNAL_MERCHANT, DEBIT_CARD, CREDIT_CARD, LOAN }

    @Id
    private UUID id;

    @Column(nullable = false)
    private UUID financialTransactionId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private Type partyType;

    @Column(nullable = false, length = 128)
    private String partyReference;

    @Column(nullable = false, length = 160)
    private String displaySnapshot;

    protected TransactionParty() {
    }

    public TransactionParty(FinancialTransaction transaction, Type partyType, String partyReference,
                            String displaySnapshot) {
        this.id = UUID.randomUUID();
        this.financialTransactionId = transaction.id();
        this.partyType = Objects.requireNonNull(partyType);
        this.partyReference = Objects.requireNonNull(partyReference);
        this.displaySnapshot = Objects.requireNonNull(displaySnapshot);
    }
}
