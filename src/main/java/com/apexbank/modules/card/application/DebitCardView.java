package com.apexbank.modules.card.application;

import com.apexbank.modules.card.domain.DebitCard;
import com.apexbank.modules.finance.application.history.DebitCardPurchaseHistory.MonthlyUsage;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record DebitCardView(UUID cardId, UUID accountId, String maskedCardNumber, String lastFour, String status,
                            Instant expiresAt, boolean activated, boolean onlineEnabled, boolean internationalEnabled,
                            BigDecimal domesticTransactionLimit, BigDecimal domesticMonthlyLimit,
                            BigDecimal internationalTransactionLimit, BigDecimal internationalMonthlyLimit,
                            @JsonInclude(JsonInclude.Include.NON_NULL) MonthlySpending monthlyUsage,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean numberRevealAvailable,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean cvvRevealAvailable) {

    static DebitCardView of(DebitCard card, Instant now) {
        return of(card, now, null);
    }

    static DebitCardView of(DebitCard card, Instant now, MonthlyUsage usage) {
        return of(card, now, usage, null);
    }

    static DebitCardView of(DebitCard card, Instant now, MonthlyUsage usage, CardRevealAvailability.Capabilities capabilities) {
        var status = card.statusAt(now);
        var spending = usage == null ? null : new MonthlySpending(usage.month().toString(),
                Usage.of(usage.domestic(), card.getDomesticMonthlyLimit(), status.current()),
                Usage.of(usage.international(), card.getInternationalMonthlyLimit(), status.current()));
        return new DebitCardView(card.getId(), card.getAccountId(), "************" + card.getLastFour(),
                card.getLastFour(), status.name(), card.getExpiresAt(), card.getActivatedAt() != null,
                card.isOnlineEnabled(), card.isInternationalEnabled(), card.getDomesticTransactionLimit(),
                card.getDomesticMonthlyLimit(), card.getInternationalTransactionLimit(), card.getInternationalMonthlyLimit(), spending,
                capabilities == null ? null : capabilities.numberRevealAvailable(),
                capabilities == null ? null : capabilities.cvvRevealAvailable());
    }

    public record MonthlySpending(String month, Usage domestic, Usage international) {}

    public record Usage(BigDecimal used, @JsonInclude(JsonInclude.Include.NON_NULL) BigDecimal remainingLimit) {
        static Usage of(BigDecimal used, BigDecimal limit, boolean current) {
            return new Usage(used, current ? limit.subtract(used).max(new BigDecimal("0.00")) : null);
        }
    }
}
