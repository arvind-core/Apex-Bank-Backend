package com.apexbank.modules.finance.application.central;

import com.apexbank.shared.money.Money;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class DebitCardPurchasePosting {
    private final CentralLedgerPosting posting;

    @Transactional(propagation = Propagation.MANDATORY)
    public Posted post(Instruction purchase, AccountDebit accountDebit) {
        return posting.postDebitCardPurchase(purchase, accountDebit);
    }

    public record Instruction(UUID accountId, UUID branchId, String accountNumber, Money balance, UUID cardId,
                              String maskedCard, Money amount, Money fee, BigDecimal feeRate, String merchantName,
                              String merchantCategory, boolean international, boolean online) {
        @Override
        public String toString() {
            return "DebitCardPurchaseInstruction[REDACTED]";
        }
    }

    @FunctionalInterface
    public interface AccountDebit {
        void apply(Money total, Instant postedAt);
    }

    public record Posted(UUID transactionId, String reference, Instant postedAt, Money remainingBalance) {}
}
