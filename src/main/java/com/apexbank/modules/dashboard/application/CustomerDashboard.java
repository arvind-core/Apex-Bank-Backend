package com.apexbank.modules.dashboard.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.dashboard.infrastructure.CustomerDashboardReadStore;
import com.apexbank.modules.finance.application.history.TransactionHistory;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CustomerDashboard {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Kolkata");
    private static final BigDecimal ZERO = new BigDecimal("0.00");

    private final AccountAccess access;
    private final CustomerDashboardReadStore reads;
    private final TransactionHistory history;
    private final PendingRequests pending;
    private final Clock clock;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Snapshot get(AuthenticatedIdentity actor) {
        Instant asOf = clock.instant().truncatedTo(ChronoUnit.MICROS);
        UUID owner = access.requireReadableCustomer(actor);
        LocalDate today = LocalDate.ofInstant(asOf, BUSINESS_ZONE);

        var accounts = reads.accounts(owner, asOf);
        var activeBalances = accounts.stream().map(AccountSummary::balance).filter(balance -> balance != null).toList();
        var cards = reads.cards(owner, asOf, today);
        var loans = reads.loans(owner, today);
        var totals = new DueTotals(
                totals(cards.stream().map(CardSummary::due).toList()),
                totals(loans.stream().map(LoanSummary::due).toList()));
        return new Snapshot(asOf, activeBalances.stream().reduce(ZERO, BigDecimal::add), activeBalances.size(),
                account(accounts, AccountType.SAVINGS), account(accounts, AccountType.CURRENT), history.recent(owner),
                pending.latest(actor, asOf), reads.upi(owner, asOf), cards, loans, reads.nearestDues(owner, today), totals);
    }

    private static AccountSummary account(List<AccountSummary> accounts, AccountType type) {
        return accounts.stream().filter(account -> account.accountType() == type).findFirst().orElse(null);
    }

    private static AmountsDue totals(List<AmountsDue> dues) {
        return new AmountsDue(dues.stream().map(AmountsDue::overdueAmount).reduce(ZERO, BigDecimal::add),
                dues.stream().map(AmountsDue::nonOverdueAmount).reduce(ZERO, BigDecimal::add));
    }

    public record Snapshot(Instant asOf, BigDecimal combinedActiveBalance, int activeAccountCount,
                           AccountSummary savings, AccountSummary current, List<TransactionHistory.Activity> recentActivity,
                           PendingRequests.Preview pendingRequests, UpiSummary upi, List<CardSummary> creditCards,
                           List<LoanSummary> activeLoans, List<Due> nearestDues, DueTotals dueTotals) {}

    public record AccountSummary(UUID accountId, AccountType accountType, String status, String maskedAccountNumber,
                                 boolean primary, BigDecimal balance, String detailPath) {}

    public record UpiSummary(UUID defaultAccountId, boolean defaultAvailable, long availableCustomCount, String detailPath) {}

    public enum Product { CREDIT_CARD, LOAN }

    public record Due(Product product, UUID productId, UUID obligationId, LocalDate dueDate, BigDecimal amount,
                      boolean overdue, String detailPath) {}

    public record AmountsDue(BigDecimal overdueAmount, BigDecimal nonOverdueAmount) {}
    public record DueTotals(AmountsDue creditCards, AmountsDue loans) {}

    public record CardSummary(UUID cardId, String status, String maskedCardNumber, BigDecimal outstandingAmount,
                              BigDecimal creditBalance, AmountsDue due, Due nextUnpaidBill, String detailPath) {}

    public record LoanSummary(UUID loanId, BigDecimal outstandingPrincipal, AmountsDue due, Due nextInstallment,
                              String detailPath) {}
}
