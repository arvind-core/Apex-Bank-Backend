package com.apexbank.modules.finance.domain.ledger;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

import com.apexbank.modules.finance.domain.money.Money;

public record PostingLine(LedgerAccount account, EntrySide side, Money amount) {
    public PostingLine {
        Objects.requireNonNull(account);
        Objects.requireNonNull(side);
        amount = Money.positive(amount.value());
    }

    public static void requireBalanced(List<PostingLine> lines) {
        BigDecimal debits = BigDecimal.ZERO;
        BigDecimal credits = BigDecimal.ZERO;
        for (PostingLine line : lines) {
            if (line.side() == EntrySide.DEBIT) {
                debits = debits.add(line.amount().value());
            } else {
                credits = credits.add(line.amount().value());
            }
        }
        if (debits.signum() == 0 || debits.compareTo(credits) != 0) {
            throw new IllegalArgumentException("A posting must have equal positive debit and credit totals");
        }
    }
}
