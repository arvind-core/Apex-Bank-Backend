package com.apexbank.modules.loan.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.loan.domain.Loan;
import com.apexbank.modules.loan.domain.LoanClosurePricing;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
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
public class LoanPortfolio {
    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final String LOAN = """
            SELECT l.*, a.account_number, n.id AS next_emi_id, n.due_date AS next_due_date, n.amount AS next_emi_amount
            FROM loan l JOIN account a ON a.id = l.emi_payment_account_id
            LEFT JOIN LATERAL (
                SELECT id, due_date, amount FROM loan_emi
                WHERE loan_id = l.id AND status IN ('PENDING', 'OVERDUE') ORDER BY installment_number LIMIT 1
            ) n ON true
            WHERE l.customer_id = :owner
            """;
    private static final String EMI_STATUS = "CASE WHEN e.status = 'PENDING' AND e.due_date < :today THEN 'OVERDUE' ELSE e.status END";
    private static final String EMI = """
            SELECT e.*, %s AS current_status, cast(:today AS date) AS business_date, l.overdue_fee, l.automatic_debit_time, l.first_retry_days,
                l.final_retry_days, l.late_charge_days, a.charges AS collected_charges
            FROM loan_emi e JOIN loan l ON l.id = e.loan_id
            LEFT JOIN loan_payment_allocation a ON a.installment_id = e.id
            WHERE e.loan_id = :loan AND l.customer_id = :owner
            """.formatted(EMI_STATUS);

    private final AccountAccess accounts;
    private final JdbcClient jdbc;
    private final Clock clock;

    public Page<LoanView> list(AuthenticatedIdentity actor, LoanFilters filters) {
        UUID owner = accounts.requireReadableCustomer(actor);
        var result = jdbc.sql(LOAN + """
                AND (cast(:status AS varchar) IS NULL OR l.status = :status)
                AND (cast(:product AS uuid) IS NULL OR l.loan_product_id = :product)
                AND l.origination_date BETWEEN :from AND :to
                ORDER BY l.origination_date DESC, l.id DESC LIMIT :limit OFFSET :offset
                """).param("owner", owner).param("status", filters.status()).param("product", filters.productId())
                .param("from", filters.from()).param("to", filters.to())
                .param("limit", filters.page().size() + 1).param("offset", filters.page().offset())
                .query(LoanPortfolio::loan).list();
        return page(result, filters.page());
    }

    public Details get(AuthenticatedIdentity actor, UUID id) {
        UUID owner = accounts.requireReadableCustomer(actor);
        var loan = getOwned(id, owner);
        LocalDate today = today();
        var schedule = schedule(owner, id, today);
        var paid = jdbc.sql("""
                SELECT coalesce(sum(f.amount), 0.00) FROM loan_payment p JOIN financial_transaction f ON f.id = p.financial_transaction_id
                WHERE p.loan_id = :loan AND f.status = 'SUCCESS'
                """).param("loan", id).query(BigDecimal.class).single();
        return new Details(loan, summary(loan, schedule, today, paid));
    }

    public ClosureQuote quote(AuthenticatedIdentity actor, UUID id) {
        UUID owner = accounts.requireReadableCustomer(actor);
        var loan = getOwned(id, owner);
        if (!"ACTIVE".equals(loan.status())) {
            throw new ApexBankException("LOAN_ALREADY_CLOSED", HttpStatus.CONFLICT, "The loan is closed.");
        }
        var today = today();
        long version = jdbc.sql("SELECT servicing_version FROM loan WHERE id = :id AND customer_id = :owner")
                .param("id", id).param("owner", owner).query(Long.class).single();
        var price = price(loan, schedule(owner, id, today), today);
        return ClosureQuote.from(id, today, version, price);
    }

    private List<Emi> schedule(UUID owner, UUID id, LocalDate today) {
        return emiQuery(" ORDER BY e.installment_number LIMIT 360", owner, id, today).query(LoanPortfolio::emi).list();
    }

    public Page<Emi> emis(AuthenticatedIdentity actor, UUID id, EmiFilters filters) {
        UUID owner = accounts.requireReadableCustomer(actor);
        getOwned(id, owner);
        var result = emiQuery("""
                AND (cast(:status AS varchar) IS NULL OR :status = %s)
                AND e.due_date BETWEEN :from AND :to
                ORDER BY e.installment_number LIMIT :limit OFFSET :offset
                """.formatted(EMI_STATUS), owner, id, today()).param("status", filters.status())
                .param("from", filters.from()).param("to", filters.to())
                .param("limit", filters.page().size() + 1).param("offset", filters.page().offset())
                .query(LoanPortfolio::emi).list();
        return page(result, filters.page());
    }

    public Emi emi(AuthenticatedIdentity actor, UUID id, UUID installment) {
        UUID owner = accounts.requireReadableCustomer(actor);
        getOwned(id, owner);
        return emiQuery(" AND e.id = :id", owner, id, today()).param("id", installment)
                .query(LoanPortfolio::emi).optional().orElseThrow(() ->
                        new ApexBankException("EMI_NOT_FOUND", HttpStatus.NOT_FOUND, "The EMI was not found."));
    }

    public Page<Payment> payments(AuthenticatedIdentity actor, UUID id, LocalDate from, LocalDate to, Paging paging) {
        UUID owner = accounts.requireReadableCustomer(actor);
        getOwned(id, owner);
        if (from.isAfter(to)) {
            throw invalid();
        }
        var rows = jdbc.sql("""
                SELECT f.transaction_reference, f.status, f.transaction_at, f.amount, f.payment_method, f.failure_reason,
                    p.source_account_id, p.principal, p.interest, p.charges, p.closure_fee,
                    ARRAY(SELECT e.id FROM loan_payment_allocation a JOIN loan_emi e ON e.id = a.installment_id
                        WHERE a.financial_transaction_id = f.id ORDER BY e.installment_number) AS installments
                FROM loan_payment p JOIN financial_transaction f ON f.id = p.financial_transaction_id
                WHERE p.loan_id = :loan AND p.customer_id = :owner AND f.transaction_at >= :from AND f.transaction_at < :until
                ORDER BY f.transaction_at DESC, f.id DESC LIMIT :limit OFFSET :offset
                """).param("loan", id).param("owner", owner).param("from", from.atStartOfDay(Loan.BUSINESS_ZONE).toOffsetDateTime())
                .param("until", to.plusDays(1).atStartOfDay(Loan.BUSINESS_ZONE).toOffsetDateTime())
                .param("limit", paging.size() + 1).param("offset", paging.offset())
                .query((row, index) -> new Payment(row.getString("transaction_reference"), row.getString("status"),
                        row.getObject("transaction_at", OffsetDateTime.class).toInstant(), row.getString("payment_method"),
                        row.getString("failure_reason"), row.getObject("source_account_id", UUID.class), row.getBigDecimal("amount"),
                        row.getBigDecimal("principal"), row.getBigDecimal("interest"), row.getBigDecimal("charges"), row.getBigDecimal("closure_fee"),
                        List.of((UUID[]) row.getArray("installments").getArray()))).list();
        return page(rows, paging);
    }

    private LoanView getOwned(UUID loanId, UUID owner) {
        return jdbc.sql(LOAN + " AND l.id = :id").param("id", loanId).param("owner", owner)
                .query(LoanPortfolio::loan).optional().orElseThrow(() ->
                        new ApexBankException("LOAN_NOT_FOUND", HttpStatus.NOT_FOUND, "The loan was not found."));
    }

    private JdbcClient.StatementSpec emiQuery(String clause, UUID owner, UUID loan, LocalDate today) {
        return jdbc.sql(EMI + clause).param("owner", owner).param("loan", loan).param("today", today);
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(Loan.BUSINESS_ZONE));
    }

    private static LoanView loan(ResultSet row, int index) throws SQLException {
        UUID next = row.getObject("next_emi_id", UUID.class);
        return new LoanView(row.getObject("id", UUID.class), row.getObject("application_id", UUID.class),
                row.getObject("loan_product_id", UUID.class), row.getLong("product_version"),
                row.getObject("origination_branch_id", UUID.class), row.getObject("servicing_branch_id", UUID.class),
                row.getObject("disbursement_account_id", UUID.class), row.getObject("emi_payment_account_id", UUID.class),
                row.getString("account_number").substring(8), row.getString("status"), row.getObject("origination_date", LocalDate.class),
                row.getObject("originated_at", OffsetDateTime.class).toInstant(), row.getBigDecimal("principal"),
                row.getBigDecimal("outstanding_principal"), row.getBigDecimal("processing_fee"), row.getBigDecimal("net_proceeds"),
                row.getBigDecimal("annual_interest_rate"), row.getBigDecimal("processing_fee_rate"), row.getBigDecimal("early_closure_fee_rate"),
                row.getBigDecimal("overdue_fee"), row.getInt("tenure_months"), row.getBigDecimal("regular_emi"),
                row.getBigDecimal("final_emi"), row.getBigDecimal("total_interest"),
                next == null ? null : new NextEmi(next, row.getObject("next_due_date", LocalDate.class), row.getBigDecimal("next_emi_amount")));
    }

    private static Emi emi(ResultSet row, int index) throws SQLException {
        LocalDate due = row.getObject("due_date", LocalDate.class);
        LocalTime time = row.getObject("automatic_debit_time", LocalTime.class);
        var paidAt = row.getObject("paid_at", OffsetDateTime.class);
        String status = row.getString("current_status");
        var charges = row.getBigDecimal("collected_charges");
        if (charges == null) {
            charges = "OVERDUE".equals(status) && !row.getObject("business_date", LocalDate.class)
                    .isBefore(due.plusDays(row.getInt("late_charge_days"))) ? row.getBigDecimal("overdue_fee") : ZERO;
        }
        return new Emi(row.getObject("id", UUID.class), row.getInt("installment_number"), due, row.getBigDecimal("amount"),
                row.getBigDecimal("principal"), row.getBigDecimal("interest"), row.getBigDecimal("remaining_principal"),
                status, paidAt == null ? null : paidAt.toInstant(), charges,
                when(due, time), when(due.plusDays(row.getInt("first_retry_days")), time),
                when(due.plusDays(row.getInt("final_retry_days")), time),
                when(due.plusDays(row.getInt("late_charge_days")), LocalTime.MIDNIGHT));
    }

    private static Instant when(LocalDate day, LocalTime time) {
        return day.atTime(time).atZone(Loan.BUSINESS_ZONE).toInstant();
    }

    private static Summary summary(LoanView loan, List<Emi> schedule, LocalDate today, BigDecimal paid) {
        BigDecimal scheduled = ZERO;
        int payments = 0;
        int remaining = 0;
        int overdue = 0;
        for (var emi : schedule) {
            if ("PAID".equals(emi.status())) {
                payments++;
            } else if (unpaid(emi)) {
                remaining++;
                scheduled = scheduled.add(emi.amount());
                if (emi.dueDate().isBefore(today)) {
                    overdue++;
                }
            }
        }
        var price = price(loan, schedule, today);
        var earlyClosure = new EarlyClosure(today, price.principal(), price.interest(), price.overdueCharges(), price.fee(), price.total());
        return new Summary(paid, payments, remaining, overdue, scheduled, price.total().subtract(price.fee()), earlyClosure);
    }

    private static LoanClosurePricing.Price price(LoanView loan, List<Emi> schedule, LocalDate today) {
        var installments = schedule.stream().map(emi -> new LoanClosurePricing.Installment(emi.emiId(), emi.dueDate(),
                emi.interest(), emi.lateCharge(), unpaid(emi))).toList();
        return LoanClosurePricing.calculate(loan.originationDate(), today, loan.outstandingPrincipal(), loan.earlyClosureFeeRate(), installments);
    }

    private static boolean unpaid(Emi emi) {
        return "PENDING".equals(emi.status()) || "OVERDUE".equals(emi.status());
    }

    private static <T> Page<T> page(List<T> rows, Paging page) {
        return new Page<>(rows.stream().limit(page.size()).toList(), page.index(), page.size(), rows.size() > page.size());
    }

    public record Paging(int index, int size) {
        public Paging {
            if (index < 0 || index > 10_000 || size < 1 || size > 100) {
                throw invalid();
            }
        }

        long offset() {
            return (long) index * size;
        }
    }

    public record LoanFilters(UUID productId, String status, LocalDate from, LocalDate to, Paging page) {
        public LoanFilters {
            if (from.isAfter(to) || (status != null && !List.of("ACTIVE", "CLOSED").contains(status))) {
                throw invalid();
            }
        }
    }

    public record EmiFilters(String status, LocalDate from, LocalDate to, Paging page) {
        public EmiFilters {
            if (from.isAfter(to) || (status != null && !List.of("PENDING", "OVERDUE", "PAID", "EARLY_SETTLED", "WAIVED").contains(status))) {
                throw invalid();
            }
        }
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid loan portfolio filters.");
    }

    public record Page<T>(List<T> content, int page, int pageSize, boolean hasNext) {}
    public record LoanView(UUID loanId, UUID applicationId, UUID loanProductId, long productVersion,
                           UUID originationBranchId, UUID servicingBranchId, UUID disbursementAccountId,
                           UUID emiPaymentAccountId, String emiPaymentAccountLastFour, String status, LocalDate originationDate,
                           Instant originatedAt, BigDecimal principal, BigDecimal outstandingPrincipal, BigDecimal processingFee,
                           BigDecimal netProceeds, BigDecimal annualInterestRate, BigDecimal processingFeeRate,
                           BigDecimal earlyClosureFeeRate, BigDecimal overdueFee, int tenureMonths, BigDecimal regularEmi,
                           BigDecimal finalEmi, BigDecimal totalInterest, NextEmi nextEmi) {}
    public record NextEmi(UUID emiId, LocalDate dueDate, BigDecimal amount) {}
    public record Emi(UUID emiId, int installmentNumber, LocalDate dueDate, BigDecimal amount, BigDecimal principal,
                      BigDecimal interest, BigDecimal remainingPrincipal, String status, Instant paidAt, BigDecimal lateCharge,
                      Instant firstAttemptAt, Instant firstRetryAt, Instant finalRetryAt, Instant lateChargeAt) {}
    public record Summary(BigDecimal totalPaid, int installmentsPaid, int installmentsRemaining, int overdueInstallments,
                          BigDecimal remainingScheduledAmount, BigDecimal outstandingAmount, EarlyClosure earlyClosure) {}
    public record EarlyClosure(LocalDate asOf, BigDecimal principal, BigDecimal earnedUnpaidInterest,
                               BigDecimal overdueCharges, BigDecimal closureFee, BigDecimal amount) {}
    public record ClosureQuote(UUID loanId, LocalDate asOf, long servicingVersion, BigDecimal principal,
                               BigDecimal earnedUnpaidInterest, BigDecimal overdueCharges, BigDecimal closureFee,
                               BigDecimal amount) {
        static ClosureQuote from(UUID loan, LocalDate asOf, long version, LoanClosurePricing.Price price) {
            return new ClosureQuote(loan, asOf, version, price.principal(), price.interest(), price.overdueCharges(), price.fee(), price.total());
        }
    }
    public record Details(LoanView loan, Summary summary) {}
    public record Payment(String paymentReference, String status, Instant postedAt, String method, String failureReason,
                          UUID sourceAccountId, BigDecimal amount, BigDecimal principal, BigDecimal interest,
                          BigDecimal charges, BigDecimal closureFee, List<UUID> installments) {}
}
