package com.apexbank.modules.finance.application.dashboard;

import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.finance.domain.ledger.BranchFinancialMovement.Direction;
import com.apexbank.modules.finance.domain.ledger.BranchFinancialMovement.PositionType;
import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Type;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.EnumMap;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ReadFinancialDashboard {
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final String INR = "INR";
    private static final String BRANCH_POSITIONS = """
            FROM branch b
            LEFT JOIN branch_financial_position p ON p.branch_id = b.id
            LEFT JOIN ledger_account l ON l.id = p.funding_account_id AND l.branch_id = b.id
                AND l.account_code = 'BRANCH_FUNDS:' || b.id::text AND l.account_type = 'ASSET'
            """;
    private static final String WINDOW_FILTER = """
            WHERE f.status = 'SUCCESS' AND f.transaction_at >= :start AND f.transaction_at < :end
            """;
    // Report a repayment at the branch that received the funds. The payer branch is still visible
    // in the movement breakdown, even when it differs from the recorded servicing branch.
    private static final String ATTRIBUTION = """
            AND CASE f.transaction_type
                WHEN 'LOAN_DISBURSEMENT' THEN o.lending_branch_id = :branch
                WHEN 'LOAN_PAYMENT' THEN r.servicing_branch_id = :branch
                WHEN 'CENTRAL_FUND_INJECTION' THEN false
                ELSE EXISTS (
                    SELECT 1 FROM branch_financial_movement m
                    WHERE m.financial_transaction_id = f.id AND m.branch_id = :branch
                      AND CASE f.transaction_type
                        WHEN 'CREDIT_CARD_PAYMENT' THEN m.position_type = 'CUSTOMER_DEPOSIT_POSITION' AND m.direction = 'DECREASE'
                        WHEN 'CREDIT_CARD_CREDIT_SETTLEMENT' THEN m.position_type = 'CUSTOMER_DEPOSIT_POSITION' AND m.direction = 'INCREASE'
                        WHEN 'BRANCH_FUNDS_RETURN' THEN m.position_type = 'BRANCH_FUNDS' AND m.direction = 'DECREASE'
                        ELSE m.position_type = 'BRANCH_FUNDS' AND m.direction = 'INCREASE'
                      END
                )
            END
            """;

    private final CurrentIdentityService identities;
    private final JdbcClient jdbc;
    private final Clock clock;

    public BankSummary bank(AuthenticatedIdentity actor, Dates dates) {
        identities.requireEligibleAdmin(actor);
        Instant asOf = clock.instant();
        Window window = dates.resolve(asOf);
        BigDecimal central = jdbc.sql("""
                SELECT balance FROM ledger_account
                WHERE account_code = :code AND account_type = 'ASSET' AND status = 'ACTIVE' AND branch_id IS NULL
                """).param("code", LedgerAccount.CENTRAL_FUNDING).query(BigDecimal.class).optional()
                .orElseThrow(ReadFinancialDashboard::unavailable);
        var branches = jdbc.sql("""
                SELECT count(*) AS total, count(*) FILTER (WHERE b.status = 'ACTIVE') AS active,
                       count(*) FILTER (WHERE b.status = 'INACTIVE') AS inactive,
                       count(*) FILTER (WHERE b.status = 'CLOSED') AS closed,
                       count(*) FILTER (WHERE l.balance IS NULL OR p.customer_deposit_position IS NULL) AS missing,
                       coalesce(sum(l.balance), 0.00) AS funds,
                       coalesce(sum(p.customer_deposit_position), 0.00) AS deposits
                """ + BRANCH_POSITIONS).query((row, index) -> {
                    if (row.getLong("missing") != 0) {
                        throw unavailable();
                    }
                    return new BranchTotals(new BranchCounts(row.getLong("total"), row.getLong("active"),
                            row.getLong("inactive"), row.getLong("closed")),
                            new Positions(row.getBigDecimal("funds"), row.getBigDecimal("deposits")));
                }).single();
        var flows = flows(window, null);
        return new BankSummary(asOf, INR, window, central, branches.counts(), branches.positions(), activity(flows),
                new BankOnly(flows.getOrDefault(Type.CENTRAL_FUND_INJECTION, Flow.EMPTY).posted()),
                movements(window, null));
    }

    public BranchSummary branch(AuthenticatedIdentity actor, UUID branchId, Dates dates) {
        identities.requireEligibleAdmin(actor);
        Instant asOf = clock.instant();
        Window window = dates.resolve(asOf);
        var current = jdbc.sql("""
                SELECT b.branch_code, b.ifsc, b.status, l.balance AS funds, p.customer_deposit_position AS deposits
                """ + BRANCH_POSITIONS + "WHERE b.id = :branch").param("branch", branchId).query((row, index) -> {
                    var funds = row.getBigDecimal("funds");
                    var deposits = row.getBigDecimal("deposits");
                    if (funds == null || deposits == null) {
                        throw unavailable();
                    }
                    return new BranchCurrent(row.getString("branch_code"), row.getString("ifsc"),
                            row.getString("status"), new Positions(funds, deposits));
                }).optional().orElseThrow(() -> new ApexBankException("BRANCH_NOT_FOUND", HttpStatus.NOT_FOUND,
                        "Branch not found."));
        return new BranchSummary(branchId, current.branchCode(), current.ifsc(), current.status(), asOf, INR, window,
                current.positions(), activity(flows(window, branchId)), movements(window, branchId));
    }

    private EnumMap<Type, Flow> flows(Window window, UUID branch) {
        // Both loan joins are unique by financial_transaction_id. Installment and billing allocations
        // never enter the aggregation, so each finalized event contributes its amount once.
        String sql = """
                SELECT f.transaction_type, count(*) AS count, sum(f.amount) AS amount,
                       coalesce(sum(f.amount - f.fee_amount) FILTER (WHERE f.transaction_type = 'LOAN_DISBURSEMENT'), 0.00) AS net,
                       coalesce(sum(f.fee_amount), 0.00) AS fees,
                       coalesce(sum(r.principal), 0.00) AS principal,
                       coalesce(sum(r.interest), 0.00) AS interest,
                       count(*) FILTER (WHERE f.payment_method = 'LOAN_EARLY_CLOSURE') AS settlement_count,
                       coalesce(sum(f.amount) FILTER (WHERE f.payment_method = 'LOAN_EARLY_CLOSURE'), 0.00) AS settlement
                FROM financial_transaction f
                LEFT JOIN loan_origination o ON o.financial_transaction_id = f.id
                LEFT JOIN loan_payment r ON r.financial_transaction_id = f.id
                """ + WINDOW_FILTER + """
                AND f.transaction_type IN ('LOAN_DISBURSEMENT', 'LOAN_PAYMENT', 'CREDIT_CARD_PAYMENT',
                    'CREDIT_CARD_CREDIT_SETTLEMENT', 'BRANCH_INITIAL_FUNDING', 'BRANCH_FUNDING_APPROVAL',
                    'BRANCH_FUNDS_RETURN', 'CENTRAL_FUND_INJECTION')
                """ + (branch == null ? "" : ATTRIBUTION) + " GROUP BY f.transaction_type";
        return bind(sql, window, branch).query(rows -> {
            var totals = new EnumMap<Type, Flow>(Type.class);
            while (rows.next()) {
                totals.put(Type.valueOf(rows.getString("transaction_type")),
                        new Flow(new Posted(rows.getLong("count"), rows.getBigDecimal("amount")),
                                rows.getBigDecimal("net"), rows.getBigDecimal("fees"), rows.getBigDecimal("principal"),
                                rows.getBigDecimal("interest"), new Posted(rows.getLong("settlement_count"),
                                rows.getBigDecimal("settlement"))));
            }
            return totals;
        });
    }

    private List<Movement> movements(Window window, UUID branch) {
        String sql = """
                SELECT f.transaction_type, m.position_type, m.direction, count(*) AS count, sum(m.amount) AS amount
                FROM financial_transaction f
                JOIN branch_financial_movement m ON m.financial_transaction_id = f.id
                """ + WINDOW_FILTER + (branch == null ? "" : " AND m.branch_id = :branch") + """
                 GROUP BY f.transaction_type, m.position_type, m.direction
                 ORDER BY m.position_type, m.direction, f.transaction_type
                """;
        return bind(sql, window, branch).query((row, index) -> new Movement(Type.valueOf(row.getString("transaction_type")),
                PositionType.valueOf(row.getString("position_type")), Direction.valueOf(row.getString("direction")),
                row.getLong("count"), row.getBigDecimal("amount"))).list();
    }

    private JdbcClient.StatementSpec bind(String sql, Window window, UUID branch) {
        var query = jdbc.sql(sql).param("start", window.start()).param("end", window.end());
        return branch == null ? query : query.param("branch", branch);
    }

    private static Activity activity(EnumMap<Type, Flow> flows) {
        var disbursement = flows.getOrDefault(Type.LOAN_DISBURSEMENT, Flow.EMPTY);
        var repayment = flows.getOrDefault(Type.LOAN_PAYMENT, Flow.EMPTY);
        return new Activity(new LoanDisbursements(disbursement.posted().count(), disbursement.posted().amount(),
                disbursement.net(), disbursement.fees()),
                new LoanRepayments(repayment.posted().count(), repayment.posted().amount(), repayment.principal(),
                        repayment.interest(), repayment.fees(), repayment.settlement()),
                flows.getOrDefault(Type.CREDIT_CARD_PAYMENT, Flow.EMPTY).posted(),
                flows.getOrDefault(Type.CREDIT_CARD_CREDIT_SETTLEMENT, Flow.EMPTY).posted(),
                flows.getOrDefault(Type.BRANCH_INITIAL_FUNDING, Flow.EMPTY).posted(),
                flows.getOrDefault(Type.BRANCH_FUNDING_APPROVAL, Flow.EMPTY).posted(),
                flows.getOrDefault(Type.BRANCH_FUNDS_RETURN, Flow.EMPTY).posted());
    }

    private static ApexBankException unavailable() {
        return new ApexBankException("FINANCIAL_OPERATION_FAILED", HttpStatus.SERVICE_UNAVAILABLE,
                "The financial position is unavailable.");
    }

    public record Dates(LocalDate from, LocalDate until) {
        public Dates {
            if ((from == null) != (until == null) || from != null && (from.isAfter(until)
                    || from.getYear() < 1 || until.getYear() > 9999 || ChronoUnit.DAYS.between(from, until) >= 366)) {
                throw invalid();
            }
        }

        Window resolve(Instant asOf) {
            LocalDate today = LocalDate.ofInstant(asOf, INDIA);
            return from == null ? new Window(today.minusDays(29), today) : new Window(from, until);
        }

        public static ApexBankException invalid() {
            return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid financial dashboard dates.");
        }
    }

    private record Flow(Posted posted, BigDecimal net, BigDecimal fees, BigDecimal principal, BigDecimal interest,
                        Posted settlement) {
        static final Flow EMPTY = new Flow(Posted.EMPTY, Money.ZERO.value(), Money.ZERO.value(),
                Money.ZERO.value(), Money.ZERO.value(), Posted.EMPTY);
    }

    private record BranchTotals(BranchCounts counts, Positions positions) {}
    private record BranchCurrent(String branchCode, String ifsc, String status, Positions positions) {}

    public record Window(LocalDate from, LocalDate until) {
        OffsetDateTime start() {
            return from.atStartOfDay(INDIA).toOffsetDateTime();
        }

        OffsetDateTime end() {
            return until.plusDays(1).atStartOfDay(INDIA).toOffsetDateTime();
        }
    }
    public record Positions(BigDecimal branchFunds, BigDecimal customerDepositPosition) {}
    public record BranchCounts(long total, long active, long inactive, long closed) {}
    public record Posted(long count, BigDecimal amount) {
        static final Posted EMPTY = new Posted(0, Money.ZERO.value());
    }
    public record LoanDisbursements(long count, BigDecimal amount, BigDecimal creditedNetProceeds, BigDecimal processingFees) {}
    public record LoanRepayments(long count, BigDecimal amount, BigDecimal principal, BigDecimal interest,
                                 BigDecimal charges, Posted earlyClosures) {}
    public record Activity(LoanDisbursements loanDisbursements, LoanRepayments loanRepayments, Posted creditCardPayments,
                           Posted creditCardCreditSettlements, Posted initialBranchAllocations, Posted approvedAdditionalFunding,
                           Posted returnedFunds) {}
    public record BankOnly(Posted centralFundInjections) {}
    public record Movement(Type transactionType, PositionType positionType, Direction direction, long count, BigDecimal amount) {}
    public record BankSummary(Instant asOf, String currency, Window window, BigDecimal centralLedgerBalance,
                              BranchCounts branchCounts, Positions branchTotals, Activity activity, BankOnly bankOnly,
                              List<Movement> movements) {}
    public record BranchSummary(UUID branchId, String branchCode, String ifsc, String status, Instant asOf, String currency,
                                Window window, Positions positions, Activity activity, List<Movement> movements) {}
}
