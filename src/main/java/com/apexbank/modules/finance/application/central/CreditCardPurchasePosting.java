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
public class CreditCardPurchasePosting {
    private final CentralLedgerPosting posting;

    @Transactional(propagation = Propagation.MANDATORY)
    public Posted post(Instruction purchase, ApplyPurchase apply) {
        return posting.postCreditCardPurchase(purchase, apply);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Posted reject(Instruction purchase, String failureCode) {
        return posting.rejectCreditCardPurchase(purchase, failureCode);
    }

    public record Instruction(UUID customerId, UUID cardId, UUID cycleId, String maskedCard, Money amount, Money fee,
                              BigDecimal feeRate, Money creditApplied, String merchantName, String merchantCategory,
                              boolean international, boolean online, Money rewardValue) {}

    @FunctionalInterface
    public interface ApplyPurchase {
        void apply(Money total, Instant postedAt);
    }

    public record Posted(UUID transactionId, String reference, Instant postedAt, UUID rewardTransactionId) {}
}
