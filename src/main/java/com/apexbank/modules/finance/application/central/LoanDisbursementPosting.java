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
@Transactional(propagation = Propagation.MANDATORY)
public class LoanDisbursementPosting {
    private final CentralLedgerPosting journal;

    public boolean canFund(UUID branch, Money principal) {
        return journal.canFundLoan(branch, principal);
    }

    /** The caller holds the application, applicant and destination locks for the lifetime of this transaction. */
    public Outcome post(Instruction instruction, ApplyOrigination apply) {
        return journal.postLoan(instruction, apply);
    }

    public record Instruction(UUID applicationId, UUID loanId, UUID customerId, UUID branchId, String branchName,
                              Destination destination, Money principal, Money fee, Instant requestedAt) {}

    public record Destination(UUID accountId, String number, Money balance) {
        @Override
        public String toString() {
            return "Destination[REDACTED]";
        }
    }

    public sealed interface Outcome permits Funded, InsufficientFunds {}
    public record Funded(UUID eventId, String reference, Instant time, Money net) implements Outcome {}
    public record InsufficientFunds() implements Outcome {}

    @FunctionalInterface
    public interface ApplyOrigination {
        void apply(Funded result);
    }
}
