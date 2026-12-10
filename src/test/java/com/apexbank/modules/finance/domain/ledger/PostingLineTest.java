package com.apexbank.modules.finance.domain.ledger;

import java.math.BigDecimal;
import java.util.List;

import com.apexbank.modules.finance.domain.money.Money;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;

class PostingLineTest {
    private final LedgerAccount account = mock(LedgerAccount.class);

    @Test
    void validatesBalancedMultiEntryPostingsExactly() {
        PostingLine.requireBalanced(List.of(line(EntrySide.DEBIT, "0.10"), line(EntrySide.DEBIT, "0.20"),
                line(EntrySide.CREDIT, "0.30")));
    }

    @Test
    void rejectsEmptyOneSidedUnbalancedAndNonpositivePostings() {
        assertThatIllegalArgumentException().isThrownBy(() -> PostingLine.requireBalanced(List.of()));
        assertThatIllegalArgumentException().isThrownBy(() ->
                PostingLine.requireBalanced(List.of(line(EntrySide.DEBIT, "1.00"))));
        assertThatIllegalArgumentException().isThrownBy(() -> PostingLine.requireBalanced(List.of(
                line(EntrySide.DEBIT, "1.01"), line(EntrySide.CREDIT, "1.00"))));
        assertThatIllegalArgumentException().isThrownBy(() -> line(EntrySide.CREDIT, "-1.00"));
    }

    private PostingLine line(EntrySide side, String amount) {
        return new PostingLine(account, side, new Money(new BigDecimal(amount)));
    }
}
