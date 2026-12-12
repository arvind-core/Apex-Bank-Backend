package com.apexbank.modules.finance.application.central;

import com.apexbank.shared.money.Money;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FundAccountOpening {
    private final CentralLedgerPosting posting;

    FundAccountOpening(CentralLedgerPosting posting) {
        this.posting = posting;
    }

    /** The caller owns the transaction and holds the customer and eligible branch locks. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Outcome fund(Instruction instruction, NewAccount newAccount) {
        return posting.fundOpening(Objects.requireNonNull(instruction), Objects.requireNonNull(newAccount));
    }

    public record Instruction(UUID customerId, UUID branchId, String branchName, Money amount) {
        public Instruction {
            Objects.requireNonNull(customerId);
            Objects.requireNonNull(branchId);
            Objects.requireNonNull(branchName);
            if (branchName.isBlank() || branchName.length() > 150) {
                throw new IllegalArgumentException("A valid branch name is required");
            }
            amount = Money.positive(amount.value());
        }
    }

    /** Account's transaction-bound capability, invoked once after the funding check. */
    @FunctionalInterface
    public interface NewAccount {
        OpenedAccount openWithCredit(Money amount, Instant time);
    }

    public record OpenedAccount(UUID accountId, String accountNumber) {
        public OpenedAccount {
            Objects.requireNonNull(accountId);
            Objects.requireNonNull(accountNumber);
        }
    }

    public sealed interface Outcome permits Funded, InsufficientFunds {
        UUID eventId();
        String transactionReference();
    }

    public record Funded(UUID eventId, String transactionReference, OpenedAccount account) implements Outcome {}

    public record InsufficientFunds(UUID eventId, String transactionReference) implements Outcome {}
}
