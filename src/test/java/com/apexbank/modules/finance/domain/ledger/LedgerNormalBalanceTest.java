package com.apexbank.modules.finance.domain.ledger;

import java.math.BigDecimal;

import com.apexbank.modules.finance.domain.money.Money;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LedgerNormalBalanceTest {
    @Test
    void debitsIncreaseAssetsAndCreditsIncreaseEquity() {
        Money amount = Money.positive(new BigDecimal("42.25"));
        Money asset = LedgerAccount.Type.ASSET.apply(Money.ZERO, EntrySide.DEBIT, amount);
        Money equity = LedgerAccount.Type.EQUITY.apply(Money.ZERO, EntrySide.CREDIT, amount);

        assertThat(asset).isEqualTo(amount);
        assertThat(equity).isEqualTo(amount);
        assertThat(LedgerAccount.Type.ASSET.apply(asset, EntrySide.CREDIT, amount)).isEqualTo(Money.ZERO);
        assertThat(LedgerAccount.Type.EQUITY.apply(equity, EntrySide.DEBIT, amount)).isEqualTo(Money.ZERO);
    }
}
