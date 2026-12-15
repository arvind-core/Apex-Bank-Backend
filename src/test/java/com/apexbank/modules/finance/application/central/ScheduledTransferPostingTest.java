package com.apexbank.modules.finance.application.central;

import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.application.BankConfigurationService.RailPolicy;
import com.apexbank.modules.configuration.application.BankConfigurationService.TransferPolicies;
import com.apexbank.modules.finance.application.central.TransferFunds.AccountBalances;
import com.apexbank.modules.finance.application.central.TransferFunds.AccountSnapshot;
import com.apexbank.modules.finance.application.central.TransferFunds.Instruction;
import com.apexbank.modules.finance.application.central.TransferFunds.Method;
import com.apexbank.modules.finance.domain.ledger.BranchFinancialPosition;
import com.apexbank.modules.finance.infrastructure.persistence.LedgerAccountRepository;
import com.apexbank.shared.money.Money;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ScheduledTransferPostingTest {
    private static final Instant DUE = Instant.parse("2026-12-14T10:00:00Z");
    private static final Instant DEADLINE = DUE.plusSeconds(600);
    private final BankConfigurationService configuration = mock(BankConfigurationService.class);
    private final JdbcClient jdbc = mock(JdbcClient.class);
    private final AccountBalances balances = mock(AccountBalances.class);

    @Test
    void rejectsFeeIncreaseEvenBelowOtpThreshold() {
        var posting = mock(CentralLedgerPosting.class);
        var finance = new TransferFunds(configuration, posting, jdbc);
        when(configuration.getTransferPolicies()).thenReturn(policies("2.00"));

        var result = finance.executeScheduled(instruction(), balances, money("1.00"), false, DUE, DEADLINE, () -> DUE);

        assertThat(result.rejection()).isEqualTo("AUTHORIZED_FEE_EXCEEDED");
        assertThat(result.eventId()).isNull();
        verifyNoInteractions(posting, jdbc, balances);
    }

    @Test
    void rechecksPostgresTimeAfterFinancialLocksBeforeAnyMutation() {
        var ledgers = mock(LedgerAccountRepository.class);
        var records = mock(EntityManager.class);
        var time = mock(Clock.class);
        var posting = new CentralLedgerPosting(ledgers, records, Clock.fixed(DUE, java.time.ZoneOffset.UTC));
        var finance = new TransferFunds(configuration, posting, jdbc);
        var instruction = instruction();
        var branch = instruction.source().branchId();
        when(configuration.getTransferPolicies()).thenReturn(policies("0.50"));
        when(records.find(BranchFinancialPosition.class, branch, LockModeType.PESSIMISTIC_WRITE))
                .thenReturn(mock(BranchFinancialPosition.class));
        when(ledgers.lockAccounts(any())).thenReturn(List.of());
        when(time.instant()).thenReturn(DEADLINE.plusNanos(1_000));

        var result = finance.executeScheduled(instruction, balances, money("1.00"), false, DUE, DEADLINE, time::instant);

        assertThat(result.rejection()).isEqualTo("SCHEDULE_EXPIRED");
        assertThat(result.eventId()).isNull();
        var order = inOrder(records, ledgers, time);
        order.verify(records).find(BranchFinancialPosition.class, branch, LockModeType.PESSIMISTIC_WRITE);
        order.verify(ledgers).lockAccounts(any());
        order.verify(time).instant();
        verify(records, never()).persist(any());
        verifyNoInteractions(jdbc, balances);
    }

    private static Instruction instruction() {
        UUID branch = UUID.randomUUID();
        var source = new AccountSnapshot(UUID.randomUUID(), UUID.randomUUID(), branch, "010000000001",
                "APEX0000001", "Sender", money("20.00"));
        var receiver = new AccountSnapshot(UUID.randomUUID(), UUID.randomUUID(), branch, "010000000002",
                "APEX0000001", "Receiver", Money.ZERO);
        return new Instruction(source, receiver, Method.UPI, money("5.00"), null, DUE);
    }

    private static TransferPolicies policies(String fee) {
        var rail = new RailPolicy(money("100"), money(fee));
        return new TransferPolicies(money("0.01"), money("100"), money("100"), null, money("50"),
                rail, rail, rail);
    }

    private static Money money(String value) {
        return new Money(new BigDecimal(value));
    }
}
