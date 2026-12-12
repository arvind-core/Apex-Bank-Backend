package com.apexbank.modules.finance.domain.transaction;

import java.util.Objects;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.DynamicInsert;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@DynamicInsert
@Table(name = "transaction_party")
public class TransactionParty {
    public enum Type { ACCOUNT, BRANCH, CENTRAL_LEDGER, EXTERNAL_MERCHANT, DEBIT_CARD, CREDIT_CARD, LOAN }

    public enum TransferRole { SOURCE, DESTINATION }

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

    private UUID accountId;

    private UUID customerId;

    @Enumerated(EnumType.STRING)
    @Column(length = 16)
    private TransferRole transferRole;

    @Column(length = 11)
    private String accountIfscSnapshot;

    @Column(length = 160)
    private String accountHolderSnapshot;

    public static TransactionParty transferAccount(FinancialTransaction transaction, UUID accountId, UUID customerId,
                                                   String accountNumber, String ifsc, String holder, TransferRole role) {
        var participant = new TransactionParty(transaction, Type.ACCOUNT, accountId.toString(), accountNumber);
        participant.accountId = accountId;
        participant.customerId = Objects.requireNonNull(customerId);
        participant.transferRole = Objects.requireNonNull(role);
        participant.accountIfscSnapshot = Objects.requireNonNull(ifsc);
        participant.accountHolderSnapshot = Objects.requireNonNull(holder);
        return participant;
    }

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
